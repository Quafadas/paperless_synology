package frame

import java.io.ByteArrayOutputStream
import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.{Files, Path}
import utest.*

object FrameServerTests extends TestSuite:
  /** Epoch second for a local wall-clock time today: found by search, so it works in any timezone. */
  def localEpoch(h: Int, m: Int): Long =
    val now         = LocalTime.epochNow()
    val (_, nowSec) = LocalTime.at(now)
    now - nowSec + h * 3600 + m * 60

  /** A cache with `n` photos of orientation `o`, rendered in each of `sizes`. Bytes: BMP magic, size tag, i. */
  def cacheWith(n: Int, o: Orientation = Orientation.Portrait, sizes: Seq[String] = Seq("480x800-cw"), dir0: Option[Path] = None): Path =
    val dir = dir0.getOrElse(Files.createTempDirectory("cache"))
    val entries = (1 to n).map { i =>
      for (size, t) <- sizes.zipWithIndex do
        Files.createDirectories(dir.resolve(size))
        Files.write(dir.resolve(size).resolve(s"p_$i.bmp"), Array[Byte]('B', 'M', t.toByte, i.toByte))
      Entry(i.toString, s"p_$i.bmp")
    }
    PhotoIndex.writeAtomic(dir, o, entries)
    dir

  val lan = "192.168.1.40"

  def str(r: Response) = new String(r.body, US_ASCII)

  val tests = Tests {
    def sleep(r: Response) = r.headers.collectFirst { case ("X-OpenPaper-Sleep-Seconds", v) => v.toInt }
    test("settings are fixed, in the firmware's format, with auto rotation off") {
      for cache <- Seq(cacheWith(3), Files.createTempDirectory("empty")) do
        val r = new FrameServer(cache, now = () => localEpoch(15, 0)).route("GET", "/frame/settings.json", lan)
        assert(r.status == 200, r.contentType == "application/json")
        assert(str(r) == """{"timeout":3600,"autoRotation":false,"motionWakeup":false}""")
    }
    test("settings carry an ETag; the same ETag back is a 304") {
      val s    = new FrameServer(cacheWith(1))
      val r    = s.route("GET", "/frame/settings.json", lan)
      val etag = r.headers.collectFirst { case ("ETag", v) => v }.get
      val again = s.route("GET", "/frame/settings.json", lan, Map("if-none-match" -> etag))
      assert(etag == Settings.etag, again.status == 304, again.body.isEmpty)
    }
    test("image always has Last-Modified (works around the firmware's empty-validator skip)") {
      val r = new FrameServer(cacheWith(1)).route("GET", "/frame/current.bmp", lan)
      val lm = r.headers.collectFirst { case ("Last-Modified", v) => v }
      assert(lm.exists(_.matches("""[A-Z][a-z]{2}, \d\d [A-Z][a-z]{2} \d{4} \d\d:\d\d:\d\d GMT""")))
    }
    test("httpDate") {
      assert(FrameServer.httpDate(0) == "Thu, 01 Jan 1970 00:00:00 GMT")
      assert(FrameServer.httpDate(1766174400L) == "Fri, 19 Dec 2025 20:00:00 GMT")
      assert(FrameServer.httpDate(951782400L) == "Tue, 29 Feb 2000 00:00:00 GMT")
    }
    test("image carries the sleep to the next slot") {
      val dir = cacheWith(3)
      assert(sleep(new FrameServer(dir, now = () => localEpoch(15, 0)).route("GET", "/frame/current.bmp", lan)) == Some(32400))
      assert(sleep(new FrameServer(dir, now = () => localEpoch(0, 2)).route("GET", "/frame/current.bmp", lan)) == Some(41280))
      assert(Settings.sleepSeconds(10) == 60, Settings.sleepSeconds(90000) == 86400)
    }
    test("same photo again is a 304 with the sleep, another photo is a 200") {
      val dir   = cacheWith(5)
      val first = new FrameServer(dir, now = () => localEpoch(11, 31)).route("GET", "/frame/current.bmp", lan)
      val etag  = first.headers.collectFirst { case ("ETag", v) => v }.get
      val again = new FrameServer(dir, now = () => localEpoch(15, 0)).route("GET", "/frame/current.bmp", lan, Map("if-none-match" -> etag))
      val other = new FrameServer(dir, now = () => localEpoch(15, 0)).route("GET", "/frame/current.bmp", lan, Map("if-none-match" -> "\"p_0.bmp\""))
      assert(etag.startsWith("\"p_"), again.status == 304, again.body.isEmpty, sleep(again) == Some(32400))
      assert(other.status == 200, other.body.nonEmpty, sleep(other) == Some(32400))
    }
    test("image is a cached BMP and stable within a slot") {
      val dir = cacheWith(5)
      val a   = new FrameServer(dir, now = () => localEpoch(11, 31)).route("GET", "/frame/current.bmp", lan)
      val b   = new FrameServer(dir, now = () => localEpoch(18, 0)).route("GET", "/frame/current.bmp", lan)
      val c   = new FrameServer(dir, now = () => localEpoch(11, 15)).route("GET", "/frame/current.bmp", lan) // early wake
      assert(a.status == 200, a.contentType == "image/bmp", a.body.toSeq == b.body.toSeq, a.body.toSeq == c.body.toSeq)
    }
    test("consecutive slots show different photos") {
      val dir = cacheWith(5)
      val morning   = new FrameServer(dir, now = () => localEpoch(0, 5)).route("GET", "/frame/current.bmp", lan)
      val afternoon = new FrameServer(dir, now = () => localEpoch(11, 30)).route("GET", "/frame/current.bmp", lan)
      assert(morning.body.toSeq != afternoon.body.toSeq)
    }
    test("wake at 23:45 shows tomorrow's morning photo") {
      val dir   = cacheWith(7)
      val early = new FrameServer(dir, now = () => localEpoch(23, 45)).route("GET", "/frame/current.bmp", lan)
      val onTime = new FrameServer(dir, now = () => localEpoch(24, 1)).route("GET", "/frame/current.bmp", lan)
      assert(early.body.toSeq == onTime.body.toSeq)
    }
    test("query strings are ignored") {
      assert(new FrameServer(cacheWith(1)).route("GET", "/frame/current.bmp?bat=80", lan).status == 200)
    }
    test("anything else is 404 or 405") {
      val s = new FrameServer(cacheWith(1))
      for p <- Seq("/", "/frame/p_1.bmp", "/frame/current.jpg", "/frame/../cache/index.tsv", "/etc/passwd", "/frame/current.bmp/") do
        assert(s.route("GET", p, lan).status == 404)
      assert(s.route("POST", "/frame/current.bmp", lan).status == 405)
    }
    test("missing image file is 503") {
      val dir = cacheWith(1)
      Files.delete(dir.resolve("480x800-cw").resolve("p_1.bmp"))
      assert(new FrameServer(dir).route("GET", "/frame/current.bmp", lan).status == 503)
    }
    val three = Vector(
      FrameSpec("hall", "192.168.1.41", 800, 480),
      FrameSpec("kitchen", "192.168.1.40", 480, 800, Rotation.Cw),
      FrameSpec("study", "192.168.1.42", 1200, 1600)
    )
    test("portrait frames show different photos in the same slot, each at its own size") {
      val dir = cacheWith(6, sizes = Seq("480x800-cw", "1200x1600"))
      for (h, m) <- Seq((0, 5), (11, 31), (18, 0)) do
        val s       = new FrameServer(dir, three, () => localEpoch(h, m))
        val kitchen = s.route("GET", "/frame/current.bmp", "192.168.1.40")
        val study   = s.route("GET", "/frame/current.bmp", "192.168.1.42")
        assert(kitchen.status == 200, study.status == 200)
        assert(kitchen.body(2) == 0, study.body(2) == 1) // served from 480x800-cw and 1200x1600
        assert(kitchen.body(3) != study.body(3))         // different photos
    }
    test("landscape frame uses the landscape pool and size folder") {
      val dir = cacheWith(2, sizes = Seq("480x800-cw", "1200x1600"))
      val s   = new FrameServer(dir, three, () => localEpoch(15, 0))
      assert(s.route("GET", "/frame/current.bmp", "192.168.1.41").status == 503) // no landscape photos yet
      cacheWith(3, Orientation.Landscape, Seq("800x480"), Some(dir))
      val r = s.route("GET", "/frame/current.bmp", "192.168.1.41")
      assert(r.status == 200, r.body(2) == 0)
    }
    test("unknown IP is 403 when frames are configured") {
      val s = new FrameServer(cacheWith(2), three)
      assert(s.route("GET", "/frame/current.bmp", "192.168.1.99").status == 403)
      assert(s.route("GET", "/frame/settings.json", "192.168.1.99").status == 403)
      assert(s.route("GET", "/frame/settings.json", "::ffff:192.168.1.40").status == 200)
    }
    test("admin page: photo counts, skipped photos, each frame's photo; open to any LAN IP") {
      val dir = cacheWith(6, sizes = Seq("480x800-cw", "1200x1600"))
      Skipped.writeAtomic(dir, Map("a_1.bmp" -> "landscape", "b_1.bmp" -> "landscape", "c_1.bmp" -> "square"))
      val two = three.filter(_.orientation == Orientation.Portrait)
      val r   = new FrameServer(dir, two, () => localEpoch(15, 0)).route("GET", "/admin", "192.168.1.99")
      val html = new String(r.body, "UTF-8")
      assert(r.status == 200, r.contentType.startsWith("text/html"))
      assert(html.contains("<td>portrait</td><td class=n>6</td>"), !html.contains("<td>landscape</td>"))
      assert(html.contains("2 landscape, 1 square"))
      assert(html.contains("<td>kitchen</td>"), html.contains("<td>study</td>"), html.contains(".bmp</td>"))
      assert(html.contains(" 00:00. A frame picks up")) // at 15:00 the next slot is midnight
    }
    test("admin page with an empty cache and a landscape frame") {
      val dir  = Files.createTempDirectory("cache")
      Skipped.writeAtomic(dir, Map("a_1.bmp" -> "landscape"))
      val html = str(new FrameServer(dir, three).route("GET", "/admin", lan))
      assert(html.contains("never (run the indexer)"), html.contains("<em>no photos</em>"))
      assert(!html.contains("Hearted but not shown")) // a landscape frame exists, so they come back next run
    }
    test("over a real socket") {
      val ss = new ServerSocket()
      ss.bind(new InetSocketAddress("127.0.0.1", 0))
      val server = new FrameServer(cacheWith(2))
      val logged = new java.util.concurrent.ConcurrentLinkedQueue[String]
      val t = new Thread(() => { for _ <- 1 to 3 do logged.add(server.handle(ss.accept())) })
      t.start()
      def get(path: String, extra: String = ""): String =
        val sock = new Socket("127.0.0.1", ss.getLocalPort)
        sock.getOutputStream.write(s"GET $path HTTP/1.1\r\nHost: x\r\n$extra\r\n".getBytes(US_ASCII))
        val out = new ByteArrayOutputStream
        sock.getInputStream.transferTo(out)
        sock.close()
        new String(out.toByteArray, US_ASCII)
      val settings = get("/frame/settings.json")
      val missing  = get("/nope")
      val image    = get("/frame/current.bmp", "X-OpenPaper-Battery-Millivolts: 5120\r\nX-OpenPaper-WiFi-RSSI: -59\r\nX-OpenPaper-Wakeup: timer\r\n")
      t.join()
      ss.close()
      assert(settings.startsWith("HTTP/1.0 200 OK\r\n"), settings.contains("Content-Type: application/json"))
      assert(settings.endsWith("}"), missing.startsWith("HTTP/1.0 404"))
      assert(image.startsWith("HTTP/1.0 200 OK\r\n"), image.contains("\r\nX-OpenPaper-Sleep-Seconds: "), image.contains("\r\nETag: \"p_"))
      val line = logged.toArray.map(_.toString).last
      assert(line.startsWith("GET /frame/current.bmp 200 sleep="), line.endsWith(" mV=5120 rssi=-59 wake=timer"))
    }
  }
