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

  def cacheWith(n: Int): Path =
    val dir = Files.createTempDirectory("cache")
    val entries = (1 to n).map { i =>
      Files.write(dir.resolve(s"p_$i.jpg"), Array[Byte](0xff.toByte, 0xd8.toByte, i.toByte))
      Entry(i.toString, s"p_$i.jpg")
    }
    PhotoIndex.writeAtomic(dir, entries)
    dir

  def str(r: Response) = new String(r.body, US_ASCII)

  val tests = Tests {
    test("settings carries sleep to next slot") {
      val s = new FrameServer(cacheWith(3), () => localEpoch(15, 0))
      val r = s.route("GET", "/frame/settings.json")
      assert(r.status == 200, str(r) == """{"timeout":32400,"image":"/frame/current.jpg"}""")
    }
    test("settings with empty cache retries in an hour") {
      val s = new FrameServer(Files.createTempDirectory("empty"), () => localEpoch(15, 0))
      assert(str(s.route("GET", "/frame/settings.json")).contains("\"timeout\":3600"))
    }
    test("image is a cached JPEG and stable within a slot") {
      val dir = cacheWith(5)
      val a   = new FrameServer(dir, () => localEpoch(11, 31)).route("GET", "/frame/current.jpg")
      val b   = new FrameServer(dir, () => localEpoch(18, 0)).route("GET", "/frame/current.jpg")
      val c   = new FrameServer(dir, () => localEpoch(11, 15)).route("GET", "/frame/current.jpg") // early wake
      assert(a.status == 200, a.contentType == "image/jpeg", a.body.toSeq == b.body.toSeq, a.body.toSeq == c.body.toSeq)
    }
    test("consecutive slots show different photos") {
      val dir = cacheWith(5)
      val morning   = new FrameServer(dir, () => localEpoch(0, 5)).route("GET", "/frame/current.jpg")
      val afternoon = new FrameServer(dir, () => localEpoch(11, 30)).route("GET", "/frame/current.jpg")
      assert(morning.body.toSeq != afternoon.body.toSeq)
    }
    test("wake at 23:45 shows tomorrow's morning photo") {
      val dir   = cacheWith(7)
      val early = new FrameServer(dir, () => localEpoch(23, 45)).route("GET", "/frame/current.jpg")
      val onTime = new FrameServer(dir, () => localEpoch(24, 1)).route("GET", "/frame/current.jpg")
      assert(early.body.toSeq == onTime.body.toSeq)
    }
    test("query strings are ignored") {
      assert(new FrameServer(cacheWith(1)).route("GET", "/frame/current.jpg?bat=80").status == 200)
    }
    test("anything else is 404 or 405") {
      val s = new FrameServer(cacheWith(1))
      for p <- Seq("/", "/frame/p_1.jpg", "/frame/../cache/index.tsv", "/etc/passwd", "/frame/current.jpg/") do
        assert(s.route("GET", p).status == 404)
      assert(s.route("POST", "/frame/current.jpg").status == 405)
    }
    test("missing image file is 503") {
      val dir = cacheWith(1)
      Files.delete(dir.resolve("p_1.jpg"))
      assert(new FrameServer(dir).route("GET", "/frame/current.jpg").status == 503)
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
