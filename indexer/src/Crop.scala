package frame

/** Where the source pixels go on the 480 × 800 canvas. Source rect (sx, sy, sw, sh) is scaled into
  * destination rect (dx, dy, dw, dh); the rest of the canvas is white.
  */
final case class Placement(sx: Int, sy: Int, sw: Int, sh: Int, dx: Int, dy: Int, dw: Int, dh: Int)

object Crop:
  val Width  = 480
  val Height = 800

  /** "cover" fills the frame and crops the excess; "contain" shows the whole photo with white bars.
    *
    * @param bias vertical position of a cover crop on a photo taller than 3:5: 0 = keep the top,
    *             0.5 = centre. Below 0.5 keeps more headroom (risk 4: heads clipped).
    */
  def place(w: Int, h: Int, mode: String, bias: Double, outW: Int = Width, outH: Int = Height): Placement =
    require(w > 0 && h > 0, s"bad source size ${w}x$h")
    val b = bias.max(0.0).min(1.0)
    mode match
      case "contain" =>
        val scale = math.min(outW.toDouble / w, outH.toDouble / h)
        val dw    = math.max(1, math.round(w * scale).toInt).min(outW)
        val dh    = math.max(1, math.round(h * scale).toInt).min(outH)
        Placement(0, 0, w, h, (outW - dw) / 2, (outH - dh) / 2, dw, dh)
      case "cover" =>
        // compare w/h with outW/outH without floating point
        if w.toLong * outH > h.toLong * outW then // wider than the frame: trim the sides, centred
          val sw = math.max(1, math.round(h.toDouble * outW / outH).toInt).min(w)
          Placement((w - sw) / 2, 0, sw, h, 0, 0, outW, outH)
        else // taller than the frame: trim top and bottom by bias
          val sh = math.max(1, math.round(w.toDouble * outH / outW).toInt).min(h)
          Placement(0, math.round((h - sh) * b).toInt, w, sh, 0, 0, outW, outH)
      case other => throw new IllegalArgumentException(s"crop.mode must be cover or contain, not $other")

  def isPortrait(w: Int, h: Int): Boolean = h > w
