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
    test("fnv1a known vector") {
      assert(Pick.fnv1a("a") == 0xaf63dc4c8601ec8cL)
    }
  }

object PhotoIndexTests extends TestSuite:
  val tests = Tests {
    test("parse skips junk and unsafe file names") {
      val text = "# comment\nb\tb.jpg\na\ta.jpg\nbad line\nx\t../etc/passwd\ny\tfoo.png\n"
      assert(PhotoIndex.parse(text) == Vector(Entry("b", "b.jpg"), Entry("a", "a.jpg")))
    }
    test("writeAtomic then read round-trips, sorted, no temp left") {
      val dir = Files.createTempDirectory("idx")
      PhotoIndex.writeAtomic(dir, Seq(Entry("2", "p_2.jpg"), Entry("1", "p_1.jpg")))
      assert(PhotoIndex.read(dir) == Vector(Entry("1", "p_1.jpg"), Entry("2", "p_2.jpg")))
      PhotoIndex.writeAtomic(dir, Seq(Entry("3", "p_3.jpg")))
      assert(PhotoIndex.read(dir) == Vector(Entry("3", "p_3.jpg")))
      assert(!Files.exists(dir.resolve("index.tsv.tmp")))
    }
    test("missing index reads empty") {
      assert(PhotoIndex.read(Files.createTempDirectory("idx")).isEmpty)
    }
    test("writeAtomic rejects unsafe names") {
      val dir = Files.createTempDirectory("idx")
      val r = scala.util.Try(PhotoIndex.writeAtomic(dir, Seq(Entry("1", "../x.jpg"))))
      assert(r.failed.get.isInstanceOf[IllegalArgumentException])
    }
  }

object ConfigTests extends TestSuite:
  val tests = Tests {
    test("defaults and overrides") {
      val c = Config.parse("port = 9000 # comment\napi=http://127.0.0.1:5000/\ncrop.bias=0.2\nspaces=personal\n")
      assert(c.port == 9000, c.apiBase == "http://127.0.0.1:5000", c.cropBias == 0.2, c.spaces == Seq("personal"))
      assert(c.jpegQuality == 90, c.cropMode == "cover")
    }
    test("favourites call override from DevTools capture") {
      val c = Config.parse("favourites.personal = api=SYNO.Foto.Browse.Item&method=list_with_filter&version=1&favorite=true\n")
      assert(c.favourites("personal").contains("list_with_filter"), c.favourites("shared").contains("FotoTeam"))
      assert(Config.parseParams(c.favourites("personal")).last == ("favorite" -> "true"))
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
