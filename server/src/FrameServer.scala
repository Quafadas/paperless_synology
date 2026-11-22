package frame

import java.io.{BufferedOutputStream, InputStream, OutputStream}
import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.{Files, Path}

/** An HTTP response: status line, content type and body bytes. */
final case class Response(status: Int, reason: String, contentType: String, body: Array[Byte])

/** Two fixed routes, nothing else. No path from the request is ever used to open a file: the image
  * file name comes only from the index, and index names are restricted to `[A-Za-z0-9_-]+.jpg`.
  *
  * @param now epoch seconds; injectable for tests
  */
final class FrameServer(cacheDir: Path, now: () => Long = () => LocalTime.epochNow()):

  /** Slot for the current time: (date of the slot, slot index, seconds to sleep). */
  def currentSlot(): (LocalDate, Int, Int) =
    val epoch          = now()
    val (_, nowSec)    = LocalTime.at(epoch)
    val (slot, sleep)  = Slots.plan(nowSec)
    // An early wake just before midnight belongs to tomorrow's slot 0, so date it by the shifted time.
    val (slotDate, _)  = LocalTime.at(epoch + Slots.tol)
    (slotDate, slot, sleep)

  def route(method: String, rawPath: String): Response =
    val path = rawPath.takeWhile(c => c != '?' && c != '#')
    if method != "GET" && method != "HEAD" then text(405, "Method Not Allowed", "method not allowed\n")
    else
      path match
        case "/frame/settings.json" => settings()
        case "/frame/current.jpg"   => image()
        case _                      => text(404, "Not Found", "not found\n")

  private def settings(): Response =
    val index           = PhotoIndex.read(cacheDir)
    val (_, _, sleep)   = currentSlot()
    val body            = Settings.render(if index.isEmpty then Settings.RetrySec else sleep)
    Response(200, "OK", "application/json", body.getBytes(US_ASCII))

  private def image(): Response =
    val index = PhotoIndex.read(cacheDir)
    if index.isEmpty then text(503, "Service Unavailable", "no photos indexed yet\n")
    else
      val (date, slot, _) = currentSlot()
      val entry           = index(Pick.pick(date, slot, index.size))
      val file            = cacheDir.resolve(entry.file)
      if !PhotoIndex.isSafeFile(entry.file) || !Files.isRegularFile(file) then
        text(503, "Service Unavailable", "photo missing from cache\n")
      else Response(200, "OK", "image/jpeg", Files.readAllBytes(file))

  private def text(status: Int, reason: String, body: String): Response =
    Response(status, reason, "text/plain; charset=utf-8", body.getBytes(US_ASCII))

  /** Handles one connection: reads the request head (max 8 KB), writes the response, closes. */
  def handle(socket: Socket): (String, String, Int) =
    try
      socket.setSoTimeout(5000)
      val head  = FrameServer.readHead(socket.getInputStream, 8192)
      val parts = head.linesIterator.nextOption().getOrElse("").split(' ')
      val (method, path) = if parts.length >= 2 then (parts(0), parts(1)) else ("", "")
      val resp =
        if parts.length < 2 then text(400, "Bad Request", "bad request\n")
        else route(method, path)
      FrameServer.write(socket.getOutputStream, resp, includeBody = method != "HEAD")
      (method, path, resp.status)
    finally socket.close()

  /** Accepts connections one at a time, forever. */
  def serve(ss: ServerSocket): Unit =
    while true do
      val s = ss.accept()
      val peer = s.getInetAddress.getHostAddress
      try
        val (m, p, st) = handle(s)
        FrameServer.log(s"$peer $m $p $st")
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

  def write(out0: OutputStream, r: Response, includeBody: Boolean): Unit =
    val out = new BufferedOutputStream(out0)
    val head =
      s"HTTP/1.0 ${r.status} ${r.reason}\r\n" +
        s"Content-Type: ${r.contentType}\r\n" +
        s"Content-Length: ${r.body.length}\r\n" +
        "Cache-Control: no-store\r\n" +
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
    log(s"frame-server listening on :${conf.port}, cache ${root.cache}, ${PhotoIndex.read(root.cache).size} photos")
    new FrameServer(root.cache).serve(ss)
