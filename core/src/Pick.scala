package frame

/** Which photo a slot shows. Stateless: the choice depends only on the slot's date, slot index and the
  * index contents, so a retried wake shows the same photo.
  *
  * Slots are numbered consecutively (two per day). Each run of `n` consecutive slots walks one
  * pseudo-random permutation of the index, so no photo repeats until every photo has been shown
  * (the cycle restarts when the weekly index changes size).
  */
object Pick:
  /** Consecutive slot number: two per day. */
  def slotNumber(date: LocalDate, slotIndex: Int): Long =
    date.epochDay * Slots.slots.length + slotIndex

  /** Index (0 until n) of the photo for this slot. */
  def pick(date: LocalDate, slotIndex: Int, n: Int): Int =
    require(n > 0, "empty index")
    val seq   = slotNumber(date, slotIndex)
    val cycle = Math.floorDiv(seq, n.toLong)
    val pos   = Math.floorMod(seq, n.toLong).toInt
    permutation(n, cycle)(pos)

  /** Fisher–Yates shuffle of 0 until n seeded by the cycle number (deterministic, no java.util.Random dependency). */
  def permutation(n: Int, seed: Long): Array[Int] =
    val a   = Array.tabulate(n)(identity)
    var rng = fnv1a(s"cycle:$seed")
    var i   = n - 1
    while i > 0 do
      rng = splitmix(rng)
      val j = Math.floorMod(rng, (i + 1).toLong).toInt
      val t = a(i); a(i) = a(j); a(j) = t
      i -= 1
    a

  /** 64-bit FNV-1a over UTF-8 bytes. Stable across platforms, unlike String.hashCode semantics guarantees. */
  def fnv1a(s: String): Long =
    var h = 0xcbf29ce484222325L
    for b <- s.getBytes("UTF-8") do
      h ^= (b & 0xff)
      h *= 0x100000001b3L
    h

  private def splitmix(x: Long): Long =
    var z = x + 0x9e3779b97f4a7c15L
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL
    z ^ (z >>> 31)
