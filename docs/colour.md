# Colour and dithering

The panel is a 7.3" Spectra 6 e-ink panel (800 × 480). It can show only six inks, and they are duller than screen colours. This page explains how `frame-indexer` turns a photo into our best attempt to look good on it. The code is in [frame_image.c](../indexer/resources/scala-native/frame_image.c) and [Crop.scala](../indexer/src/Crop.scala).

## Why we dither ourselves

The offline firmware (v0.1.41) accepts two kinds of picture:

| Input | What the firmware does | Result on this panel |
|---|---|---|
| JPEG, PNG, or a BMP of another size or depth | Dithers it on the frame against *ideal* colours (pure `#00FF00` green, `#FFFFFF` white, …) | Washed out. The real inks are much darker and less saturated than the ideal colours, so it picks the wrong ink too often. |
| 4-bit, top-down BMP of exactly 800 × 480 | Shows it as is (serial log: `4-bit BMP detected. Already dithered.`) | Exactly what we drew. |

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

`stbir_resize_uint8_srgb` scales in linear light, which avoids the darkened edges and muddy downscaling of naive sRGB averaging. The thumbnail is the Synology `xl` size, larger than the panel, so this is always a downscale.

## 3. Tone: saturation, then contrast

The inks are dull, so the photo is pushed before dithering:

- **Saturation** (`image.saturation`, default 1.6): each channel is moved away from the pixel's Rec. 601 luma (`0.299 R + 0.587 G + 0.114 B`) by this factor. 1 leaves the photo unchanged.
- **Contrast** (`image.contrast`, default 4): a sigmoidal S-curve centred on mid-grey, the same curve as ImageMagick's `-sigmoidal-contrast`, normalised so that 0 stays 0 and 255 stays 255. 0 leaves the photo unchanged. At 4 the curve maps:

  | in | 32 | 64 | 128 | 192 | 224 |
  |---|---|---|---|---|---|
  | out | 21 | 50 | 128 | 206 | 235 |

  Shadows get darker and highlights brighter, but nothing clips, so detail survives at both ends.

Both are a 256-entry lookup table and one pass over the pixels. Existing renders are not redone when they change: see [Tuning](#tuning).

## 4. Palette: what the panel really shows

The dither targets the colours the panel actually produces, not the ideal ones. The values are the measured colours from the firmware's Web UI profile (`web/src/profiles/new.json`), multiplied by its per-channel matrix (1.576, 1.462, 1.380), which scales the panel's greyish white up to near white:

| Ink | Panel code (nibble) | RGB used for dithering |
|---|---|---|
| black | 0 | (33, 28, 44) |
| white | 6 | (220, 219, 210) |
| blue | 1 | (61, 105, 172) |
| green | 2 | (80, 97, 81) |
| red | 3 | (137, 35, 23) |
| yellow | 5 | (232, 193, 68) |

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

- 4 bits per pixel, top-down (negative height), pixel data at offset 118 (14 + 40 + 16 × 4). Two pixels per byte, the left pixel in the high nibble.
- Each nibble is a **panel colour code**, not a palette index. The colour table in the file holds the ideal colours, but only so that image viewers show something sensible; the firmware ignores it.
- **Rotation:** the frame never turns pictures itself. For a frame hung in portrait, `cw` (or `ccw`) in its `frame.conf` line writes the 480 × 800 canvas as an 800 × 480 BMP turned so that it is upright on the wall.

## Tuning

| Symptom | Try |
|---|---|
| Colours too loud, skin looks orange | lower `image.saturation` (e.g. 1.3) |
| Flat or grey | raise `image.contrast` (e.g. 5–6) |
| Lost detail in shadows | lower `image.contrast` (e.g. 3) |
| Heads cut off | lower `crop.bias` (e.g. 0.2) |
| Faces too small, too much sky | raise `crop.bias` towards 0.5 |

Existing BMPs are kept until their photo leaves the favourites. To apply new settings to every photo, delete the BMP folders under `cache/` and run the indexer straight away (as in [reinstall.md](reinstall.md)). Until it finishes, the server cannot find the files the index lists.
