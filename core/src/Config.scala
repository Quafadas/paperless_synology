package frame

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

/** Settings from `conf/frame.conf` (`key = value` lines, `#` comments). Every key has a default. */
final case class Config(
    port: Int = 8090,
    apiBase: String = "http://127.0.0.1:5000",
    cropBias: Double = 0.35,
    saturation: Double = 1.6, // spike 3: the panel's inks are muted, so photos need a boost
    contrast: Double = 4.0,
    cropMode: String = "cover",
    spaces: Seq[String] = Seq("shared"), // spike 2: the family hearts photos in Shared Space only
    pageSize: Int = 500,
    favourites: Map[String, String] = Config.DefaultFavourites,
    thumbnails: Map[String, String] = Config.DefaultThumbnails,
    frames: Vector[FrameSpec] = Frames.Default
)

/** One family account: whose hearts count. `deviceToken` skips the OTP when the account uses 2FA. */
final case class Account(name: String, password: String, deviceToken: Option[String]):
  override def toString: String = s"Account($name)" // never log the password

/** The `frame` shared folder: `bin/`, `cache/`, `conf/`, `logs/`. */
final case class FrameRoot(root: Path):
  def cache: Path       = root.resolve("cache")
  def confFile: Path    = root.resolve("conf").resolve("frame.conf")
  def credentials: Path = root.resolve("conf").resolve("credentials")

object Config:
  /** Base parameters of the "list favourites" call per space: the item list with the favourite filter.
    * `shared` was captured from Synology Photos in Chrome DevTools in spike 2 (DSM 7, 2026-11); `personal`
    * is the same call on the personal API and is unconfirmed. Values are literal (the client URL-encodes them).
    * The indexer adds offset, limit, additional and _sid.
    */
  val DefaultFavourites: Map[String, String] = Map(
    "personal" -> "api=SYNO.Foto.Browse.Item&method=list_with_filter&version=7&favorite=[true]",
    "shared"   -> "api=SYNO.FotoTeam.Browse.Item&method=list_with_filter&version=7&favorite=[true]"
  )

  /** Base parameters of the thumbnail call per space; the indexer adds id, cache_key, type, size and _sid. */
  val DefaultThumbnails: Map[String, String] = Map(
    "personal" -> "api=SYNO.Foto.Thumbnail&method=get&version=1",
    "shared"   -> "api=SYNO.FotoTeam.Thumbnail&method=get&version=1"
  )

  /** Splits `a=1&b=2` into ordered pairs (values are taken literally, not URL-decoded). */
  def parseParams(s: String): Seq[(String, String)] =
    s.split('&').toSeq.map(_.trim).filter(_.nonEmpty).map { p =>
      p.indexOf('=') match
        case -1 => p -> ""
        case i  => p.take(i) -> p.drop(i + 1)
    }

  def parseKeyValues(text: String): Map[String, String] =
    text.linesIterator
      .map(l => l.takeWhile(_ != '#').trim)
      .filter(_.nonEmpty)
      .flatMap { l =>
        l.indexOf('=') match
          case -1 => None
          case i  => Some(l.take(i).trim -> l.drop(i + 1).trim)
      }
      .toMap

  def parse(text: String): Config =
    val kv = parseKeyValues(text)
    val d  = Config()
    Config(
      port = kv.get("port").map(_.toInt).getOrElse(d.port),
      apiBase = kv.get("api").map(_.stripSuffix("/")).getOrElse(d.apiBase),
      cropBias = kv.get("crop.bias").map(_.toDouble).getOrElse(d.cropBias),
      saturation = kv.get("image.saturation").map(_.toDouble).getOrElse(d.saturation),
      contrast = kv.get("image.contrast").map(_.toDouble).getOrElse(d.contrast),
      cropMode = kv.get("crop.mode").getOrElse(d.cropMode),
      spaces = kv.get("spaces").map(_.split(',').map(_.trim).filter(_.nonEmpty).toSeq).getOrElse(d.spaces),
      pageSize = kv.get("page.size").map(_.toInt).getOrElse(d.pageSize),
      favourites = d.favourites ++ prefixed(kv, "favourites."),
      thumbnails = d.thumbnails ++ prefixed(kv, "thumbnail."),
      frames = prefixed(kv, "frame.").map(Frames.parse).toSeq match
        case Seq() => d.frames
        case fs    => Frames.validate(fs)
    )

  private def prefixed(kv: Map[String, String], prefix: String): Map[String, String] =
    kv.collect { case (k, v) if k.startsWith(prefix) => k.stripPrefix(prefix) -> v }

  /** Reads `conf/frame.conf`, falling back to defaults if it is missing. */
  def load(root: FrameRoot): Config =
    if Files.isRegularFile(root.confFile) then parse(new String(Files.readAllBytes(root.confFile), UTF_8))
    else Config()

  /** `account<TAB>password[<TAB>deviceToken]` per line; `#` lines ignored. */
  def parseCredentials(text: String): Vector[Account] =
    text.linesIterator
      .filter(l => l.trim.nonEmpty && !l.trim.startsWith("#"))
      .map { l =>
        l.split('\t') match
          case Array(n, p)    => Account(n, p, None)
          case Array(n, p, t) => Account(n, p, Some(t).filter(_.nonEmpty))
          case _ => throw new IllegalArgumentException("credentials: expected account<TAB>password[<TAB>deviceToken]")
      }
      .toVector

  def loadCredentials(root: FrameRoot): Vector[Account] =
    parseCredentials(new String(Files.readAllBytes(root.credentials), UTF_8))
