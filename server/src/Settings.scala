package frame

/** The JSON the frame fetches from `/frame/settings.json`.
  *
  * CONFIRM IN SPIKE 3: the paperlesspaper offline firmware is beta and its settings format is not
  * documented. This is the one place to change once a flashed frame shows which fields it reads
  * (field name, and whether `timeout` is seconds or minutes).
  */
object Settings:
  /** Retry after this long when there is no index yet (first boot, or a broken cache). */
  val RetrySec: Int = 3600

  def render(sleepSec: Int, imagePath: String = "/frame/current.jpg"): String =
    s"""{"timeout":$sleepSec,"image":"$imagePath"}"""
