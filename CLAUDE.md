## Goal and scope

paperlesspaper frames show hearted family photos from the Synology DS118, a different photo on each frame, changing at 00:00 and 11:30, with nothing leaving the home network.

- **Frames:** today one 7.3" Spectra 6 frame (800 × 480 panel) hanging in portrait, so pictures are 480 × 800 turned clockwise (`480x800 cw`). The design takes more frames on the same LAN, of any size, portrait or landscape: one `frame.<name> = <ip> <w>x<h> [cw|ccw]` line each in `conf/frame.conf`, where `<w>x<h>` is the picture as it hangs.
- **Photos:** favourites (hearts) from Synology Photos only. Portrait photos go to portrait frames, landscape photos to landscape frames, and square photos are skipped.
- **Schedule:** 00:00 gives a fresh photo for the morning; 11:30 gives one for the afternoon and evening.
- **Local-only:** the frame runs the offline firmware (paperlesspaper-firmware-offline, v0.1.41 flashed in spike 3) and fetches from the NAS over the LAN. No vendor cloud.
- **Constraints:** DS118 has 1 GB RAM, so no JVM and no Docker. Two small Scala Native binaries.
- **Out of scope for now:** calendar or dashboard views, frames outside the home network, different schedules per frame.

## Technology

- Scala native to create a thin binary
- if you need a build tool choose lastest mill

## Key design points

- **Server:** no state, no image decode, never builds a path from the request. The asking frame is found by its peer IP (unknown IP → 403). The index for the frame's orientation is re-read on each request (tiny, and picks up the indexer's rename without a restart). `settings.json` is fixed (`timeout` fallback, `autoRotation:false`), with an ETag so the frame gets a 304 and does not rewrite its flash. `current.bmp` streams `cache/<frame's size dir>/<file>` from `Pick`, with `X-OpenPaper-Sleep-Seconds` from `Slots.plan` (the firmware applies it to this wake) the file name as ETag (304 on a repeat), and always a `Last-Modified` (firmware v0.1.41 skips a 200 without one when its stored validator is empty, e.g. after a URL change or a failed download). It logs the frame's `X-OpenPaper-*` status headers (battery, RSSI, wake reason). If the index is missing or empty, return 503 (the firmware retries after 5 min, 15 min, then hourly). `GET /admin` is a read-only HTML status page for any LAN IP: photos per pool, index write time, skipped counts, each frame's photo this slot.
- **Cache:** `cache/portrait.tsv` and `cache/landscape.tsv` (pools, one per orientation that has a frame), and `cache/<w>x<h>[-cw|-ccw]/<file>.bmp` (one render per configured size and rotation), and `cache/skipped.tsv` (`<file>\t<portrait|landscape|square>`: favourites no frame can show, so the daily run does not download them again; a new frame of that orientation brings them back).
- **Image format:** the firmware shows a 4-bit, top-down BMP of exactly the panel size as it is (each nibble a panel colour code: 0 black, 1 blue, 2 green, 3 red, 5 yellow, 6 white) and dithers anything else itself against ideal colours, which looks washed out. So the indexer boosts saturation/contrast and dithers against the panel's measured colours (from the firmware Web UI), then writes that BMP.
- **Config:** `conf/frame.conf` (frames, API base URL, port, crop bias, image saturation/contrast) and `conf/credentials` (`account<TAB>password[<TAB>deviceToken]` per line, chmod 600). Paths come from argv[1] = the `frame` folder root.
- **Glibc risk:** CI builds each binary twice, dynamically linked and fully static (`-static` linker option via a Mill flag). Spike 1 runs both on the DS118. Static avoids the glibc version question; we only use IP literals, so getaddrinfo/NSS issues don't apply. Keep whichever works.
- **Cross-build:** CI on `ubuntu-24.04-arm` (native aarch64, no qemu). The local macOS build is for tests and dev only.

## Layout

```
build.mill                 # Mill (latest 1.x; check the version via cs/GitHub first), Scala 3 LTS, Scala Native 0.5.x latest
core/src/                  # shared, no deps
  Slots.scala              # plan(nowSec) from the project plan, verbatim + tests
  LocalTime.scala          # @extern libc time()/localtime_r → (date "yyyy-mm-dd", secondsSinceMidnight)
  PhotoIndex.scala         # index format per orientation: one line per photo "<itemId>\t<file>.bmp"; read; writeAtomic (tmp + rename)
  Skipped.scala            # cache/skipped.tsv: "<file>\t<kind>" for favourites no frame can show; read; writeAtomic
  Pick.scala               # seeded shuffle (FNV-1a + splitmix) per cycle; frames of one orientation share the walk (slot*m + k)
  Frames.scala             # Orientation, Rotation, FrameSpec (name, ip, w, h, rotation), parse frame.* lines, lookup by IP, frame share (k of m)
  Config.scala             # tiny key=value config reader (conf/frame.conf), credentials file reader
server/src/
  FrameServer.scala        # ServerSocket on 0.0.0.0:8090, one request at a time, three fixed routes (two for frames, /admin), 404 otherwise
  Admin.scala              # /admin status page HTML (pure), data gathered in FrameServer
  Settings.scala           # what the firmware reads (spike 3): fixed settings JSON, sleep header, status headers to log
indexer/src/
  HttpClient.scala         # ~50 lines: java.net.Socket, HTTP/1.0, read to EOF, split status/headers/body, URL-encode query
  SynologyApi.scala        # login(format=sid, optional device token) / listFavourites (paged) / thumbnail(size=xl) / logout
                           #   API names and params follow SynologyPhotosAPI notes; marked "confirm in spike 2"
  Images.scala             # @extern bindings to C shim
  Crop.scala               # pure math: cover/contain crop rect for any panel size, configurable upward bias (risk 4)
  Indexer.scala            # main: per account → list → merge/dedupe by item id → fetch thumbnail → orientation pool
                           #   → render each missing frame size to cache/<w>x<h>[-cw|-ccw]/<file>.bmp → write indexes atomically
                           #   → prune unused images and size folders. Any failure = partial run, nothing deleted, exit 1
indexer/resources/scala-native/
  stb_image.h, stb_image_resize2.h, stb_image_write.h   # vendored from nothings/stb at a pinned commit
  frame_image.c            # shim: decode(buf) → crop → resize onto a w×h canvas → saturation/contrast → Floyd-Steinberg onto
                           #   the panel's measured Spectra 6 palette (7.3" or 13.3" L, from the panel size) → 4-bit top-down BMP, turned cw/ccw
spike/src/Hello.scala      # spike 1: prints uname-ish info + localtime, serves "ok <time>" on :8090
.github/workflows/build.yml
scripts/deploy.sh          # Mac → NAS: CI binaries for origin/main, verify, swap in (keep .prev), restart frame-server; --rollback
scripts/deploy-op.sh       # deploy.sh with the admin login from 1Password (op); item + host in gitignored .deploy.env
scripts/op-askpass.sh      # SSH_ASKPASS helper: password prompts from op, anything else on the terminal
scripts/spike-api.sh       # spike 2: curl login → list favourites (Foto + FotoTeam) → one thumbnail → logout, run on the NAS
README.md                  # build, deploy (DSM steps from the plan), conf file format, update flow
```

### Plugins you should use to work effectively

- use scalex for code intelligence in the repository
- use cellar to interrogate third party dependancies

