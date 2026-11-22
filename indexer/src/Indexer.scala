package frame

import java.nio.file.{Files, Path, StandardCopyOption}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** The weekly job: lists every account's favourites, caches each portrait photo as a 480 × 800 JPEG,
  * then swaps in the new index.
  *
  * Failure rules:
  *   - Anything failing for one account or space makes the run partial: the new index keeps the old
  *     entries it could not re-check, nothing is deleted, exit code 1.
  *   - Zero favourites from a complete run while the old index had photos looks like an API change
  *     (risk 6): the old cache is kept, exit code 1.
  *   - Otherwise the index is replaced atomically and unreferenced JPEGs are deleted, exit code 0.
  */
final class Indexer(root: FrameRoot, conf: Config, accounts: Seq[Account], api: SynologyApi, log: String => Unit):
  private val cache = root.cache

  final case class Result(index: Vector[Entry], failures: Vector[String], fetched: Int, landscape: Int)

  def collect(): Result =
    Files.createDirectories(cache)
    val found     = mutable.LinkedHashMap.empty[String, Entry]
    val failures  = Vector.newBuilder[String]
    val rejected  = mutable.Set.empty[String]
    var fetched   = 0
    var landscape = 0

    for a <- accounts do
      try
        val sid = api.login(a)
        try
          for space <- conf.spaces do
            try
              val favs = api.favourites(sid, space)
              log(s"${a.name}: ${favs.size} favourites in $space space")
              for f <- favs if !found.contains(f.key) && !rejected.contains(f.key) do
                val target = cache.resolve(f.file)
                if Files.isRegularFile(target) then found(f.key) = Entry(f.key, f.file)
                else
                  try
                    val thumb  = api.thumbnail(sid, f)
                    val (w, h) = Images.size(thumb)
                    if !Crop.isPortrait(w, h) then
                      rejected += f.key
                      landscape += 1
                    else
                      val jpg = Images.render(thumb, Crop.place(w, h, conf.cropMode, conf.cropBias), conf.jpegQuality)
                      Indexer.writeAtomic(target, jpg)
                      found(f.key) = Entry(f.key, f.file)
                      fetched += 1
                  catch
                    case e: Exception =>
                      failures += s"${a.name}/${f.key} (${f.filename}): ${e.getMessage}"
            catch case e: Exception => failures += s"${a.name}/$space: ${e.getMessage}"
        finally
          try api.logout(sid)
          catch case e: Exception => log(s"${a.name}: logout failed: ${e.getMessage}")
      catch case e: Exception => failures += s"${a.name}: ${e.getMessage}"

    Result(found.values.toVector, failures.result(), fetched, landscape)

  /** Runs the job and returns the process exit code. */
  def run(): Int =
    val old = PhotoIndex.read(cache)
    val r   = collect()
    r.failures.foreach(f => log(s"FAILED $f"))
    log(s"${r.index.size} portrait favourites (${r.fetched} new, ${r.landscape} landscape skipped), ${r.failures.size} failures")

    if r.failures.isEmpty && r.index.isEmpty && old.nonEmpty then
      log(s"no favourites found but the old index has ${old.size}: keeping the old cache (API change? see risk 6)")
      1
    else if r.failures.nonEmpty then
      val keys   = r.index.map(_.id).toSet
      val kept   = old.filter(e => !keys.contains(e.id) && Files.isRegularFile(cache.resolve(e.file)))
      val merged = r.index ++ kept
      if merged.nonEmpty then PhotoIndex.writeAtomic(cache, merged)
      log(s"partial run: index has ${merged.size} photos (${kept.size} kept from last week), nothing deleted")
      1
    else
      PhotoIndex.writeAtomic(cache, r.index)
      val removed = Indexer.prune(cache, r.index.map(_.file).toSet)
      log(s"index replaced: ${r.index.size} photos, $removed old files removed")
      0

object Indexer:
  def log(msg: String): Unit =
    val (d, s) = LocalTime.at(LocalTime.epochNow())
    println(f"$d ${s / 3600}%02d:${s / 60 % 60}%02d:${s % 60}%02d $msg")

  def writeAtomic(target: Path, bytes: Array[Byte]): Unit =
    val tmp = target.resolveSibling(target.getFileName.toString + ".tmp")
    Files.write(tmp, bytes)
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)

  /** Deletes `*.jpg` and stray `*.tmp` files in the cache that the index does not reference. */
  def prune(cache: Path, keep: Set[String]): Int =
    val stream = Files.list(cache)
    try
      val stale = stream.iterator().asScala.toList.filter { p =>
        val n = p.getFileName.toString
        (n.endsWith(".jpg") && !keep.contains(n)) || n.endsWith(".jpg.tmp")
      }
      stale.foreach(Files.delete)
      stale.size
    finally stream.close()

  private val usage =
    """usage: frame-indexer <frame-folder>                              weekly run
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
