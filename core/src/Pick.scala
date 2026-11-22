package frame

/** Which photo a frame shows in a slot. Stateless: the choice depends only on the slot's date, slot
  * index, the frame's place among its orientation's frames and the index contents, so a retried wake
  * shows the same photo.
  *
  * Slots are numbered consecutively (two per day). The `m` frames of one orientation share a single
  * walk through the pool: in slot `s`, frame `k` (0 until m) takes position `s * m + k`. A cycle is
  * `floor(n / m) * m` positions, the start of one pseudo-random permutation of the index, so a slot
  * never straddles two permutations. Hence frames never show the same photo in the same slot (while
  * n >= m), and nothing repeats within a cycle. With one frame a cycle is the whole pool; with more,
  * up to m - 1 photos sit a cycle out and the next permutation brings them back. The cycle restarts
  * when the weekly index changes size, or a frame is added or removed.
  */
object Pick:
  /** Consecutive slot number: two per day. */
  def slotNumber(date: LocalDate, slotIndex: Int): Long =
    date.epochDay * Slots.slots.length + slotIndex

  /** Index (0 until n) of the photo frame `k` of `m` shows in this slot. */
  def pick(date: LocalDate, slotIndex: Int, n: Int, k: Int = 0, m: Int = 1): Int =
    require(n > 0, "empty index")
    require(m > 0 && k >= 0 && k < m, s"bad frame share $k of $m")
    val seq   = slotNumber(date, slotIndex) * m + k
    val len   = if n >= m then (n / m * m).toLong else n.toLong // n < m: repeats are unavoidable
    val cycle = Math.floorDiv(seq, len)
    val pos   = Math.floorMod(seq, len).toInt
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
