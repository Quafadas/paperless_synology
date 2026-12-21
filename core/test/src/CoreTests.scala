package frame

import java.nio.file.Files
import utest.*

object SlotsTests extends TestSuite:
  def hm(h: Int, m: Int): Int = h * 3600 + m * 60

  val tests = Tests {
    test("on-time midnight wake is slot 0, sleeps to 11:30") {
      assert(Slots.plan(hm(0, 0)) == (0, hm(11, 30)))
    }
    test("early wake at 23:45 counts as tomorrow's slot 0") {
      assert(Slots.plan(hm(23, 45)) == (0, hm(11, 45)))
    }
    test("early wake at 11:15 counts as slot 1, sleeps to midnight") {
      assert(Slots.plan(hm(11, 15)) == (1, hm(12, 45)))
    }
    test("late afternoon wake is slot 1") {
      assert(Slots.plan(hm(15, 0)) == (1, hm(9, 0)))
    }
    test("wake at 23:30 is still slot 1, sleeps 30 min") {
      assert(Slots.plan(hm(23, 30)) == (1, hm(0, 30)))
    }
    test("sleep is always within a day and positive") {
      for s <- 0 until Slots.day by 60 do
        val (slot, sleep) = Slots.plan(s)
        assert(slot >= 0, slot < Slots.slots.length, sleep > 0, sleep <= Slots.day)
    }
  }

object PickTests extends TestSuite:
  val tests = Tests {
    test("epochDay") {
      assert(LocalDate(1970, 1, 1).epochDay == 0)
      assert(LocalDate(2000, 3, 1).epochDay == 11017)
      assert(LocalDate(2026, 11, 22).epochDay == 20779)
    }
    test("same slot, same photo") {
      val d = LocalDate(2026, 11, 22)
      assert(Pick.pick(d, 1, 37) == Pick.pick(d, 1, 37))
    }
    test("no repeats within a cycle of n slots") {
      val n     = 23
      val start = LocalDate(2026, 11, 22).epochDay * 2
      // walk 3 full cycles, aligned to cycle boundaries
      val first = Math.floorDiv(start, n.toLong) * n + n
      for c <- 0 until 3 do
        val picks = (0 until n).map { k =>
          val seq = first + c * n + k
          val pos = Math.floorMod(seq, n.toLong).toInt
          Pick.permutation(n, Math.floorDiv(seq, n.toLong))(pos)
        }
        assert(picks.toSet == (0 until n).toSet)
    }
    test("pick agrees with slotNumber walk") {
      val d   = LocalDate(2026, 11, 22)
      val seq = Pick.slotNumber(d, 1)
      assert(seq == 20779L * 2 + 1)
      assert(Pick.pick(d, 1, 5) == Pick.permutation(5, seq / 5)((seq % 5).toInt))
    }
    test("single photo") {
      assert(Pick.pick(LocalDate(2026, 1, 1), 0, 1) == 0)
    }
    test("one frame of one is the plain walk") {
      val d = LocalDate(2026, 11, 22)
      for slot <- 0 to 1 do assert(Pick.pick(d, slot, 9, 0, 1) == Pick.pick(d, slot, 9))
    }
    test("frames of one orientation never show the same photo in a slot") {
      for n <- Seq(3, 7, 40); m <- Seq(1, 2, 3); month <- 1 to 12; day <- 1 to 28; slot <- 0 to 1 do
        val picks = (0 until m).map(k => Pick.pick(LocalDate(2026, month, day), slot, n, k, m))
        assert(picks.distinct.size == m)
    }
    test("no photo repeats across all frames until the pool is shown") {
      // 3 frames, 12 photos: each run of 4 slots (aligned to a cycle) shows every photo exactly once
      val (n, m) = (12, 3)
      val seq0   = LocalDate(2026, 1, 1).epochDay * 2
      val first  = Iterator.from(0).map(seq0 + _).find(s => s * m % n == 0).get
      def at(seq: Long) = (LocalDate(2026, 1, 1 + ((seq - seq0) / 2).toInt), ((seq - seq0) % 2).toInt)
      for c <- 0 until 3 do
        val picks = for s <- 0 until n / m; k <- 0 until m yield
          val (d, slot) = at(first + c * (n / m) + s)
          Pick.pick(d, slot, n, k, m)
        assert(picks.sorted == (0 until n))
    }
    test("3 frames, 11 photos: no repeat within a cycle of 9, at most 2 sit out") {
      val (n, m) = (11, 3)
      val seq0   = LocalDate(2026, 1, 1).epochDay * 2
      val first  = Iterator.from(0).map(seq0 + _).find(s => s * m % 9 == 0).get
      def at(seq: Long) = (LocalDate(2026, 1, 1 + ((seq - seq0) / 2).toInt), ((seq - seq0) % 2).toInt)
      for c <- 0 until 4 do
        val picks = for s <- 0 until 3; k <- 0 until m yield
          val (d, slot) = at(first + c * 3 + s)
          Pick.pick(d, slot, n, k, m)
        assert(picks.distinct.size == 9)
    }
    test("bad frame share is rejected") {
      assert(scala.util.Try(Pick.pick(LocalDate(2026, 1, 1), 0, 5, 2, 2)).isFailure)
    }
    test("fnv1a known vector") {
      assert(Pick.fnv1a("a") == 0xaf63dc4c8601ec8cL)
    }
  }

object PhotoIndexTests extends TestSuite:
  val tests = Tests {
    test("parse skips junk and unsafe file names") {
      val text = "# comment\nb\tb.bmp\na\ta.bmp\nbad line\nx\t../etc/passwd\ny\tfoo.png\nz\told.jpg\n"
      assert(PhotoIndex.parse(text) == Vector(Entry("b", "b.bmp"), Entry("a", "a.bmp")))
    }
    test("writeAtomic then read round-trips, sorted, no temp left, one file per orientation") {
      val dir = Files.createTempDirectory("idx")
      PhotoIndex.writeAtomic(dir, Orientation.Portrait, Seq(Entry("2", "p_2.bmp"), Entry("1", "p_1.bmp")))
      assert(PhotoIndex.read(dir, Orientation.Portrait) == Vector(Entry("1", "p_1.bmp"), Entry("2", "p_2.bmp")))
      PhotoIndex.writeAtomic(dir, Orientation.Portrait, Seq(Entry("3", "p_3.bmp")))
      assert(PhotoIndex.read(dir, Orientation.Portrait) == Vector(Entry("3", "p_3.bmp")))
      assert(PhotoIndex.read(dir, Orientation.Landscape).isEmpty)
      assert(Files.exists(dir.resolve("portrait.tsv")), !Files.exists(dir.resolve("portrait.tsv.tmp")))
    }
    test("missing index reads empty") {
      assert(PhotoIndex.read(Files.createTempDirectory("idx"), Orientation.Portrait).isEmpty)
    }
    test("writeAtomic rejects unsafe names") {
      val dir = Files.createTempDirectory("idx")
      val r = scala.util.Try(PhotoIndex.writeAtomic(dir, Orientation.Portrait, Seq(Entry("1", "../x.bmp"))))
      assert(r.failed.get.isInstanceOf[IllegalArgumentException])
    }
  }

object ConfigTests extends TestSuite:
  val tests = Tests {
    test("defaults and overrides") {
      val c = Config.parse("port = 9000 # comment\napi=http://127.0.0.1:5000/\ncrop.bias=0.2\nspaces=personal\n")
      assert(c.port == 9000, c.apiBase == "http://127.0.0.1:5000", c.cropBias == 0.2, c.spaces == Seq("personal"))
      assert(c.saturation == 1.6, c.contrast == 4.0, c.cropMode == "cover")
      val t = Config.parse("image.saturation = 1\nimage.contrast = 0\n")
      assert(t.saturation == 1.0, t.contrast == 0.0)
    }
    test("favourites call override from DevTools capture") {
      val c = Config.parse("favourites.personal = api=SYNO.Foto.Browse.Item&method=list_with_filter&version=1&favorite=true\n")
      assert(c.favourites("personal").contains("list_with_filter"), c.favourites("shared").contains("FotoTeam"))
      assert(Config.parseParams(c.favourites("personal")).last == ("favorite" -> "true"))
    }
    test("no frame lines: one 7.3\" frame hung in portrait, for any IP") {
      val f = Config.parse("").frames
      assert(f == Vector(FrameSpec("frame", "*", 480, 800, Rotation.Cw)))
      assert(f.head.orientation == Orientation.Portrait, f.head.panelSize == (800, 480), f.head.sizeDir == "480x800-cw")
    }
    test("frames parse, sorted by name") {
      val c = Config.parse("frame.study = 192.168.1.42 1200x1600\nframe.hall = 192.168.1.41 800x480\nframe.kitchen=192.168.1.40  480x800\n")
      assert(c.frames.map(_.name) == Vector("hall", "kitchen", "study"))
      assert(c.frames.head == FrameSpec("hall", "192.168.1.41", 800, 480), c.frames.head.orientation == Orientation.Landscape)
      assert(c.frames(2).sizeDir == "1200x1600", c.frames(2).orientation == Orientation.Portrait)
    }
    test("a turned frame: orientation as it hangs, file at panel size, own cache folder") {
      val c = Config.parse("frame.living = 192.168.1.50 480x800 cw\nframe.hall = 192.168.1.41 480x800 ccw\n")
      val Seq(hall, living) = c.frames
      assert(living == FrameSpec("living", "192.168.1.50", 480, 800, Rotation.Cw), hall.rotation == Rotation.Ccw)
      assert(living.orientation == Orientation.Portrait, living.panelSize == (800, 480))
      assert(living.sizeDir == "480x800-cw", hall.sizeDir == "480x800-ccw")
      assert(Frames.sizes(c.frames, Orientation.Portrait).size == 2) // a render per rotation
      assert(Seq("480x800", "480x800-cw", "800x480-ccw").forall(Frames.SizeDir.matches), !Frames.SizeDir.matches("480x800-up"))
    }
    test("bad frame lines are rejected") {
      for line <- Seq(
          "frame.a = 192.168.1.40",            // no size
          "frame.a = 192.168.1.400 480x800",   // bad IP
          "frame.a = host 480x800",            // names are not resolved
          "frame.a = 192.168.1.40 800x800",    // square
          "frame.a = 192.168.1.40 480x9000",   // too big
          "frame.a = 192.168.1.40 480x800 90", // rotation is cw or ccw
          "frame.a = 192.168.1.40 480x800 cw x",
          "frame.a/b = 192.168.1.40 480x800",  // name used in logs only, but keep it plain
          "frame.a = 192.168.1.40 480x800\nframe.b = 192.168.1.40 800x480" // shared IP
        )
      do assert(scala.util.Try(Config.parse(line)).isFailure)
    }
    test("frame lookup: exact IP wins over *, unknown is None") {
      val fs = Vector(FrameSpec("a", "192.168.1.40", 480, 800), FrameSpec("b", "192.168.1.41", 480, 800))
      assert(Frames.byIp(fs, "192.168.1.41").map(_.name) == Some("b"), Frames.byIp(fs, "::ffff:192.168.1.40").map(_.name) == Some("a"))
      assert(Frames.byIp(fs, "192.168.1.99").isEmpty)
      assert(Frames.byIp(fs :+ FrameSpec("c", "*", 480, 800), "192.168.1.99").map(_.name) == Some("c"))
    }
    test("panel from the image size the frame is sent") {
      assert(FrameSpec("p", "1.1.1.1", 480, 800, Rotation.Cw).panel == Panel.Spectra73)
      assert(FrameSpec("p", "1.1.1.1", 800, 480).panel == Panel.Spectra73)
      assert(FrameSpec("l", "1.1.1.2", 1200, 1600).panel == Panel.Spectra133)      // L hung in portrait
      assert(FrameSpec("l", "1.1.1.2", 1600, 1200, Rotation.Cw).panel == Panel.Spectra133) // L hung in landscape
      assert(FrameSpec("x", "1.1.1.3", 600, 448).panel == Panel.Spectra73)        // unknown size: 7.3" colours
    }
    test("share counts frames of the same orientation only") {
      val fs = Vector(FrameSpec("a", "1.1.1.1", 480, 800), FrameSpec("b", "1.1.1.2", 800, 480), FrameSpec("c", "1.1.1.3", 1200, 1600))
      assert(Frames.share(fs, fs(0)) == (0, 2), Frames.share(fs, fs(2)) == (1, 2), Frames.share(fs, fs(1)) == (0, 1))
      assert(Frames.sizes(fs, Orientation.Portrait).map(_.sizeDir) == Vector("480x800", "1200x1600"))
    }
    test("photo orientation") {
      assert(Orientation.of(3, 4).contains(Orientation.Portrait), Orientation.of(4, 3).contains(Orientation.Landscape))
      assert(Orientation.of(4, 4).isEmpty)
    }
    test("credentials") {
      val a = Config.parseCredentials("# who\nsimon\tpw1\nanna\tpw\t2\ttok\n".replace("pw\t2", "pw2"))
      assert(a == Vector(Account("simon", "pw1", None), Account("anna", "pw2", Some("tok"))))
      assert(!a.head.toString.contains("pw1"))
    }
  }

object LocalTimeTests extends TestSuite:
  val tests = Tests {
    test("now is sane") {
      val (d, s) = LocalTime.at(LocalTime.epochNow())
      assert(d.year >= 2024, s >= 0, s < 86400)
    }
    test("local date agrees with epoch day within a day") {
      val now     = LocalTime.epochNow()
      val (d, _)  = LocalTime.at(now)
      val utcDays = now / 86400
      assert(Math.abs(d.epochDay - utcDays) <= 1)
    }
  }
