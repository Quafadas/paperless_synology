package frame

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}

/** One cached photo: its Synology item key and the JPEG file name inside `cache/`. */
final case class Entry(id: String, file: String)

/** The cache index: `cache/index.tsv`, one `id<TAB>file` line per photo, sorted by id.
  *
  * The indexer writes it to a temp file and renames it over the old one, so the server never sees a
  * half-written index.
  */
object PhotoIndex:
  val FileName = "index.tsv"

  /** File names must be plain `[A-Za-z0-9_-]+.jpg`: the server never serves anything else. */
  private val SafeFile = "^[A-Za-z0-9_-]{1,128}\\.jpg$".r

  def isSafeFile(name: String): Boolean = SafeFile.matches(name)

  def parse(text: String): Vector[Entry] =
    text.linesIterator
      .map(_.trim)
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .flatMap { l =>
        l.split('\t') match
          case Array(id, file) if isSafeFile(file) => Some(Entry(id, file))
          case _                                    => None
      }
      .toVector

  def render(entries: Seq[Entry]): String =
    entries.sortBy(_.id).map(e => s"${e.id}\t${e.file}\n").mkString

  /** Reads `cacheDir/index.tsv`; empty if missing. */
  def read(cacheDir: Path): Vector[Entry] =
    val p = cacheDir.resolve(FileName)
    if Files.isRegularFile(p) then parse(new String(Files.readAllBytes(p), UTF_8)) else Vector.empty

  /** Writes the index to a temp file in the same directory, then renames it into place. */
  def writeAtomic(cacheDir: Path, entries: Seq[Entry]): Unit =
    entries.foreach(e => require(isSafeFile(e.file), s"unsafe file name: ${e.file}"))
    val tmp = cacheDir.resolve(FileName + ".tmp")
    Files.write(tmp, render(entries).getBytes(UTF_8))
    Files.move(tmp, cacheDir.resolve(FileName), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
