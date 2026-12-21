// Image work for frame-indexer: decode JPEG/PNG, crop/scale onto a white canvas, dither to the
// e-paper panel's six colours, write a 4-bit BMP. JPEG encoding is kept for the tests' input images.
// Vendored stb headers (public domain / MIT): stb_image + stb_image_write from github.com/nothings/stb
// @ 6b5799bae8a1fe3792691ef4b72ae26434c3e799, stb_image_resize2 v2.51 from
// github.com/nothings/stb_image_resize @ a4f303e34a92d1410d510cbe85a1781ce4b8c9fd.

#include <stdlib.h>
#include <string.h>
#include <math.h>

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

// --- Spectra 6 e-paper output ---------------------------------------------------------------
//
// The paperlesspaper offline firmware (github.com/paperlesspaper/paperlesspaper-firmware-offline)
// shows a 4-bit, top-down BMP of exactly the panel size as it is: each nibble is a panel colour
// code. Anything else it dithers itself against ideal colours (#00FF00 green and so on), which
// looks washed out on this panel (spike 3). So we dither here, against the colours the panel
// really shows, one palette per panel (`panel`: 0 = 7.3", 1 = 13.3"; Panel.ordinal in Frames.scala).
//
// 7.3" (800 x 480): the measured values from the firmware's Web UI (web/src/profiles/new.json),
// scaled by its per-channel matrix (1.576, 1.462, 1.380) so the panel's grey-ish white is white.
//
// 13.3" (1200 x 1600, the "L"): the Web UI has no profile for it. These are the measured sRGB solid
// colours from docs.paperlesspaper.de/panels/dke-13-3-inch (black 33,42,57; white 192,192,197;
// blue 7,87,173; green 78,107,88; red 163,33,44; yellow 207,191,33), scaled per channel by
// (220/192, 219/192, 210/197) so that its white lands on the 7.3" white above and both panels
// get the same tone pipeline.

#define FRAME_COLOURS 6
#define FRAME_PANELS 2
static const int frame_palettes[FRAME_PANELS][FRAME_COLOURS][3] = {
  { // 7.3"
    {  33,  28,  44 },  // black
    { 220, 219, 210 },  // white
    {  61, 105, 172 },  // blue
    {  80,  97,  81 },  // green
    { 137,  35,  23 },  // red
    { 232, 193,  68 },  // yellow
  },
  { // 13.3"
    {  38,  48,  61 },  // black
    { 220, 219, 210 },  // white
    {   8,  99, 184 },  // blue
    {  89, 122,  94 },  // green
    { 187,  38,  47 },  // red
    { 237, 218,  35 },  // yellow
  },
};
// Panel colour code (BMP nibble) for each palette entry above.
static const unsigned char frame_code[FRAME_COLOURS] = { 0, 6, 1, 2, 3, 5 };

// Colour table written into the BMP: what each code is meant to be (viewers only; the panel ignores it).
static const unsigned char frame_table[16][3] = {
  {0,0,0}, {0,0,255}, {0,255,0}, {255,0,0}, {255,255,255}, {255,255,0}, {255,255,255},
};

static unsigned char clamp255(double v) { return v < 0 ? 0 : v > 255 ? 255 : (unsigned char)(v + 0.5); }

// Saturation (1 = unchanged) around Rec. 601 luma, then a sigmoidal contrast curve of strength
// `contrast` centred on mid-grey (0 = unchanged; the same curve as ImageMagick -sigmoidal-contrast).
static void frame_tone(unsigned char *rgb, int n, double saturation, double contrast) {
  unsigned char lut[256];
  for (int i = 0; i < 256; i++) {
    if (contrast <= 0) { lut[i] = (unsigned char)i; continue; }
    double u = i / 255.0;
    double lo = 1.0 / (1.0 + exp(contrast * 0.5)), hi = 1.0 / (1.0 + exp(-contrast * 0.5));
    double s = 1.0 / (1.0 + exp(contrast * (0.5 - u)));
    lut[i] = clamp255(255.0 * (s - lo) / (hi - lo));
  }
  for (int i = 0; i < n; i++) {
    unsigned char *p = rgb + (size_t)i * 3;
    double l = 0.299 * p[0] + 0.587 * p[1] + 0.114 * p[2];
    for (int c = 0; c < 3; c++) p[c] = lut[clamp255(l + saturation * (p[c] - l))];
  }
}

static int frame_nearest(const int (*pal)[3], int r, int g, int b) {
  int best = 0;
  long best_d = -1;
  for (int k = 0; k < FRAME_COLOURS; k++) {
    long dr = r - pal[k][0], dg = g - pal[k][1], db = b - pal[k][2];
    long d = dr * dr + dg * dg + db * db;
    if (best_d < 0 || d < best_d) { best_d = d; best = k; }
  }
  return best;
}

// Serpentine Floyd-Steinberg onto the palette. Writes one palette index per pixel into `idx`.
static int frame_dither(const unsigned char *rgb, int w, int h, const int (*pal)[3], unsigned char *idx) {
  float *err = (float *)calloc((size_t)(w + 2) * 3 * 2, sizeof(float)); // two rows, one pixel margin each side
  if (!err) return 1;
  float *cur = err, *next = err + (size_t)(w + 2) * 3;
  for (int y = 0; y < h; y++) {
    int ltr = (y % 2) == 0, dir = ltr ? 1 : -1;
    memset(next, 0, (size_t)(w + 2) * 3 * sizeof(float));
    for (int i = 0; i < w; i++) {
      int x = ltr ? i : w - 1 - i;
      const unsigned char *p = rgb + ((size_t)y * w + x) * 3;
      float *e = cur + (size_t)(x + 1) * 3;
      int v[3];
      for (int c = 0; c < 3; c++) { float f = p[c] + e[c]; v[c] = f < 0 ? 0 : f > 255 ? 255 : (int)(f + 0.5f); }
      int k = frame_nearest(pal, v[0], v[1], v[2]);
      idx[(size_t)y * w + x] = (unsigned char)k;
      for (int c = 0; c < 3; c++) {
        float q = (float)(v[c] - pal[k][c]);
        cur [(size_t)(x + 1 + dir) * 3 + c] += q * 7 / 16;
        next[(size_t)(x + 1 - dir) * 3 + c] += q * 3 / 16;
        next[(size_t)(x + 1) * 3 + c]       += q * 5 / 16;
        next[(size_t)(x + 1 + dir) * 3 + c] += q * 1 / 16;
      }
    }
    float *t = cur; cur = next; next = t;
  }
  free(err);
  return 0;
}

static void put_le16(unsigned char *p, unsigned v) { p[0] = v & 255; p[1] = (v >> 8) & 255; }
static void put_le32(unsigned char *p, unsigned v) { put_le16(p, v & 0xffff); put_le16(p + 2, v >> 16); }

// Writes palette indices (w x h, as the frame hangs) as a 4-bit top-down BMP of panel colour codes,
// turned for the panel: rotation 0 = as is, 1 = 90 degrees clockwise, 2 = 90 degrees counter-clockwise.
static int frame_bmp(const unsigned char *idx, int w, int h, int rotation, unsigned char **out, int *out_len) {
  int ow = rotation ? h : w, oh = rotation ? w : h;
  int stride = ((ow * 4 + 31) / 32) * 4;
  int offset = 14 + 40 + 16 * 4;
  size_t len = (size_t)offset + (size_t)stride * oh;
  unsigned char *b = (unsigned char *)calloc(len, 1);
  if (!b) return 1;
  b[0] = 'B'; b[1] = 'M';
  put_le32(b + 2, (unsigned)len);
  put_le32(b + 10, (unsigned)offset);
  put_le32(b + 14, 40);
  put_le32(b + 18, (unsigned)ow);
  put_le32(b + 22, (unsigned)(-oh));  // negative height: rows top-down, as the firmware requires
  put_le16(b + 26, 1);
  put_le16(b + 28, 4);
  put_le32(b + 34, (unsigned)(stride * oh));
  put_le32(b + 38, 2835); put_le32(b + 42, 2835);
  put_le32(b + 46, 16);
  for (int i = 0; i < 16; i++) {
    unsigned char *e = b + 54 + i * 4;
    e[0] = frame_table[i][2]; e[1] = frame_table[i][1]; e[2] = frame_table[i][0];
  }
  for (int oy = 0; oy < oh; oy++) {
    unsigned char *row = b + offset + (size_t)oy * stride;
    for (int ox = 0; ox < ow; ox++) {
      int x, y;
      if (rotation == 1)      { x = oy;         y = h - 1 - ox; }  // clockwise
      else if (rotation == 2) { x = w - 1 - oy; y = ox; }          // counter-clockwise
      else                    { x = ox;         y = oy; }
      unsigned char code = frame_code[idx[(size_t)y * w + x]];
      row[ox / 2] |= (ox % 2) ? code : (unsigned char)(code << 4);  // left pixel in the high nibble
    }
  }
  *out = b;
  *out_len = (int)len;
  return 0;
}

// Decodes `in`, scales source rect (sx,sy,sw,sh) into dest rect (dx,dy,dw,dh) on a white
// canvas_w x canvas_h canvas (the picture as the frame hangs), adjusts saturation and contrast,
// dithers it to the colours of panel `panel` (see frame_palettes) and returns it as a 4-bit BMP turned by `rotation` (see frame_bmp).
// Returns 0 ok, 1 decode failed, 2 bad geometry, 3 resize failed, 4 encode failed, 5 out of memory.
int frame_render(const unsigned char *in, int in_len,
                 int sx, int sy, int sw, int sh,
                 int dx, int dy, int dw, int dh,
                 int canvas_w, int canvas_h,
                 double saturation, double contrast, int rotation, int panel,
                 unsigned char **out, int *out_len) {
  int w, h, comp;
  if (rotation < 0 || rotation > 2 || panel < 0 || panel >= FRAME_PANELS) return 2;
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

  frame_tone(canvas, canvas_w * canvas_h, saturation, contrast);
  unsigned char *idx = (unsigned char *)malloc((size_t)canvas_w * canvas_h);
  if (!idx) { free(canvas); return 5; }
  int rc = frame_dither(canvas, canvas_w, canvas_h, frame_palettes[panel], idx);
  free(canvas);
  if (rc) { free(idx); return 5; }
  rc = frame_bmp(idx, canvas_w, canvas_h, rotation, out, out_len);
  free(idx);
  return rc ? 5 : 0;
}

void frame_free(unsigned char *p) { free(p); }
