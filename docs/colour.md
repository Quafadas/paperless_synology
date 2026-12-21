# Colour and dithering

The frames use Spectra 6 e-ink panels: the 7.3" (800 × 480) on the wall today, and the 13.3" "L" (1200 × 1600) that the code is ready for. Each can show only six inks, and they are duller than screen colours. This page explains how `frame-indexer` turns a photo into our best attempt to look good on it. The code is in [frame_image.c](../indexer/resources/scala-native/frame_image.c) and [Crop.scala](../indexer/src/Crop.scala).

## Why we dither ourselves

The offline firmware (v0.1.41) accepts two kinds of picture:

| Input | What the firmware does | Result on this panel |
|---|---|---|
| JPEG, PNG, or a BMP of another size or depth | Dithers it on the frame against *ideal* colours (pure `#00FF00` green, `#FFFFFF` white, …) | Washed out. The real inks are much darker and less saturated than the ideal colours, so it picks the wrong ink too often. |
| 4-bit, top-down BMP of exactly the panel size (800 × 480, or 1200 × 1600 on the L) | Shows it as is (serial log: `4-bit BMP detected. Already dithered.`) | Exactly what we drew. |

Spike 3 tried both. Dithered BMP seemed best, so the indexer does all the colour work, and the frame only copies nibbles to the panel.

## Pipeline

Diagram

```mermaid
flowchart LR
    thumb["XL thumbnail<br/>(JPEG from Synology Photos)"] --> decode["decode<br/>stb_image"]
    decode --> crop["crop and place<br/>cover, bias 0.35"]
    crop --> resize["resize in linear light<br/>stb_image_resize2, sRGB"]
    resize --> tone["tone<br/>saturation 1.6, sigmoid contrast 4"]
    tone --> dither["serpentine Floyd-Steinberg<br/>onto the measured palette"]
    dither --> bmp["4-bit top-down BMP<br/>panel codes, turned cw or ccw"]
```

Everything happens on a canvas the size of the picture as it hangs (480 × 800 for the portrait frame). The canvas is turned to the panel's 800 × 480 only when the BMP is written.

## 1. Crop and place

`crop.mode = cover` (the default) fills the frame and trims the excess:

- **Photo wider than the frame:** trim the sides equally.
- **Photo taller than the frame:** trim top and bottom by `crop.bias`. 0 keeps the top, 0.5 centres, and the default 0.35 keeps more headroom, because a centred crop of a tall photo tends to cut off heads.

`crop.mode = contain` shows the whole photo on white bars instead.

## 2. Resize

`stbir_resize_uint8_srgb` scales in linear light, which avoids the darkened edges and muddy downscaling of naive sRGB averaging. The thumbnail is the Synology `xl` size (about 1280 px on the long side). For the 7.3" panel that is always a downscale. For the L's 1600 px it is an upscale of about 1.25×, so photos on the L will be a little soft until the indexer fetches originals (not done yet; iPhone originals are HEIC, which stb cannot decode).

## 3. Tone: saturation, then contrast

The inks are dull, so the photo is pushed before dithering:

- **Saturation** (`image.saturation`, default 1.6): each channel is moved away from the pixel's Rec. 601 luma (`0.299 R + 0.587 G + 0.114 B`) by this factor. 1 leaves the photo unchanged.
- **Contrast** (`image.contrast`, default 4): a sigmoidal S-curve centred on mid-grey, the same curve as ImageMagick's `-sigmoidal-contrast`, normalised so that 0 stays 0 and 255 stays 255. 0 leaves the photo unchanged. At 4 the curve maps:

  | in | 32 | 64 | 128 | 192 | 224 |
  |---|---|---|---|---|---|
  | out | 21 | 50 | 128 | 206 | 235 |

  Shadows get darker and highlights brighter, but nothing clips, so detail survives at both ends.

Both are a 256-entry lookup table and one pass over the pixels. Existing renders are not redone when they change: see [Tuning](#tuning).

## 4. Palette: what each panel really shows

The dither targets the colours the panel actually produces, not the ideal ones. Both panels have the same six inks and panel codes, but they measure differently (the L's red and yellow are much brighter), so each has its own palette. The indexer picks it from the size of the image sent to the panel (`Panel` in [Frames.scala](../core/src/Frames.scala)): 800 × 480 is the 7.3", 1200 × 1600 the L, and any other size gets the 7.3" palette. The indexer log shows the panel next to each frame.

| Ink | Panel code (nibble) | 7.3" RGB | L (13.3") RGB |
|---|---|---|---|
| black | 0 | (33, 28, 44) | (38, 48, 61) |
| white | 6 | (220, 219, 210) | (220, 219, 210) |
| blue | 1 | (61, 105, 172) | (8, 99, 184) |
| green | 2 | (80, 97, 81) | (89, 122, 94) |
| red | 3 | (137, 35, 23) | (187, 38, 47) |
| yellow | 5 | (232, 193, 68) | (237, 218, 35) |

Where the numbers come from:

- **7.3":** the measured colours from the firmware's Web UI profile (`web/src/profiles/new.json`), multiplied by its per-channel matrix (1.576, 1.462, 1.380), which scales the panel's greyish white up to near white.
- **L:** the Web UI has no profile for the 13.3" panel. The values are the camera-measured sRGB solid colours from [paperlesspaper's panel docs](https://docs.paperlesspaper.de/panels/dke-13-3-inch) (white measured at 192, 192, 197), scaled per channel by (220/192, 219/192, 210/197). That lands its white on the 7.3" white, so both panels get the same tone settings. The scaling is our choice, not theirs, and the values are untested on a real L.

The green ink is a dark olive; it looks almost black next to the others (the "black" test bar from spike 3). Because the palette knows this, the dither picks the green ink only where the photo is dark enough, and mixes lighter greens from the other inks.

## 5. Dither: serpentine Floyd–Steinberg

For each pixel, pick the nearest palette colour by squared RGB distance, then spread the error to the neighbours that are not yet done:

```
        ×   7/16
3/16  5/16  1/16
```

- **Serpentine:** even rows run left to right and odd rows right to left, with the weights mirrored. This avoids the diagonal "worm" patterns of a one-way scan.
- The error is kept as floats in two row buffers, and each pixel's value is clamped to 0–255 before the nearest-colour lookup.

Floyd–Steinberg was chosen because it is simple, fast, and a standard choice for photos on few-colour e-ink. Other methods (ordered or Bayer dithering, other error-diffusion kernels) were not tried.

## 6. BMP output

- Size: 800 × 480 for the 7.3" (about 190 KB), 1200 × 1600 for the L (960,118 bytes, inside the firmware's 964,096-byte image slot).

- 4 bits per pixel, top-down (negative height), pixel data at offset 118 (14 + 40 + 16 × 4). Two pixels per byte, the left pixel in the high nibble.
- Each nibble is a **panel colour code**, not a palette index. The colour table in the file holds the ideal colours, but only so that image viewers show something sensible; the firmware ignores it.
- **Rotation:** the frame never turns pictures itself. For a frame hung in portrait, `cw` (or `ccw`) in its `frame.conf` line writes the 480 × 800 canvas as an 800 × 480 BMP turned so that it is upright on the wall.

## Compared with paperlesspaper's own approach

In December 2026 we compared this pipeline with paperlesspaper's [panel docs](https://docs.paperlesspaper.de/panels/overview) and their dithering library [epdoptimize](https://github.com/paperlesspaper/epdoptimize). The core is the same as what their 7.3" docs recommend. Their own measurements back it: dithering against measured colours gave a photo error of 3.33 ΔE₀₀, against 5.42 for ideal colours.

| Step | Their 7.3" recommendation | Ours |
|---|---|---|
| Dither | Serpentine Floyd–Steinberg | Same |
| Target colours | Measured inks, error computed from the measured colours | Same idea; values from the Web UI profile, not their camera measurements |
| Contrast | S-curve on lightness, exponent 1.25 (1.5 "stronger") | Sigmoid, strength 4: about as steep (1.31× at mid-grey, theirs 1.25×) |
| Saturation | Lab chroma × 1.30 (1.65 "stronger"), lightness kept | RGB around luma × 1.6: stronger, and shifts lightness a little |
| Working space | Linear RGB, each channel normalised to the paper's measured black and white | sRGB values; palette scaled so the panel's white is near white |
| Matching | Nearest colour (CIEDE2000 used only to measure) | Nearest colour, plain RGB distance |

`epdoptimize` (their JavaScript library for the app) defaults to plain RGB matching, no serpentine scan, and palettes that predate the measurements in the docs. Our pipeline is closest to its "dynamic" preset (S-curve, saturation 1.3, Floyd–Steinberg) with serpentine on.

For the L, their docs go a step further with "raw16": all 16 four-bit codes, giving about 22% less grain and no gain in colour accuracy. It depends on experimental panel firmware, so we don't use it.

Worth trying, none of it urgent:

1. **Dither in linear light,** with the image normalised to the paper's measured black and white. This is the one structural difference, and it should give truer midtones.
2. **Their camera-measured 7.3" palette** instead of the Web UI one, for example green (71, 106, 86) against our (80, 97, 81). Which is closer on a given panel is an A/B test on the wall.
3. **Lab chroma boost** instead of RGB saturation, if skin tones look too orange.

## Tuning

| Symptom | Try |
|---|---|
| Colours too loud, skin looks orange | lower `image.saturation` (e.g. 1.3) |
| Flat or grey | raise `image.contrast` (e.g. 5–6) |
| Lost detail in shadows | lower `image.contrast` (e.g. 3) |
| Heads cut off | lower `crop.bias` (e.g. 0.2) |
| Faces too small, too much sky | raise `crop.bias` towards 0.5 |

Existing BMPs are kept until their photo leaves the favourites. To apply new settings to every photo, delete the BMP folders under `cache/` and run the indexer straight away (as in [reinstall.md](reinstall.md)). Until it finishes, the server cannot find the files the index lists.
