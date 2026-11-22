package frame

import scala.scalanative.libc.string.memcpy
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Bindings to `frame_image.c` (stb_image, stb_image_resize2, stb_image_write). */
@extern
private object FrameImageC:
  def frame_info(in: Ptr[Byte], inLen: CInt, w: Ptr[CInt], h: Ptr[CInt]): CInt = extern
  def frame_encode(rgb: Ptr[Byte], w: CInt, h: CInt, quality: CInt, out: Ptr[Ptr[Byte]], outLen: Ptr[CInt]): CInt = extern
  def frame_render(
      in: Ptr[Byte], inLen: CInt,
      sx: CInt, sy: CInt, sw: CInt, sh: CInt,
      dx: CInt, dy: CInt, dw: CInt, dh: CInt,
      canvasW: CInt, canvasH: CInt, quality: CInt,
      out: Ptr[Ptr[Byte]], outLen: Ptr[CInt]
  ): CInt = extern
  def frame_free(p: Ptr[Byte]): Unit = extern

final class ImageException(msg: String) extends RuntimeException(msg)

object Images:
  /** (width, height) of an encoded JPEG or PNG, from its header. */
  def size(img: Array[Byte]): (Int, Int) =
    if img.isEmpty then throw new ImageException("empty image")
    val w = stackalloc[CInt]()
    val h = stackalloc[CInt]()
    if FrameImageC.frame_info(img.at(0), img.length, w, h) != 0 then throw new ImageException("not a JPEG or PNG")
    (!w, !h)

  /** Crops/scales `img` per `p` onto a white canvas and returns it as JPEG. */
  def render(img: Array[Byte], p: Placement, quality: Int, outW: Int = Crop.Width, outH: Int = Crop.Height): Array[Byte] =
    if img.isEmpty then throw new ImageException("empty image")
    val out = stackalloc[Ptr[Byte]]()
    val len = stackalloc[CInt]()
    val rc = FrameImageC.frame_render(img.at(0), img.length, p.sx, p.sy, p.sw, p.sh, p.dx, p.dy, p.dw, p.dh, outW, outH, quality, out, len)
    if rc != 0 then throw new ImageException(s"render failed (code $rc)")
    copyAndFree(!out, !len)

  /** Encodes packed RGB pixels (w*h*3 bytes) as JPEG. Used by tests and the fake API. */
  def encodeRgb(rgb: Array[Byte], w: Int, h: Int, quality: Int = 90): Array[Byte] =
    require(rgb.length == w * h * 3, "rgb size mismatch")
    val out = stackalloc[Ptr[Byte]]()
    val len = stackalloc[CInt]()
    if FrameImageC.frame_encode(rgb.at(0), w, h, quality, out, len) != 0 then throw new ImageException("encode failed")
    copyAndFree(!out, !len)

  private def copyAndFree(p: Ptr[Byte], n: Int): Array[Byte] =
    try
      val res = new Array[Byte](n)
      if n > 0 then memcpy(res.at(0), p, n.toCSize)
      res
    finally FrameImageC.frame_free(p)
