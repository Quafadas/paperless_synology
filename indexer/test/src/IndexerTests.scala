package frame

import java.io.ByteArrayOutputStream
import java.net.{InetSocketAddress, ServerSocket}
import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.nio.file.{Files, Path}
import scala.collection.mutable
import utest.*

/** Synthetic test photos: a vertical gradient, so crops and scaling are visible. */
object TestImages:
  def jpeg(w: Int, h: Int): Array[Byte] =
    val rgb = new Array[Byte](w * h * 3)
    for y <- 0 until h; x <- 0 until w do
      val i = (y * w + x) * 3
      rgb(i) = (255 * y / h).toByte; rgb(i + 1) = (255 * x / w).toByte; rgb(i + 2) = 128.toByte
    Images.encodeRgb(rgb, w, h)

  /** Top half one colour, bottom half another, to see where the top of the picture ends up. */
  def twoTone(w: Int, h: Int, top: (Int, Int, Int), bottom: (Int, Int, Int)): Array[Byte] =
    val rgb = new Array[Byte](w * h * 3)
    for y <- 0 until h; x <- 0 until w do
      val (r, g, b) = if y < h / 2 then top else bottom
      val i = (y * w + x) * 3
      rgb(i) = r.toByte; rgb(i + 1) = g.toByte; rgb(i + 2) = b.toByte
    Images.encodeRgb(rgb, w, h, 100)

  /** Panel colour code (BMP nibble) at (x, y) of a top-down 4-bit BMP. */
  def code(bmp: Array[Byte], x: Int, y: Int): Int =
    def le(i: Int) = (0 until 4).map(k => (bmp(i + k) & 0xff) << (8 * k)).sum
    val (w, _, _, _) = Images.bmpInfo(bmp)
    val b = bmp(le(10) + y * (((w * 4 + 31) / 32) * 4) + x / 2) & 0xff
    if x % 2 == 0 then b >> 4 else b & 15

  /** Share of pixels in the rect showing colour code `c` (dithering scatters a few others). */
  def share(bmp: Array[Byte], c: Int, x0: Int, x1: Int, y0: Int, y1: Int): Double =
    val hits = for x <- x0 until x1; y <- y0 until y1 yield if code(bmp, x, y) == c then 1 else 0
    hits.sum.toDouble / hits.size

object HttpClientTests extends TestSuite:
  val tests = Tests {
    test("parseUrl") {
      assert(HttpClient.parseUrl("http://127.0.0.1:5000/webapi/entry.cgi") == HttpClient.Url("127.0.0.1", 5000, "/webapi/entry.cgi"))
      assert(HttpClient.parseUrl("http://nas") == HttpClient.Url("nas", 80, "/"))
      assert(scala.util.Try(HttpClient.parseUrl("https://127.0.0.1:5001/")).failed.get.getMessage.contains("https"))
    }
    test("encode") {
      assert(HttpClient.encode("""["thumbnail"] ä&=""") == "%5B%22thumbnail%22%5D%20%C3%A4%26%3D")
    }
    test("parseResponse and dechunk") {
      val raw = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
      val r   = HttpClient.parseResponse(raw.getBytes(US_ASCII))
      assert(r.status == 200, r.header("Content-Type").contains("text/plain"), r.text == "hello world")
    }
    test("postForm over a real socket") {
      val ss = new ServerSocket()
      ss.bind(new InetSocketAddress("127.0.0.1", 0))
      var request = ""
      val t = new Thread(() => {
        val s   = ss.accept()
        val in  = s.getInputStream
        val buf = new ByteArrayOutputStream
        // read head + body: body length is known from the request we send
        while !buf.toString(US_ASCII).contains("\r\n\r\n") do buf.write(in.read())
        val len = "Content-Length: (\\d+)".r.findFirstMatchIn(buf.toString(US_ASCII)).get.group(1).toInt
        for _ <- 0 until len do buf.write(in.read())
        request = buf.toString(US_ASCII)
        s.getOutputStream.write("HTTP/1.0 200 OK\r\nContent-Type: application/json\r\n\r\n{\"success\":true}".getBytes(US_ASCII))
        s.close()
      })
      t.start()
      val r = HttpClient.postForm(s"http://127.0.0.1:${ss.getLocalPort}/webapi/entry.cgi", Seq("api" -> "SYNO.API.Auth", "passwd" -> "p&w"))
      t.join(); ss.close()
      assert(r.status == 200, r.text == """{"success":true}""")
      assert(request.startsWith("POST /webapi/entry.cgi HTTP/1.0\r\n"), request.endsWith("api=SYNO.API.Auth&passwd=p%26w"))
    }
  }

object CropTests extends TestSuite:
  val tests = Tests {
    test("3:4 phone portrait: trims the sides, centred") {
      assert(Crop.place(960, 1280, "cover", 0.35, 480, 800) == Placement(96, 0, 768, 1280, 0, 0, 480, 800))
    }
    test("tall 9:16 portrait: trims top/bottom by bias") {
      val p = Crop.place(720, 1280, "cover", 0.25, 480, 800)
      assert(p.sw == 720, p.sh == 1200, p.sy == 20)
      assert(Crop.place(720, 1280, "cover", 0.0, 480, 800).sy == 0, Crop.place(720, 1280, "cover", 1.0, 480, 800).sy == 80)
    }
    test("exact 3:5 is untouched") {
      assert(Crop.place(480, 800, "cover", 0.5, 480, 800) == Placement(0, 0, 480, 800, 0, 0, 480, 800))
    }
    test("contain letterboxes a 3:4 photo") {
      assert(Crop.place(960, 1280, "contain", 0.5, 480, 800) == Placement(0, 0, 960, 1280, 0, 80, 480, 640))
    }
    test("landscape panel: 4:3 photo trims top/bottom by bias") {
      assert(Crop.place(1280, 960, "cover", 0.0, 800, 480) == Placement(0, 0, 1280, 768, 0, 0, 800, 480))
    }
    test("bad mode") {
      assert(scala.util.Try(Crop.place(1, 2, "stretch", 0, 480, 800)).isFailure)
    }
  }

object ImagesTests extends TestSuite:
  val tests = Tests {
    test("size reads JPEG header") {
      assert(Images.size(TestImages.jpeg(96, 128)) == (96, 128))
    }
    def render(
        src: Array[Byte], w: Int, h: Int, rot: Rotation, mode: String = "cover", sat: Double = 1.6, con: Double = 4.0,
        panel: Panel = Panel.Spectra73
    ) =
      val (sw, sh) = Images.size(src)
      Images.render(src, Crop.place(sw, sh, mode, 0.35, w, h), w, h, sat, con, rot, panel)
    test("render 960x1280 for a portrait-hung 7.3\" frame → 800x480 4-bit top-down BMP") {
      val out = render(TestImages.jpeg(960, 1280), 480, 800, Rotation.Cw)
      assert(Images.bmpInfo(out) == (800, 480, 4, true), out.length == 14 + 40 + 64 + 400 * 480)
    }
    test("render 960x1280 for a portrait-hung L → 1200x1600 BMP that fits the firmware's image slot") {
      val out = render(TestImages.jpeg(960, 1280), 1200, 1600, Rotation.None, panel = Panel.Spectra133)
      assert(Images.bmpInfo(out) == (1200, 1600, 4, true), out.length == 14 + 40 + 64 + 600 * 1600)
      assert(out.length <= 1200 * 1600 / 2 + 4096) // IMAGE_SLOT_SIZE in the offline firmware
    }
    test("each panel is dithered to its own measured colours") {
      // the L's measured green: solid green on the L, but not on the 7.3" (its green is darker)
      val src  = TestImages.twoTone(48, 80, (89, 122, 94), (89, 122, 94))
      val l    = render(src, 48, 80, Rotation.None, sat = 1, con = 0, panel = Panel.Spectra133)
      val s73  = render(src, 48, 80, Rotation.None, sat = 1, con = 0, panel = Panel.Spectra73)
      val green = 2
      assert(TestImages.share(l, green, 0, 48, 0, 80) > 0.9, TestImages.share(s73, green, 0, 48, 0, 80) < TestImages.share(l, green, 0, 48, 0, 80))
      assert(!l.sameElements(s73))
    }
    test("every pixel is one of the panel's six colour codes") {
      val out   = render(TestImages.jpeg(200, 120), 200, 120, Rotation.None)
      val codes = (for x <- 0 until 200; y <- 0 until 120 yield TestImages.code(out, x, y)).toSet
      assert(codes.subsetOf(Set(0, 1, 2, 3, 5, 6)), codes.size >= 3)
    }
    test("rotation puts the top of the picture where the frame hangs it") {
      // panel red on top, panel blue below: exact palette colours, so no tone change and little dithering
      val src = TestImages.twoTone(48, 80, (137, 35, 23), (61, 105, 172))
      val (red, blue) = (3, 1)
      val none = render(src, 48, 80, Rotation.None, sat = 1, con = 0)
      val cw   = render(src, 48, 80, Rotation.Cw, sat = 1, con = 0)
      val ccw  = render(src, 48, 80, Rotation.Ccw, sat = 1, con = 0)
      assert(Images.bmpInfo(none) == (48, 80, 4, true), Images.bmpInfo(cw) == (80, 48, 4, true))
      assert(TestImages.share(none, red, 0, 48, 0, 35) > 0.9, TestImages.share(none, blue, 0, 48, 45, 80) > 0.9)
      // turned clockwise, the top of the picture is on the panel's right
      assert(TestImages.share(cw, red, 45, 80, 0, 48) > 0.9, TestImages.share(cw, blue, 0, 35, 0, 48) > 0.9)
      assert(TestImages.share(ccw, red, 0, 35, 0, 48) > 0.9, TestImages.share(ccw, blue, 45, 80, 0, 48) > 0.9)
    }
    test("contain mode") {
      val out = render(TestImages.jpeg(960, 1280), 480, 800, Rotation.None, mode = "contain")
      assert(Images.bmpInfo(out) == (480, 800, 4, true))
      assert(TestImages.share(out, 6, 0, 480, 0, 70) == 1.0) // white bars above and below
    }
    test("garbage is rejected") {
      assert(scala.util.Try(Images.size(Array[Byte](1, 2, 3))).isFailure)
      assert(scala.util.Try(Images.render(Array[Byte](1, 2, 3), Placement(0, 0, 1, 1, 0, 0, 1, 1), 1, 1, 1, 0, Rotation.None, Panel.Spectra73)).isFailure)
      assert(scala.util.Try(Images.bmpInfo(Array[Byte](1, 2, 3))).isFailure)
    }
    test("bad geometry is rejected, not a crash") {
      val src = TestImages.jpeg(64, 64)
      assert(scala.util.Try(Images.render(src, Placement(0, 0, 65, 64, 0, 0, 480, 800), 480, 800, 1, 0, Rotation.Cw, Panel.Spectra73)).isFailure)
    }
  }

object SynologyApiTests extends TestSuite:
  val page = ujson.read("""{"data":{"list":[
    {"id":40808,"filename":"a.jpg","type":"photo","additional":{"thumbnail":{"cache_key":"40808_1633659236","xl":"ready","unit_id":40808},"resolution":{"width":3024,"height":4032},"orientation":1}},
    {"id":40809,"filename":"v.mp4","type":"video","additional":{"thumbnail":{"cache_key":"40809_1","xl":"ready"}}},
    {"id":40810,"filename":"b.jpg","type":"photo","additional":{"thumbnail":{"cache_key":"40810_2","xl":"broken"}}},
    {"id":40811,"filename":"c.jpg","type":"photo"}
  ]},"success":true}""")

  val tests = Tests {
    test("parseItems keeps photos with a ready XL thumbnail") {
      assert(SynologyApi.parseItems(page, "personal") == Vector(Favourite("personal", 40808, "40808_1633659236", "a.jpg")))
      assert(SynologyApi.listSize(page) == 4)
    }
    test("favourite key and file name") {
      val f = Favourite("shared", 12, "12_99", "x.jpg")
      assert(f.key == "s12", f.file == "s12_12_99.bmp", PhotoIndex.isSafeFile(f.file))
      assert(PhotoIndex.isSafeFile(Favourite("shared", 123456789L, "x" * 300, "x.jpg").file))
      assert(PhotoIndex.isSafeFile(Favourite("personal", 1, "../../x", "").file))
    }
    test("API error surfaces the code, and redirects hint at HTTPS") {
      val api1 = new SynologyApi(Config(), (_, _) => HttpResponse(200, Map.empty, """{"success":false,"error":{"code":400}}""".getBytes(UTF_8)))
      assert(scala.util.Try(api1.login(Account("a", "b", None))).failed.get.getMessage.contains("400"))
      val api404 = new SynologyApi(Config(), (_, _) => HttpResponse(200, Map.empty, """{"success":false,"error":{"code":404}}""".getBytes(UTF_8)))
      val msg404 = scala.util.Try(api404.login(Account("a", "b", Some("tok")))).failed.get.getMessage
      assert(msg404.contains("404"), msg404.contains("device token was revoked"))
      val api2 = new SynologyApi(Config(), (_, _) => HttpResponse(302, Map("location" -> "https://x:5001/"), Array.emptyByteArray))
      assert(scala.util.Try(api2.login(Account("a", "b", None))).failed.get.getMessage.contains("HTTPS"))
    }
  }

/** In-memory Synology Photos: accounts, favourites per (account, space), thumbnails per item. */
final class FakeSynology(
    passwords: Map[String, String],
    favs: Map[(String, String), Seq[(Long, Int, Int)]], // (account, space) -> (id, w, h)
    failThumb: Set[Long] = Set.empty
):
  val calls = mutable.ArrayBuffer.empty[Map[String, String]]
  private val sessions = mutable.Map.empty[String, String]

  def json(s: String) = HttpResponse(200, Map("content-type" -> "application/json"), s.getBytes(UTF_8))

  def http(@annotation.unused url: String, params: Seq[(String, String)]): HttpResponse =
    val p = params.toMap
    calls += p
    def user = p.get("_sid").flatMap(sessions.get)
    (p("api"), p("method")) match
      case ("SYNO.API.Auth", "login") =>
        if passwords.get(p("account")).contains(p("passwd")) then
          val sid = s"sid-${p("account")}"; sessions(sid) = p("account")
          json(s"""{"success":true,"data":{"sid":"$sid"}}""")
        else json("""{"success":false,"error":{"code":400}}""")
      case ("SYNO.API.Auth", "logout") => json("""{"success":true}""")
      case (api, "list_with_filter") if user.isDefined && p.get("favorite").contains("[true]") => // the call spike 2 captured
        val space = if api.startsWith("SYNO.FotoTeam") then "shared" else "personal"
        val all   = favs.getOrElse((user.get, space), Nil)
        val page  = all.slice(p("offset").toInt, p("offset").toInt + p("limit").toInt)
        val items = page.map((id, _, _) => s"""{"id":$id,"filename":"$id.jpg","type":"photo","additional":{"thumbnail":{"cache_key":"${id}_1","xl":"ready"}}}""")
        json(s"""{"success":true,"data":{"list":[${items.mkString(",")}]}}""")
      case (_, "get") if user.isDefined =>
        val id = p("id").toLong
        if failThumb.contains(id) then HttpResponse(500, Map.empty, Array.emptyByteArray)
        else
          val (_, w, h) = favs.values.flatten.find(_._1 == id).get
          HttpResponse(200, Map("content-type" -> "image/jpeg"), TestImages.jpeg(w, h))
      case _ => json("""{"success":false,"error":{"code":119}}""")

object IndexerEndToEndTests extends TestSuite:
  def setup(): FrameRoot =
    val root = FrameRoot(Files.createTempDirectory("frame"))
    Files.createDirectories(root.cache)
    root

  val accounts = Seq(Account("simon", "pw1", None), Account("anna", "pw2", None))
  val conf     = Config(pageSize = 2, spaces = Seq("personal", "shared")) // the fake serves both spaces
  val quiet: String => Unit = _ => ()

  def images(p: Path): Set[String] =
    if !Files.isDirectory(p) then Set.empty
    else Files.list(p).toArray.map(_.asInstanceOf[Path].getFileName.toString).filter(n => n.endsWith(".bmp") || n.endsWith(".jpg")).toSet

  def portrait(root: FrameRoot) = PhotoIndex.read(root.cache, Orientation.Portrait)
  def p480(root: FrameRoot)     = root.cache.resolve("480x800-cw") // the default frame: 7.3" hung in portrait

  val tests = Tests {
    test("merges accounts, dedupes shared items, skips landscape, pages") {
      val fake = FakeSynology(
        Map("simon" -> "pw1", "anna" -> "pw2"),
        Map(
          ("simon", "personal") -> Seq((1L, 96, 128), (2L, 128, 96), (3L, 90, 160)),
          ("simon", "shared")   -> Seq((10L, 96, 128)),
          ("anna", "shared")    -> Seq((10L, 96, 128), (11L, 96, 128))
        )
      )
      val root = setup()
      val code = new Indexer(root, conf, accounts, new SynologyApi(conf, fake.http), quiet).run()
      val idx  = portrait(root)
      assert(code == 0, idx.map(_.id) == Vector("p1", "p3", "s10", "s11"))
      assert(images(p480(root)) == idx.map(_.file).toSet, images(root.cache).isEmpty)
      assert(!Files.exists(root.cache.resolve("landscape.tsv"))) // no landscape frame configured
      idx.foreach(e => assert(Images.bmpInfo(Files.readAllBytes(p480(root).resolve(e.file))) == (800, 480, 4, true)))
      // the shared item hearted by both is fetched once
      assert(fake.calls.count(c => c.get("method").contains("get") && c.get("id").contains("10")) == 1)

      // second week: one heart removed, nothing re-fetched except the new one
      val fake2 = FakeSynology(
        Map("simon" -> "pw1", "anna" -> "pw2"),
        Map(("simon", "personal") -> Seq((1L, 96, 128), (4L, 96, 128)), ("anna", "shared") -> Seq((11L, 96, 128)))
      )
      val code2 = new Indexer(root, conf, accounts, new SynologyApi(conf, fake2.http), quiet).run()
      assert(code2 == 0, portrait(root).map(_.id) == Vector("p1", "p4", "s11"))
      assert(fake2.calls.count(_.get("method").contains("get")) == 1)
      assert(images(p480(root)).size == 3)
    }
    test("a wrong password keeps last week's photos and deletes nothing") {
      val root = setup()
      val favs = Map(("simon", "personal") -> Seq((1L, 96, 128)), ("anna", "personal") -> Seq((2L, 96, 128)))
      new Indexer(root, conf, accounts, new SynologyApi(conf, FakeSynology(Map("simon" -> "pw1", "anna" -> "pw2"), favs).http), quiet).run()
      val changed = FakeSynology(Map("simon" -> "pw1", "anna" -> "NEW"), favs)
      val code    = new Indexer(root, conf, accounts, new SynologyApi(conf, changed.http), quiet).run()
      assert(code == 1, portrait(root).map(_.id) == Vector("p1", "p2"), images(p480(root)).size == 2)
    }
    test("an empty favourites list does not wipe a working cache") {
      val root = setup()
      val one  = FakeSynology(Map("simon" -> "pw1"), Map(("simon", "personal") -> Seq((1L, 96, 128))))
      new Indexer(root, conf, accounts.take(1), new SynologyApi(conf, one.http), quiet).run()
      val none = FakeSynology(Map("simon" -> "pw1"), Map.empty)
      val code = new Indexer(root, conf, accounts.take(1), new SynologyApi(conf, none.http), quiet).run()
      assert(code == 1, portrait(root).size == 1)
    }
    test("one bad thumbnail is a partial run, the rest are cached") {
      val root = setup()
      val fake = FakeSynology(Map("simon" -> "pw1"), Map(("simon", "personal") -> Seq((1L, 96, 128), (2L, 96, 128))), failThumb = Set(2L))
      val code = new Indexer(root, conf, accounts.take(1), new SynologyApi(conf, fake.http), quiet).run()
      assert(code == 1, portrait(root).map(_.id) == Vector("p1"))
    }
    test("all logins failing on first run writes no index") {
      val root = setup()
      val fake = FakeSynology(Map.empty, Map.empty)
      val code = new Indexer(root, conf, accounts, new SynologyApi(conf, fake.http), quiet).run()
      assert(code == 1, !Files.exists(root.cache.resolve("portrait.tsv")))
    }
    test("several frames: a pool per orientation, a render per panel size") {
      val frames = Config.parse(
        "frame.kitchen = 192.168.1.40 480x800\nframe.study = 192.168.1.42 600x1000\nframe.hall = 192.168.1.41 800x480\n"
      ).frames
      val c    = conf.copy(frames = frames)
      val fake = FakeSynology(Map("simon" -> "pw1"), Map(("simon", "personal") -> Seq((1L, 96, 128), (2L, 128, 96), (3L, 64, 64))))
      val root = setup()
      assert(new Indexer(root, c, accounts.take(1), new SynologyApi(c, fake.http), quiet).run() == 0)
      assert(portrait(root).map(_.id) == Vector("p1"), PhotoIndex.read(root.cache, Orientation.Landscape).map(_.id) == Vector("p2"))
      def size(dir: String, id: String) =
        val (w, h, _, _) = Images.bmpInfo(Files.readAllBytes(root.cache.resolve(dir).resolve(s"${id}_${id.drop(1)}_1.bmp")))
        (w, h)
      assert(size("480x800", "p1") == (480, 800), size("600x1000", "p1") == (600, 1000), size("800x480", "p2") == (800, 480))
      assert(images(root.cache.resolve("800x480")).size == 1, images(root.cache.resolve("480x800")).size == 1) // square photo 3 skipped
      assert(fake.calls.count(_.get("method").contains("get")) == 3)
    }
    test("skipped photos are remembered: a warm run downloads nothing, a new landscape frame brings them back") {
      val root = setup()
      val favs = Map(("simon", "personal") -> Seq((1L, 96, 128), (2L, 128, 96), (3L, 64, 64)))
      def run(c: Config) =
        val fake = FakeSynology(Map("simon" -> "pw1"), favs)
        val code = new Indexer(root, c, accounts.take(1), new SynologyApi(c, fake.http), quiet).run()
        (code, fake.calls.count(_.get("method").contains("get")))
      assert(run(conf) == (0, 3))
      assert(Skipped.read(root.cache) == Map("p2_2_1.bmp" -> "landscape", "p3_3_1.bmp" -> "square"))
      assert(run(conf) == (0, 0)) // everything cached or known to be skipped; prune kept skipped.tsv
      assert(Files.exists(root.cache.resolve(Skipped.FileName)), portrait(root).map(_.id) == Vector("p1"))

      val both = conf.copy(frames = Frames.Default :+ FrameSpec("hall", "192.168.1.41", 800, 480))
      assert(run(both) == (0, 1)) // only the landscape photo is fetched again; the square one stays skipped
      assert(PhotoIndex.read(root.cache, Orientation.Landscape).map(_.id) == Vector("p2"))
      assert(Skipped.read(root.cache) == Map("p3_3_1.bmp" -> "square"))
    }
    test("a partial run keeps the skipped list") {
      val root = setup()
      val favs = Map(("simon", "personal") -> Seq((1L, 96, 128)), ("anna", "personal") -> Seq((2L, 128, 96)))
      new Indexer(root, conf, accounts, new SynologyApi(conf, FakeSynology(Map("simon" -> "pw1", "anna" -> "pw2"), favs).http), quiet).run()
      val changed = FakeSynology(Map("simon" -> "pw1", "anna" -> "NEW"), favs)
      assert(new Indexer(root, conf, accounts, new SynologyApi(conf, changed.http), quiet).run() == 1)
      assert(Skipped.read(root.cache) == Map("p2_2_1.bmp" -> "landscape"))
    }
    test("a new panel size renders the missing size; a removed one is pruned with the old layout") {
      val root = setup()
      val favs = Map(("simon", "personal") -> Seq((1L, 96, 128), (2L, 96, 128)))
      new Indexer(root, conf, accounts.take(1), new SynologyApi(conf, FakeSynology(Map("simon" -> "pw1"), favs).http), quiet).run()
      // leftovers from the single-frame layout
      Files.write(root.cache.resolve("index.tsv"), "p1\tp1_1_1.jpg\n".getBytes(UTF_8))
      Files.write(root.cache.resolve("p1_1_1.jpg"), Array[Byte](1))
      Files.createDirectories(root.cache.resolve("480x800")) // JPEG renders from before spike 3
      Files.write(root.cache.resolve("480x800").resolve("p1_1_1.jpg"), Array[Byte](1))
      Files.createDirectories(root.cache.resolve("keep-me"))

      val c2   = conf.copy(frames = Vector(FrameSpec("big", "192.168.1.42", 600, 1000)))
      val fake = FakeSynology(Map("simon" -> "pw1"), favs)
      assert(new Indexer(root, c2, accounts.take(1), new SynologyApi(c2, fake.http), quiet).run() == 0)
      assert(fake.calls.count(_.get("method").contains("get")) == 2) // 600x1000 was missing for both
      assert(images(root.cache.resolve("600x1000")).size == 2, !Files.exists(p480(root)))
      assert(!Files.exists(root.cache.resolve("index.tsv")), !Files.exists(root.cache.resolve("p1_1_1.jpg")))
      assert(!Files.exists(root.cache.resolve("480x800")))
      assert(Files.isDirectory(root.cache.resolve("keep-me")), portrait(root).size == 2)

      // a third run with the same frames fetches nothing
      val fake3 = FakeSynology(Map("simon" -> "pw1"), favs)
      assert(new Indexer(root, c2, accounts.take(1), new SynologyApi(c2, fake3.http), quiet).run() == 0)
      assert(fake3.calls.count(_.get("method").contains("get")) == 0)
    }
  }
