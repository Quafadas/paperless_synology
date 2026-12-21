package frame

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}

/** `cache/skipped.tsv`: favourites the indexer fetched once and could not use, because no frame hangs
  * their way. One `<file>\t<kind>` line each, kind `portrait`, `landscape` or `square`.
  *
  * The file name carries Synology's thumbnail cache key, so an edited (e.g. rotated) photo has a new
  * name and is looked at again. The kind is kept rather than a plain "skip", so adding a frame of that
  * orientation brings those photos back without clearing anything.
  */
object Skipped:
  val FileName = "skipped.tsv"
  val Square   = "square"

  /** The kind of a photo of this pixel size. */
  def kind(w: Int, h: Int): String = Orientation.of(w, h).fold(Square)(_.label)

  private val Kinds = Set(Orientation.Portrait.label, Orientation.Landscape.label, Square)

  def parse(text: String): Map[String, String] =
    text.linesIterator
      .flatMap { l =>
        l.trim.split('\t') match
          case Array(file, k) if PhotoIndex.isSafeFile(file) && Kinds.contains(k) => Some(file -> k)
          case _                                                                   => None
      }
      .toMap

  /** Reads `cacheDir/skipped.tsv`; empty if missing. */
  def read(cacheDir: Path): Map[String, String] =
    val p = cacheDir.resolve(FileName)
    if Files.isRegularFile(p) then parse(new String(Files.readAllBytes(p), UTF_8)) else Map.empty

  def writeAtomic(cacheDir: Path, skipped: Map[String, String]): Unit =
    val tmp = cacheDir.resolve(FileName + ".tmp")
    Files.write(tmp, skipped.toSeq.sorted.map((f, k) => s"$f\t$k\n").mkString.getBytes(UTF_8))
    Files.move(tmp, cacheDir.resolve(FileName), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
