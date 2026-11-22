// Image work for frame-indexer: decode JPEG/PNG, crop/scale onto a white canvas, encode JPEG.
// Vendored stb headers (public domain / MIT): stb_image + stb_image_write from github.com/nothings/stb
// @ 6b5799bae8a1fe3792691ef4b72ae26434c3e799, stb_image_resize2 v2.51 from
// github.com/nothings/stb_image_resize @ a4f303e34a92d1410d510cbe85a1781ce4b8c9fd.

#include <stdlib.h>
#include <string.h>

#define STBI_ONLY_JPEG
#define STBI_ONLY_PNG
#define STBI_NO_STDIO
#define STB_IMAGE_IMPLEMENTATION
#include "stb_image.h"

#define STBI_WRITE_NO_STDIO
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include "stb_image_write.h"

#define STB_IMAGE_RESIZE_IMPLEMENTATION
#include "stb_image_resize2.h"

typedef struct { unsigned char *data; int len; int cap; int failed; } frame_buf;

static void frame_buf_write(void *ctx, void *data, int size) {
  frame_buf *b = (frame_buf *)ctx;
  if (b->failed) return;
  if (b->len + size > b->cap) {
    int cap = b->cap ? b->cap : 65536;
    while (cap < b->len + size) cap *= 2;
    unsigned char *n = (unsigned char *)realloc(b->data, cap);
    if (!n) { b->failed = 1; return; }
    b->data = n; b->cap = cap;
  }
  memcpy(b->data + b->len, data, size);
  b->len += size;
}

// Width and height of an encoded image without decoding it. Returns 0 on success.
int frame_info(const unsigned char *in, int in_len, int *w, int *h) {
  int comp;
  return stbi_info_from_memory(in, in_len, w, h, &comp) ? 0 : 1;
}

// Encodes w*h RGB pixels as JPEG into a malloc'd buffer (*out, *out_len). Free with frame_free.
int frame_encode(const unsigned char *rgb, int w, int h, int quality, unsigned char **out, int *out_len) {
  frame_buf b = {0};
  if (!stbi_write_jpg_to_func(frame_buf_write, &b, w, h, 3, rgb, quality) || b.failed) {
    free(b.data);
    return 1;
  }
  *out = b.data;
  *out_len = b.len;
  return 0;
}

// Decodes `in`, scales source rect (sx,sy,sw,sh) into dest rect (dx,dy,dw,dh) on a white
// canvas_w x canvas_h canvas, and encodes the canvas as JPEG.
// Returns 0 ok, 1 decode failed, 2 bad geometry, 3 resize failed, 4 encode failed, 5 out of memory.
int frame_render(const unsigned char *in, int in_len,
                 int sx, int sy, int sw, int sh,
                 int dx, int dy, int dw, int dh,
                 int canvas_w, int canvas_h, int quality,
                 unsigned char **out, int *out_len) {
  int w, h, comp;
  unsigned char *src = stbi_load_from_memory(in, in_len, &w, &h, &comp, 3);
  if (!src) return 1;
  if (sx < 0 || sy < 0 || sw <= 0 || sh <= 0 || sx + sw > w || sy + sh > h ||
      dx < 0 || dy < 0 || dw <= 0 || dh <= 0 || dx + dw > canvas_w || dy + dh > canvas_h) {
    stbi_image_free(src);
    return 2;
  }
  unsigned char *canvas = (unsigned char *)malloc((size_t)canvas_w * canvas_h * 3);
  if (!canvas) { stbi_image_free(src); return 5; }
  memset(canvas, 255, (size_t)canvas_w * canvas_h * 3);

  // Resize straight into the canvas: output pointer at (dx,dy), stride = canvas row.
  unsigned char *ok = stbir_resize_uint8_srgb(
      src + ((size_t)sy * w + sx) * 3, sw, sh, (stbir_int64)w * 3,
      canvas + ((size_t)dy * canvas_w + dx) * 3, dw, dh, (stbir_int64)canvas_w * 3,
      STBIR_RGB);
  stbi_image_free(src);
  if (!ok) { free(canvas); return 3; }

  int rc = frame_encode(canvas, canvas_w, canvas_h, quality, out, out_len);
  free(canvas);
  return rc ? 4 : 0;
}

void frame_free(unsigned char *p) { free(p); }
