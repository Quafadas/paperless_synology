package frame

/** The read-only `/admin` page: what the frames can show, read from the cache on each request.
  * Nothing on it is taken from the request.
  */
object Admin:
  /** One photo pool: its size, and when the indexer last wrote it (epoch seconds), if it exists. */
  final case class Pool(orientation: Orientation, photos: Int, written: Option[Long])

  /** One frame and the photo this slot picks for it (None: empty pool). */
  final case class FrameRow(frame: FrameSpec, photo: Option[String])

  /** `yyyy-mm-dd hh:mm` in the NAS's local time. */
  def clock(epoch: Long): String =
    val (d, s) = LocalTime.at(epoch)
    f"$d ${s / 3600}%02d:${s / 60 % 60}%02d"

  def escape(s: String): String =
    s.flatMap {
      case '<' => "&lt;"; case '>' => "&gt;"; case '&' => "&amp;"; case '"' => "&quot;"; case c => c.toString
    }

  /** @param skipped kind (`portrait`, `landscape`, `square`) → how many hearted photos no frame can show
    * @param nextChange epoch second of the next slot
    */
  def page(now: Long, pools: Seq[Pool], skipped: Map[String, Int], frames: Seq[FrameRow], nextChange: Long): String =
    val poolRows = pools.map { p =>
      val written = p.written.fold("never (run the indexer)")(clock)
      s"<tr><td>${p.orientation.label}</td><td class=n>${p.photos}</td><td>$written</td></tr>"
    }
    val skippedLine =
      if skipped.values.sum == 0 then ""
      else
        val parts = skipped.toSeq.filter(_._2 > 0).sorted.map((k, n) => s"$n $k")
        s"<p>Hearted but not shown, because no frame hangs their way: ${parts.mkString(", ")}.</p>"
    val frameRows = frames.map { r =>
      val f  = r.frame
      val ip = if f.ip == Frames.AnyIp then "any" else f.ip
      s"<tr><td>${escape(f.name)}</td><td>${escape(ip)}</td><td>${f.sizeDir}</td><td>${f.orientation.label}</td>" +
        s"<td>${r.photo.fold("<em>no photos</em>")(escape)}</td></tr>"
    }
    s"""<!DOCTYPE html>
       |<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
       |<title>Photo frames</title>
       |<style>
       |body{font:15px/1.4 system-ui,sans-serif;margin:2em auto;max-width:48em;padding:0 1em;color:#222}
       |table{border-collapse:collapse;margin:.5em 0 1.5em}td,th{padding:.3em .8em;border-bottom:1px solid #ddd;text-align:left}
       |td.n{text-align:right;font-variant-numeric:tabular-nums}.dim{color:#777}
       |</style></head><body>
       |<h1>Photo frames</h1>
       |<h2>Photos available</h2>
       |<table><tr><th>Pool</th><th>Photos</th><th>Index written</th></tr>
       |${poolRows.mkString("\n")}
       |</table>
       |$skippedLine
       |<h2>Frames</h2>
       |<table><tr><th>Frame</th><th>IP</th><th>Size</th><th>Pool</th><th>This slot's photo</th></tr>
       |${frameRows.mkString("\n")}
       |</table>
       |<p>Next change ${clock(nextChange)}. A frame picks up its photo when it next wakes.</p>
       |<p class=dim>Page made ${clock(now)}. The indexer rewrites the pools when it runs.</p>
       |</body></html>
       |""".stripMargin
