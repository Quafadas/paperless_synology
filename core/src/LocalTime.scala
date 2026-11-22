package frame

import scala.scalanative.posix.time.{localtime_r, time, time_t, tm}
import scala.scalanative.unsafe.*

/** A local calendar date. Days since 1970-01-01 come from the civil-date algorithm, no tables. */
final case class LocalDate(year: Int, month: Int, day: Int):
  override def toString: String = f"$year%04d-$month%02d-$day%02d"

  /** Days since 1970-01-01 (Howard Hinnant's days_from_civil). */
  def epochDay: Long =
    val y   = if month <= 2 then year - 1 else year
    val era = (if y >= 0 then y else y - 399) / 400
    val yoe = y - era * 400
    val mp  = (month + 9) % 12
    val doy = (153 * mp + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    era.toLong * 146097 + doe - 719468

/** Wall-clock time in the NAS's timezone, via libc `localtime_r` (java.time is not in Scala Native).
  * The NAS timezone setting handles Zurich daylight saving.
  */
object LocalTime:
  /** Seconds since the Unix epoch. */
  def epochNow(): Long = time(null).toLong

  /** Local date and seconds since local midnight for an epoch second. */
  def at(epochSec: Long): (LocalDate, Int) =
    val t = stackalloc[time_t]()
    !t = epochSec.toSize.asInstanceOf[time_t]
    val out = stackalloc[tm]()
    if localtime_r(t, out) == null then throw new RuntimeException(s"localtime_r failed for $epochSec")
    val sec  = out._1
    val min  = out._2
    val hour = out._3
    val mday = out._4
    val mon  = out._5
    val year = out._6
    (LocalDate(year + 1900, mon + 1, mday), hour * 3600 + min * 60 + sec)
