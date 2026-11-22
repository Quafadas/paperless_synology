package frame

/** Which way a frame hangs, and which way a photo is taken. */
enum Orientation(val label: String):
  case Portrait  extends Orientation("portrait")
  case Landscape extends Orientation("landscape")

object Orientation:
  /** Photo orientation from its pixel size; a square photo fits neither. */
  def of(w: Int, h: Int): Option[Orientation] =
    if h > w then Some(Portrait) else if w > h then Some(Landscape) else None

/** One frame on the wall: recognised by its fixed (DHCP-reserved) IP, shown photos rendered at its panel size. */
final case class FrameSpec(name: String, ip: String, width: Int, height: Int):
  def orientation: Orientation = if height > width then Orientation.Portrait else Orientation.Landscape

  /** Cache sub-folder holding the photos rendered for this panel size, e.g. `480x800`. */
  def sizeDir: String = s"${width}x$height"

/** The frames from `conf/frame.conf`: `frame.<name> = <ip> <width>x<height>`, one line per frame. */
object Frames:
  /** IP of a frame that answers any caller. Only the default single-frame setup uses it. */
  val AnyIp = "*"

  /** With no `frame.*` lines: one portrait 480 × 800 frame, whatever its IP. */
  val Default: Vector[FrameSpec] = Vector(FrameSpec("frame", AnyIp, 480, 800))

  val MaxSide = 4096

  private val Name    = "^[A-Za-z0-9_-]{1,32}$".r
  private val Size    = "^(\\d{2,4})x(\\d{2,4})$".r
  private val Ipv4    = "^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$".r
  val SizeDir         = "^\\d{2,4}x\\d{2,4}$".r

  /** Parses one `frame.<name>` value: `<ip> <width>x<height>`. */
  def parse(name: String, value: String): FrameSpec =
    def bad(why: String) = throw new IllegalArgumentException(s"frame.$name = $value: $why")
    if !Name.matches(name) then bad("name must be letters, digits, _ or -")
    value.split("\\s+").filter(_.nonEmpty) match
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
            FrameSpec(name, ip, wi, hi)
          case _ => bad("expected <width>x<height>, e.g. 480x800")
      case _ => bad("expected <ip> <width>x<height>, e.g. 192.168.1.40 480x800")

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

  /** One frame per distinct panel size of orientation `o` (rendering is per size, not per frame). */
  def sizes(frames: Seq[FrameSpec], o: Orientation): Vector[FrameSpec] =
    frames.filter(_.orientation == o).distinctBy(_.sizeDir).toVector

  def orientations(frames: Seq[FrameSpec]): Vector[Orientation] =
    Orientation.values.toVector.filter(o => frames.exists(_.orientation == o))
