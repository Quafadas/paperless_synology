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

  /** A cache with `n` photos of orientation `o`, rendered in each of `sizes`. Bytes: JPEG magic, size tag, i. */
  def cacheWith(n: Int, o: Orientation = Orientation.Portrait, sizes: Seq[String] = Seq("480x800"), dir0: Option[Path] = None): Path =
    val dir = dir0.getOrElse(Files.createTempDirectory("cache"))
    val entries = (1 to n).map { i =>
      for (size, t) <- sizes.zipWithIndex do
        Files.createDirectories(dir.resolve(size))
        Files.write(dir.resolve(size).resolve(s"p_$i.jpg"), Array[Byte](0xff.toByte, 0xd8.toByte, t.toByte, i.toByte))
      Entry(i.toString, s"p_$i.jpg")
    }
    PhotoIndex.writeAtomic(dir, o, entries)
    dir

  val lan = "192.168.1.40"

  def str(r: Response) = new String(r.body, US_ASCII)

  val tests = Tests {
    test("settings carries sleep to next slot") {
      val s = new FrameServer(cacheWith(3), now = () => localEpoch(15, 0))
      val r = s.route("GET", "/frame/settings.json", lan)
      assert(r.status == 200, str(r) == """{"timeout":32400,"image":"/frame/current.jpg"}""")
    }
    test("settings with empty cache retries in an hour") {
      val s = new FrameServer(Files.createTempDirectory("empty"), now = () => localEpoch(15, 0))
      assert(str(s.route("GET", "/frame/settings.json", lan)).contains("\"timeout\":3600"))
    }
    test("image is a cached JPEG and stable within a slot") {
      val dir = cacheWith(5)
      val a   = new FrameServer(dir, now = () => localEpoch(11, 31)).route("GET", "/frame/current.jpg", lan)
      val b   = new FrameServer(dir, now = () => localEpoch(18, 0)).route("GET", "/frame/current.jpg", lan)
      val c   = new FrameServer(dir, now = () => localEpoch(11, 15)).route("GET", "/frame/current.jpg", lan) // early wake
      assert(a.status == 200, a.contentType == "image/jpeg", a.body.toSeq == b.body.toSeq, a.body.toSeq == c.body.toSeq)
    }
    test("consecutive slots show different photos") {
      val dir = cacheWith(5)
      val morning   = new FrameServer(dir, now = () => localEpoch(0, 5)).route("GET", "/frame/current.jpg", lan)
      val afternoon = new FrameServer(dir, now = () => localEpoch(11, 30)).route("GET", "/frame/current.jpg", lan)
      assert(morning.body.toSeq != afternoon.body.toSeq)
    }
    test("wake at 23:45 shows tomorrow's morning photo") {
      val dir   = cacheWith(7)
      val early = new FrameServer(dir, now = () => localEpoch(23, 45)).route("GET", "/frame/current.jpg", lan)
      val onTime = new FrameServer(dir, now = () => localEpoch(24, 1)).route("GET", "/frame/current.jpg", lan)
      assert(early.body.toSeq == onTime.body.toSeq)
    }
    test("query strings are ignored") {
      assert(new FrameServer(cacheWith(1)).route("GET", "/frame/current.jpg?bat=80", lan).status == 200)
    }
    test("anything else is 404 or 405") {
      val s = new FrameServer(cacheWith(1))
      for p <- Seq("/", "/frame/p_1.jpg", "/frame/../cache/index.tsv", "/etc/passwd", "/frame/current.jpg/") do
        assert(s.route("GET", p, lan).status == 404)
      assert(s.route("POST", "/frame/current.jpg", lan).status == 405)
    }
    test("missing image file is 503") {
      val dir = cacheWith(1)
      Files.delete(dir.resolve("480x800").resolve("p_1.jpg"))
      assert(new FrameServer(dir).route("GET", "/frame/current.jpg", lan).status == 503)
    }
    val three = Vector(
      FrameSpec("hall", "192.168.1.41", 800, 480),
      FrameSpec("kitchen", "192.168.1.40", 480, 800),
      FrameSpec("study", "192.168.1.42", 1200, 1600)
    )
    test("portrait frames show different photos in the same slot, each at its own size") {
      val dir = cacheWith(6, sizes = Seq("480x800", "1200x1600"))
      for (h, m) <- Seq((0, 5), (11, 31), (18, 0)) do
        val s       = new FrameServer(dir, three, () => localEpoch(h, m))
        val kitchen = s.route("GET", "/frame/current.jpg", "192.168.1.40")
        val study   = s.route("GET", "/frame/current.jpg", "192.168.1.42")
        assert(kitchen.status == 200, study.status == 200)
        assert(kitchen.body(2) == 0, study.body(2) == 1) // served from 480x800 and 1200x1600
        assert(kitchen.body(3) != study.body(3))         // different photos
    }
    test("landscape frame uses the landscape pool and size folder") {
      val dir = cacheWith(2, sizes = Seq("480x800", "1200x1600"))
      val s   = new FrameServer(dir, three, () => localEpoch(15, 0))
      assert(s.route("GET", "/frame/current.jpg", "192.168.1.41").status == 503) // no landscape photos yet
      assert(str(s.route("GET", "/frame/settings.json", "192.168.1.41")).contains("\"timeout\":3600"))
      cacheWith(3, Orientation.Landscape, Seq("800x480"), Some(dir))
      assert(s.route("GET", "/frame/current.jpg", "192.168.1.41").status == 200)
      assert(str(s.route("GET", "/frame/settings.json", "192.168.1.41")).contains("\"timeout\":32400"))
    }
    test("unknown IP is 403 when frames are configured") {
      val s = new FrameServer(cacheWith(2), three)
      assert(s.route("GET", "/frame/current.jpg", "192.168.1.99").status == 403)
      assert(s.route("GET", "/frame/settings.json", "192.168.1.99").status == 403)
      assert(s.route("GET", "/frame/settings.json", "::ffff:192.168.1.40").status == 200)
    }
    test("over a real socket") {
      val ss = new ServerSocket()
      ss.bind(new InetSocketAddress("127.0.0.1", 0))
      val server = new FrameServer(cacheWith(2))
      val t = new Thread(() => { server.handle(ss.accept()); server.handle(ss.accept()); () })
      t.start()
      def get(path: String): String =
        val sock = new Socket("127.0.0.1", ss.getLocalPort)
        sock.getOutputStream.write(s"GET $path HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(US_ASCII))
        val out = new ByteArrayOutputStream
        sock.getInputStream.transferTo(out)
        sock.close()
        new String(out.toByteArray, US_ASCII)
      val settings = get("/frame/settings.json")
      val missing  = get("/nope")
      t.join()
      ss.close()
      assert(settings.startsWith("HTTP/1.0 200 OK\r\n"), settings.contains("Content-Type: application/json"))
      assert(settings.endsWith("}"), missing.startsWith("HTTP/1.0 404"))
    }
  }
