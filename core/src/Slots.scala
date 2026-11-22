package frame

/** When the frame wakes, and which slot a wake belongs to.
  *
  * Everything is worked out from the request time, so early or late wakes self-correct.
  */
object Slots:
  /** Slot start times, seconds since local midnight: 00:00 and 11:30. */
  val slots: Vector[Int] = Vector(0, 11 * 3600 + 30 * 60)

  /** Wakes up to 20 minutes early count as on time. */
  val tol: Int = 20 * 60

  val day: Int = 86400

  /** Index of the slot this wake belongs to, and seconds to sleep until the next one. */
  def plan(nowSec: Int): (Int, Int) =
    val shifted = (nowSec + tol) % day
    val current = slots.lastIndexWhere(_ <= shifted) match
      case -1 => slots.length - 1
      case i  => i
    val next  = slots.find(_ > shifted).getOrElse(slots.head + day)
    val sleep = ((next - nowSec) % day + day) % day
    (current, sleep)
