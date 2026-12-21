package frame

import java.io.{BufferedOutputStream, InputStream, OutputStream}
import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.{Files, Path}

/** An HTTP response: status line, content type, extra headers and body bytes. */
final case class Response(status: Int, reason: String, contentType: String, body: Array[Byte], headers: Seq[(String, String)] = Nil)

/** Three fixed routes, nothing else. No path from the request is ever used to open a file: the folder
  * comes from the asking frame's configured size, the file name only from the index, and index
  * names are restricted to `[A-Za-z0-9_-]+.bmp`.
  *
  * The two frame routes recognise the asking frame by its IP (`frame.<name>` in `conf/frame.conf`); an
  * unknown IP gets 403. `/admin` is a read-only status page for anyone on the LAN.
  *
  * @param now epoch seconds; injectable for tests
  */
final class FrameServer(cacheDir: Path, frames: Seq[FrameSpec] = Frames.Default, now: () => Long = () => LocalTime.epochNow()):

  /** Slot for the current time: (date of the slot, slot index, seconds to sleep). */
  def currentSlot(): (LocalDate, Int, Int) =
    val epoch          = now()
    val (_, nowSec)    = LocalTime.at(epoch)
    val (slot, sleep)  = Slots.plan(nowSec)
    // An early wake just before midnight belongs to tomorrow's slot 0, so date it by the shifted time.
    val (slotDate, _)  = LocalTime.at(epoch + Slots.tol)
    (slotDate, slot, sleep)

  /** @param peer    the caller's IP address
    * @param headers request headers, names in lower case
    */
  def route(method: String, rawPath: String, peer: String, headers: Map[String, String] = Map.empty): Response =
    val path = rawPath.takeWhile(c => c != '?' && c != '#')
    if method != "GET" && method != "HEAD" then text(405, "Method Not Allowed", "method not allowed\n")
    else
      path match
        case "/frame/settings.json" => forFrame(peer)(_ => settings(headers.get("if-none-match")))
        case "/frame/current.bmp"   => forFrame(peer)(image(_, headers.get("if-none-match")))
        case "/admin"               => admin()
        case _                      => text(404, "Not Found", "not found\n")

  private def forFrame(peer: String)(f: FrameSpec => Response): Response =
    Frames.byIp(frames, peer) match
      case Some(frame) => f(frame)
      case None        => text(403, "Forbidden", "unknown frame: add its IP to conf/frame.conf\n")

  private def matches(ifNoneMatch: Option[String], etag: String): Boolean =
    ifNoneMatch.exists(_.split(',').map(_.trim).contains(etag))

  /** Fixed, with an ETag: an unchanged file is a 304, so the frame does not rewrite its flash every wake. */
  private def settings(ifNoneMatch: Option[String]): Response =
    val headers = Seq("ETag" -> Settings.etag)
    if matches(ifNoneMatch, Settings.etag) then Response(304, "Not Modified", "application/json", Array.emptyByteArray, headers)
    else Response(200, "OK", "application/json", Settings.json.getBytes(US_ASCII), headers)

  /** The photo for this frame and slot, with the sleep until the next slot. The ETag is the cache file
    * name, so a repeat wake in the same slot (button, retry) gets a 304 and the panel is not redrawn.
    *
    * `Last-Modified` must always be sent (spike 3, firmware v0.1.41): the firmware treats a 200 as
    * "not modified" and skips the download when the response has no `Last-Modified` and its own stored
    * validator is empty, which it is after a URL change or a failed download. It then keeps the old
    * picture, or an error message, on the panel.
    */
  private def image(frame: FrameSpec, ifNoneMatch: Option[String]): Response =
    val index = PhotoIndex.read(cacheDir, frame.orientation)
    if index.isEmpty then text(503, "Service Unavailable", s"no ${frame.orientation.label} photos indexed yet\n")
    else
      val (entry, sleep) = pick(frame, index)
      val file                = cacheDir.resolve(frame.sizeDir).resolve(entry.file)
      if !PhotoIndex.isSafeFile(entry.file) || !Files.isRegularFile(file) then
        text(503, "Service Unavailable", "photo missing from cache\n")
      else
        val etag     = s"\"${entry.file}\""
        val modified = FrameServer.httpDate(Files.getLastModifiedTime(file).toMillis / 1000)
        val headers  = Seq("ETag" -> etag, "Last-Modified" -> modified, Settings.SleepHeader -> Settings.sleepSeconds(sleep).toString)
        if matches(ifNoneMatch, etag) then
          Response(304, "Not Modified", "image/bmp", Array.emptyByteArray, headers)
        else Response(200, "OK", "image/bmp", Files.readAllBytes(file), headers)

  /** The entry this slot picks for `frame` from a non-empty `index`, and the seconds to the next slot. */
  private def pick(frame: FrameSpec, index: Vector[Entry]): (Entry, Int) =
    val (date, slot, sleep) = currentSlot()
    val (k, m)              = Frames.share(frames, frame)
    (index(Pick.pick(date, slot, index.size, k, m)), sleep)

  private def admin(): Response =
    val active = Frames.orientations(frames)
    val pools  = active.map(o => o -> PhotoIndex.read(cacheDir, o)).toMap
    val info = active.map { o =>
      val p       = cacheDir.resolve(PhotoIndex.fileName(o))
      val written = if Files.isRegularFile(p) then Some(Files.getLastModifiedTime(p).toMillis / 1000) else None
      Admin.Pool(o, pools(o).size, written)
    }
    // Skipped kinds that a frame now shows come back on the next indexer run, so leave them out.
    val skipped = Skipped.read(cacheDir).values.filterNot(k => active.exists(_.label == k)).groupBy(identity).view.mapValues(_.size).toMap
    val rows    = frames.map(f => Admin.FrameRow(f, Option.when(pools(f.orientation).nonEmpty)(pick(f, pools(f.orientation))._1.file)))
    val (_, _, sleep) = currentSlot()
    val html    = Admin.page(now(), info, skipped, rows, now() + sleep)
    Response(200, "OK", "text/html; charset=utf-8", html.getBytes(java.nio.charset.StandardCharsets.UTF_8))

  private def text(status: Int, reason: String, body: String): Response =
    Response(status, reason, "text/plain; charset=utf-8", body.getBytes(US_ASCII))

  /** Handles one connection: reads the request head (max 8 KB), writes the response, closes.
    * Returns the log line: method, path, status, sleep and the frame's own status headers.
    */
  def handle(socket: Socket): String =
    val peer = socket.getInetAddress.getHostAddress
    try
      socket.setSoTimeout(5000)
      val head    = FrameServer.readHead(socket.getInputStream, 8192)
      val lines   = head.linesIterator.toVector
      val parts   = lines.headOption.getOrElse("").split(' ')
      val headers = FrameServer.parseHeaders(lines.drop(1))
      val (method, path) = if parts.length >= 2 then (parts(0), parts(1)) else ("", "")
      val resp =
        if parts.length < 2 then text(400, "Bad Request", "bad request\n")
        else route(method, path, peer, headers)
      // The firmware hangs up after the headers when it only checks for a redirect (every http://
      // download starts with one), so a failed send is logged with the request, not as a crash.
      val sent =
        try
          FrameServer.write(socket.getOutputStream, resp, includeBody = method != "HEAD")
          ""
        catch case e: java.io.IOException => s" (client hung up: ${e.getMessage})"
      val sleep = resp.headers.collectFirst { case (Settings.SleepHeader, v) => s" sleep=${v}s" }.getOrElse("")
      s"${FrameServer.clean(method)} ${FrameServer.clean(path)} ${resp.status}$sleep$sent${FrameServer.telemetry(headers)}"
    finally socket.close()

  /** Accepts connections one at a time, forever. */
  def serve(ss: ServerSocket): Unit =
    while true do
      val s = ss.accept()
      val peer = s.getInetAddress.getHostAddress
      try
        val line = handle(s)
        val name = Frames.byIp(frames, peer).fold("?")(_.name)
        FrameServer.log(s"$peer ($name) $line")
      catch case e: Exception => FrameServer.log(s"$peer error: ${e.getMessage}")

object FrameServer:
  def log(msg: String): Unit =
    val (d, s) = LocalTime.at(LocalTime.epochNow())
    println(f"$d ${s / 3600}%02d:${s / 60 % 60}%02d:${s % 60}%02d $msg")

  /** Reads up to the blank line ending the request head. */
  def readHead(in: InputStream, max: Int): String =
    val sb   = new StringBuilder
    var done = false
    while !done && sb.length < max do
      val b = in.read()
      if b == -1 then done = true
      else
        sb.append(b.toChar)
        done = sb.endsWith("\r\n\r\n") || sb.endsWith("\n\n")
    sb.toString

  private val Days   = Vector("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed") // 1970-01-01 was a Thursday
  private val Months = Vector("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

  /** RFC 7231 date in GMT, e.g. `Thu, 01 Jan 1970 00:00:00 GMT` (no java.time in Scala Native). */
  def httpDate(epochSec: Long): String =
    val days = Math.floorDiv(epochSec, 86400L)
    val secs = Math.floorMod(epochSec, 86400L).toInt
    // civil-from-days, Howard Hinnant
    val z   = days + 719468
    val era = Math.floorDiv(z, 146097L)
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp  = (5 * doy + 2) / 153
    val d   = (doy - (153 * mp + 2) / 5 + 1).toInt
    val m   = (if mp < 10 then mp + 3 else mp - 9).toInt
    val y   = (yoe + era * 400 + (if m <= 2 then 1 else 0)).toInt
    f"${Days(Math.floorMod(days, 7L).toInt)}, $d%02d ${Months(m - 1)} $y%04d ${secs / 3600}%02d:${secs / 60 % 60}%02d:${secs % 60}%02d GMT"

  /** `Name: value` lines to a map with lower-case names. Malformed lines are skipped. */
  def parseHeaders(lines: Seq[String]): Map[String, String] =
    lines.flatMap { l =>
      l.indexOf(':') match
        case i if i > 0 => Some(l.take(i).trim.toLowerCase -> l.drop(i + 1).trim)
        case _          => None
    }.toMap

  /** Printable ASCII only, at most 40 characters: request data goes into the log, so keep it tame. */
  def clean(s: String): String = s.filter(c => c > ' ' && c < 127).take(40)

  /** The frame's status headers (battery, Wi-Fi, wake reason...) as ` mV=5120 rssi=-59 ...`. */
  def telemetry(headers: Map[String, String]): String =
    Settings.Telemetry.flatMap((h, short) => headers.get(h).map(v => s" $short=${clean(v)}")).mkString

  def write(out0: OutputStream, r: Response, includeBody: Boolean): Unit =
    val out = new BufferedOutputStream(out0)
    val head =
      s"HTTP/1.0 ${r.status} ${r.reason}\r\n" +
        s"Content-Type: ${r.contentType}\r\n" +
        s"Content-Length: ${r.body.length}\r\n" +
        r.headers.map((k, v) => s"$k: $v\r\n").mkString +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n\r\n"
    out.write(head.getBytes(US_ASCII))
    if includeBody then out.write(r.body)
    out.flush()

  def main(args: Array[String]): Unit =
    if args.length != 1 then
      System.err.println("usage: frame-server <frame-folder>   (e.g. /volume1/frame)")
      sys.exit(2)
    val root = FrameRoot(Path.of(args(0)))
    val conf = Config.load(root)
    val ss   = new ServerSocket()
    ss.setReuseAddress(true)
    ss.bind(new InetSocketAddress("0.0.0.0", conf.port))
    log(s"frame-server listening on :${conf.port}, cache ${root.cache}")
    for o <- Frames.orientations(conf.frames) do
      log(s"  ${PhotoIndex.read(root.cache, o).size} ${o.label} photos")
    for f <- conf.frames do
      log(s"  frame ${f.name}: ${if f.ip == Frames.AnyIp then "any IP" else f.ip}, ${f.sizeDir} ${f.orientation.label}")
    new FrameServer(root.cache, conf.frames).serve(ss)
