package frame

import java.nio.file.{Files, Path, StandardCopyOption}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** The daily job: lists every account's favourites, sorts them into a portrait and a landscape pool,
  * renders each photo once per configured frame size of its orientation as a dithered 4-bit BMP
  * (`cache/<width>x<height>[-cw|-ccw]/<file>`), then swaps in the new indexes (`cache/<orientation>.tsv`).
  * Orientations with no configured frame are skipped, and so are square photos. Skipped favourites are
  * remembered in `cache/skipped.tsv`, so a run with nothing newly hearted downloads nothing.
  *
  * Failure rules:
  *   - Anything failing for one account or space makes the run partial: the new indexes keep the old
  *     entries they could not re-check, nothing is deleted, exit code 1.
  *   - Zero favourites from a complete run while the old indexes had photos looks like an API change
  *     (risk 6): the old cache is kept, exit code 1.
  *   - Otherwise the indexes are replaced atomically and unused images are deleted, exit code 0.
  */
final class Indexer(root: FrameRoot, conf: Config, accounts: Seq[Account], api: SynologyApi, log: String => Unit):
  private val cache  = root.cache
  private val active = Frames.orientations(conf.frames)
  private val sizes  = active.map(o => o -> Frames.sizes(conf.frames, o)).toMap

  /** @param skippedFiles favourites no frame can show, by file name → kind (for `cache/skipped.tsv`)
    * @param known        how many of the skipped ones came from `skipped.tsv`, without a download
    */
  final case class Result(
      pools: Map[Orientation, Vector[Entry]],
      failures: Vector[String],
      fetched: Int,
      skipped: Int,
      skippedFiles: Map[String, String] = Map.empty,
      known: Int = 0
  )

  private def target(size: FrameSpec, file: String): Path = cache.resolve(size.sizeDir).resolve(file)

  /** True if `file` is rendered for every panel size of orientation `o`. */
  private def cachedIn(o: Orientation, file: String): Boolean =
    sizes(o).forall(s => Files.isRegularFile(target(s, file)))

  def collect(): Result =
    Files.createDirectories(cache)
    sizes.values.flatten.foreach(s => Files.createDirectories(cache.resolve(s.sizeDir)))
    val found    = mutable.LinkedHashMap.empty[String, (Orientation, Entry)]
    val failures = Vector.newBuilder[String]
    val rejected = mutable.Set.empty[String]
    var fetched  = 0
    var skipped  = 0
    var known    = 0
    // Photos earlier runs fetched and could not use: skipped again without a download, unless a frame
    // of their orientation has been added since.
    val wasSkipped   = Skipped.read(cache).filter((_, k) => !active.exists(_.label == k))
    val skippedFiles = mutable.Map.empty[String, String]

    for a <- accounts do
      try
        val sid = api.login(a)
        try
          for space <- conf.spaces do
            try
              val favs = api.favourites(sid, space)
              log(s"${a.name}: ${favs.size} favourites in $space space")
              for f <- favs if !found.contains(f.key) && !rejected.contains(f.key) do
                val entry = Entry(f.key, f.file)
                active.find(cachedIn(_, f.file)) match
                  case Some(o) => found(f.key) = (o, entry)
                  case None if wasSkipped.contains(f.file) =>
                    rejected += f.key
                    skippedFiles(f.file) = wasSkipped(f.file)
                    skipped += 1
                    known += 1
                  case None =>
                    try
                      val thumb  = api.thumbnail(sid, f)
                      val (w, h) = Images.size(thumb)
                      Orientation.of(w, h).filter(active.contains) match
                        case None =>
                          rejected += f.key
                          skippedFiles(f.file) = Skipped.kind(w, h)
                          skipped += 1
                        case Some(o) =>
                          for s <- sizes(o) if !Files.isRegularFile(target(s, f.file)) do
                            val p   = Crop.place(w, h, conf.cropMode, conf.cropBias, s.width, s.height)
                            val bmp = Images.render(thumb, p, s.width, s.height, conf.saturation, conf.contrast, s.rotation, s.panel)
                            Indexer.writeAtomic(target(s, f.file), bmp)
                          found(f.key) = (o, entry)
                          fetched += 1
                    catch
                      case e: Exception =>
                        failures += s"${a.name}/${f.key} (${f.filename}): ${e.getMessage}"
            catch case e: Exception => failures += s"${a.name}/$space: ${e.getMessage}"
        finally
          try api.logout(sid)
          catch case e: Exception => log(s"${a.name}: logout failed: ${e.getMessage}")
      catch case e: Exception => failures += s"${a.name}: ${e.getMessage}"

    val pools = active.map(o => o -> found.values.collect { case (`o`, e) => e }.toVector).toMap
    Result(pools, failures.result(), fetched, skipped, skippedFiles.toMap, known)

  /** Runs the job and returns the process exit code. */
  def run(): Int =
    val old = active.map(o => o -> PhotoIndex.read(cache, o)).toMap
    val r   = collect()
    r.failures.foreach(f => log(s"FAILED $f"))
    val counts = active.map(o => s"${r.pools(o).size} ${o.label}").mkString(", ")
    log(s"$counts favourites (${r.fetched} new, ${r.skipped} skipped: no frame for their orientation, ${r.known} of them known from earlier runs), ${r.failures.size} failures")

    if r.failures.isEmpty && r.pools.values.forall(_.isEmpty) && old.values.exists(_.nonEmpty) then
      log(s"no favourites found but the old indexes have photos: keeping the old cache (API change? see risk 6)")
      1
    else if r.failures.nonEmpty then
      // Keep what we knew: an account that failed this time still has its skipped photos next time.
      Skipped.writeAtomic(cache, Skipped.read(cache) ++ r.skippedFiles)
      for o <- active do
        val keys   = r.pools(o).map(_.id).toSet
        val kept   = old(o).filter(e => !keys.contains(e.id) && cachedIn(o, e.file))
        val merged = r.pools(o) ++ kept
        if merged.nonEmpty then PhotoIndex.writeAtomic(cache, o, merged)
        log(s"partial run: ${o.label} index has ${merged.size} photos (${kept.size} kept from the last run), nothing deleted")
      1
    else
      for o <- active do PhotoIndex.writeAtomic(cache, o, r.pools(o))
      Skipped.writeAtomic(cache, r.skippedFiles)
      val keep    = sizes.flatMap((o, ss) => ss.map(_.sizeDir -> r.pools(o).map(_.file).toSet)).toMap
      val removed = Indexer.prune(cache, keep, active.map(PhotoIndex.fileName).toSet + Skipped.FileName)
      log(s"indexes replaced: $counts photos, $removed old files removed")
      for o <- active do
        val m = conf.frames.count(_.orientation == o)
        if r.pools(o).size < m then
          log(s"warning: ${r.pools(o).size} ${o.label} photos for $m ${o.label} frames, so frames will show the same photo")
      0

object Indexer:
  def log(msg: String): Unit =
    val (d, s) = LocalTime.at(LocalTime.epochNow())
    println(f"$d ${s / 3600}%02d:${s / 60 % 60}%02d:${s % 60}%02d $msg")

  def writeAtomic(target: Path, bytes: Array[Byte]): Unit =
    val tmp = target.resolveSibling(target.getFileName.toString + ".tmp")
    Files.write(tmp, bytes)
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)

  private def list(dir: Path): List[Path] =
    val stream = Files.list(dir)
    try stream.iterator().asScala.toList
    finally stream.close()

  /** Deletes what no configured frame uses and returns how many files went:
    *   - in each size folder (`<width>x<height>[-cw|-ccw]`), images (`*.bmp`, and `*.jpg` from before
    *     spike 3) not in `keep(folder)`, and stray `*.tmp`; a folder not in `keep` (no frame of that
    *     size any more) is emptied and removed;
    *   - in the cache root, images and `*.tmp` (pre-multi-frame layout) and `*.tsv` not in `indexes`.
    * Nothing else is touched.
    */
  def prune(cache: Path, keep: Map[String, Set[String]], indexes: Set[String]): Int =
    var removed = 0
    def isImage(n: String) = Seq(".bmp", ".jpg", ".bmp.tmp", ".jpg.tmp").exists(n.endsWith)
    for p <- list(cache) do
      val n = p.getFileName.toString
      if Files.isDirectory(p) && Frames.SizeDir.matches(n) then
        val files = keep.getOrElse(n, Set.empty)
        val stale = list(p).filter { f =>
          val fn = f.getFileName.toString
          Files.isRegularFile(f) && isImage(fn) && !files.contains(fn)
        }
        stale.foreach(Files.delete)
        removed += stale.size
        if !keep.contains(n) && list(p).isEmpty then Files.delete(p)
      else if Files.isRegularFile(p) && (isImage(n) || (n.endsWith(".tsv") && !indexes.contains(n))) then
        Files.delete(p)
        if isImage(n) then removed += 1
    removed

  private val usage =
    """usage: frame-indexer <frame-folder>                              daily run
      |       frame-indexer <frame-folder> --device-token <account> <otp>  one-off 2FA setup: prints a device token
      |""".stripMargin

  def main(args: Array[String]): Unit =
    args.toList match
      case rootArg :: Nil =>
        val root = FrameRoot(Path.of(rootArg))
        val code =
          try
            val conf = Config.load(root)
            val accts = Config.loadCredentials(root)
            log(s"frame-indexer starting: ${accts.size} accounts, spaces ${conf.spaces.mkString(",")}, ${conf.apiBase}")
            log(s"frames: ${conf.frames.map(f => s"${f.name} ${f.sizeDir} (${f.panel.label})").mkString(", ")}")
            new Indexer(root, conf, accts, new SynologyApi(conf), log).run()
          catch
            case e: Exception =>
              log(s"FAILED before indexing: ${e.getMessage}; old cache untouched")
              1
        sys.exit(code)
      case rootArg :: "--device-token" :: account :: otp :: Nil =>
        val root = FrameRoot(Path.of(rootArg))
        val acct = Config.loadCredentials(root).find(_.name == account).getOrElse {
          System.err.println(s"$account is not in ${root.credentials}"); sys.exit(2)
        }
        val token = new SynologyApi(Config.load(root)).deviceToken(acct, otp)
        println(s"device token for $account (add as the third tab-separated column in conf/credentials):")
        println(token)
      case _ =>
        System.err.print(usage)
        sys.exit(2)
