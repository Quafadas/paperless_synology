package frame

/** Which way a frame hangs, and which way a photo is taken. */
enum Orientation(val label: String):
  case Portrait  extends Orientation("portrait")
  case Landscape extends Orientation("landscape")

object Orientation:
  /** Photo orientation from its pixel size; a square photo fits neither. */
  def of(w: Int, h: Int): Option[Orientation] =
    if h > w then Some(Portrait) else if w > h then Some(Landscape) else None

/** How the picture is turned to fit the panel. The firmware never turns a picture by 90 degrees, so a
  * frame hung the other way round from its panel (a 7.3" 800 x 480 panel hung in portrait) gets its
  * picture turned before it is sent.
  */
enum Rotation(val label: String):
  case None extends Rotation("")
  case Cw   extends Rotation("cw")
  case Ccw  extends Rotation("ccw")

/** The e-paper panel, known from the size of the image file it shows (its native raster): the
  * offline firmware is built per panel and only passes through a BMP of exactly that size. The
  * ordinal picks the panel's measured palette in `frame_image.c`.
  */
enum Panel(val label: String, val width: Int, val height: Int):
  case Spectra73  extends Panel("7.3in Spectra 6", 800, 480)
  case Spectra133 extends Panel("13.3in Spectra 6", 1200, 1600)

object Panel:
  /** The panel for an image file of `w` x `h`; any other size gets the 7.3" palette. */
  def of(w: Int, h: Int): Panel = values.find(p => p.width == w && p.height == h).getOrElse(Spectra73)

/** One frame on the wall: recognised by its fixed (DHCP-reserved) IP. `width` x `height` is the picture
  * as seen on the wall; `rotation` turns it to the panel (spike 3: the 7.3" panel is 800 x 480, and
  * hung in portrait it needs 480x800 turned clockwise).
  */
final case class FrameSpec(name: String, ip: String, width: Int, height: Int, rotation: Rotation = Rotation.None):
  def orientation: Orientation = if height > width then Orientation.Portrait else Orientation.Landscape

  /** Size of the image file sent to the panel. */
  def panelSize: (Int, Int) = if rotation == Rotation.None then (width, height) else (height, width)

  /** The panel this frame has (from `panelSize`), which picks the colours the picture is dithered to. */
  def panel: Panel = Panel.of(panelSize._1, panelSize._2)

  /** Cache sub-folder holding the photos rendered for this size and rotation, e.g. `480x800-cw`. */
  def sizeDir: String = s"${width}x$height" + (if rotation == Rotation.None then "" else s"-${rotation.label}")

/** The frames from `conf/frame.conf`: `frame.<name> = <ip> <width>x<height>`, one line per frame. */
object Frames:
  /** IP of a frame that answers any caller. Only the default single-frame setup uses it. */
  val AnyIp = "*"

  /** With no `frame.*` lines: one 7.3" frame (800 × 480 panel) hung in portrait, whatever its IP. */
  val Default: Vector[FrameSpec] = Vector(FrameSpec("frame", AnyIp, 480, 800, Rotation.Cw))

  val MaxSide = 4096

  private val Name    = "^[A-Za-z0-9_-]{1,32}$".r
  private val Size    = "^(\\d{2,4})x(\\d{2,4})$".r
  private val Ipv4    = "^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$".r
  val SizeDir         = "^\\d{2,4}x\\d{2,4}(-cw|-ccw)?$".r

  /** Parses one `frame.<name>` value: `<ip> <width>x<height> [cw|ccw]`. */
  def parse(name: String, value: String): FrameSpec =
    def bad(why: String) = throw new IllegalArgumentException(s"frame.$name = $value: $why")
    if !Name.matches(name) then bad("name must be letters, digits, _ or -")
    val parts = value.split("\\s+").filter(_.nonEmpty)
    val rotation = parts.drop(2) match
      case Array()      => Rotation.None
      case Array("cw")  => Rotation.Cw
      case Array("ccw") => Rotation.Ccw
      case _            => bad("expected <ip> <width>x<height> [cw|ccw], e.g. 192.168.1.40 480x800 cw")
    parts.take(2) match
      case Array(ip, size) =>
        val okIp = ip == AnyIp || (ip match
          case Ipv4(a, b, c, d) => Seq(a, b, c, d).forall(_.toInt <= 255)
          case _                => false)
        if !okIp then bad("expected an IPv4 address or *")
        size match
          case Size(w, h) =>
            val (wi, hi) = (w.toInt, h.toInt)
            if wi < 16 || hi < 16 || wi > MaxSide || hi > MaxSide then bad(s"each side must be 16 to $MaxSide pixels")
            if wi == hi then bad("square panels are not supported (portrait or landscape only)")
            FrameSpec(name, ip, wi, hi, rotation)
          case _ => bad("expected <width>x<height>, e.g. 480x800")
      case _ => bad("expected <ip> <width>x<height> [cw|ccw], e.g. 192.168.1.40 480x800 cw")

  /** Sorted by name; rejects duplicate IPs. */
  def validate(frames: Seq[FrameSpec]): Vector[FrameSpec] =
    require(frames.nonEmpty, "no frames configured")
    frames.groupBy(_.ip).collectFirst { case (ip, fs) if fs.size > 1 =>
      throw new IllegalArgumentException(s"frames ${fs.map(_.name).sorted.mkString(", ")} share the IP $ip")
    }
    frames.sortBy(_.name).toVector

  /** The frame asking from `peer`. An exact IP wins over `*`. */
  def byIp(frames: Seq[FrameSpec], peer: String): Option[FrameSpec] =
    val ip = peer.stripPrefix("::ffff:").stripPrefix("/")
    frames.find(_.ip == ip).orElse(frames.find(_.ip == AnyIp))

  /** (k, m): the frame's rank among the frames of its orientation (by name), and how many there are. */
  def share(frames: Seq[FrameSpec], f: FrameSpec): (Int, Int) =
    val same = frames.filter(_.orientation == f.orientation).sortBy(_.name)
    (same.indexWhere(_.name == f.name), same.size)

  /** One frame per distinct size and rotation of orientation `o` (rendering is per size, not per frame). */
  def sizes(frames: Seq[FrameSpec], o: Orientation): Vector[FrameSpec] =
    frames.filter(_.orientation == o).distinctBy(_.sizeDir).toVector

  def orientations(frames: Seq[FrameSpec]): Vector[Orientation] =
    Orientation.values.toVector.filter(o => frames.exists(_.orientation == o))
