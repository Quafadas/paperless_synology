## Goal and scope

The 7" paperlesspaper frame shows a hearted family photo from the Synology DS118, changing at 00:00 and 11:30, with nothing leaving the home network.

- **Photos:** portrait favourites (hearts) from Synology Photos only. The frame hangs in portrait at 480 × 800.
- **Schedule:** 00:00 gives a fresh photo for the morning; 11:30 gives one for the afternoon and evening.
- **Local-only:** the frame runs the offline firmware and fetches from the NAS over the LAN. No vendor cloud.
- **Constraints:** DS118 has 1 GB RAM, so no JVM and no Docker. Two small Scala Native binaries.
- **Out of scope for now:** calendar or dashboard views, landscape photos.

## Technology

- Scala native to create a thin binary
- if you need a build tool choose lastest mill

## Key design points

- **Server:** no state, no image decode, never builds a path from the request. Index is re-read on each request (tiny, and picks up the weekly rename without a restart). `settings.json` carries the sleep seconds from `Slots.plan`. `current.jpg` streams `cache/<file>` from `Pick`. If the index is missing or empty, return 503 and settings that retry in 1 h.
- **Config:** `conf/frame.conf` (cache dir, API base URL, port, crop bias) and `conf/credentials` (`account<TAB>password[<TAB>deviceToken]` per line, chmod 600). Paths come from argv[1] = the `frame` folder root.
- **Glibc risk:** CI builds each binary twice, dynamically linked and fully static (`-static` linker option via a Mill flag). Spike 1 runs both on the DS118. Static avoids the glibc version question; we only use IP literals, so getaddrinfo/NSS issues don't apply. Keep whichever works.
- **Cross-build:** CI on `ubuntu-24.04-arm` (native aarch64, no qemu). The local macOS build is for tests and dev only.

## Layout

```
build.mill                 # Mill (latest 1.x; check the version via cs/GitHub first), Scala 3 LTS, Scala Native 0.5.x latest
core/src/                  # shared, no deps
  Slots.scala              # plan(nowSec) from the project plan, verbatim + tests
  LocalTime.scala          # @extern libc time()/localtime_r → (date "yyyy-mm-dd", secondsSinceMidnight)
  PhotoIndex.scala         # index format: one line per photo "<itemId>\t<file>.jpg"; read; writeAtomic (tmp + rename)
  Pick.scala               # stable hash(date, slotIndex) (FNV-1a, not String.hashCode) → index line
  Config.scala             # tiny key=value config reader (conf/frame.conf), credentials file reader
server/src/
  FrameServer.scala        # ServerSocket on 0.0.0.0:8090, one request at a time, exactly two fixed routes, 404 otherwise
  Settings.scala           # settings JSON for the firmware: the ONE place to edit once spike 3 shows the format
indexer/src/
  HttpClient.scala         # ~50 lines: java.net.Socket, HTTP/1.0, read to EOF, split status/headers/body, URL-encode query
  SynologyApi.scala        # login(format=sid, optional device token) / listFavourites (paged) / thumbnail(size=xl) / logout
                           #   API names and params follow SynologyPhotosAPI notes; marked "confirm in spike 2"
  Favourites.scala         # merge across accounts, dedupe by item id, keep portrait (height > width, honour orientation field if present)
  Images.scala             # @extern bindings to C shim
  Crop.scala               # pure math: 3:5 cover crop rect with configurable upward bias (risk 4)
  Indexer.scala            # main: per account → list → merge → fetch/crop/write cache/<id>.jpg (skip if exists)
                           #   → write index atomically → delete JPEGs not in the new index. Any failure before rename = old cache untouched, exit 1
indexer/resources/scala-native/
  stb_image.h, stb_image_resize2.h, stb_image_write.h   # vendored from nothings/stb at a pinned commit
  frame_image.c            # shim: decode(buf) → crop → resize to 480×800 → JPEG q90 into a malloc'd buffer
spike/src/Hello.scala      # spike 1: prints uname-ish info + localtime, serves "ok <time>" on :8090
.github/workflows/build.yml
scripts/spike-api.sh       # spike 2: curl login → list favourites (Foto + FotoTeam) → one thumbnail → logout, run on the NAS
README.md                  # build, deploy (DSM steps from the plan), conf file format, update flow
```

### Plugins you should use to work effectively

- use scalex for code intelligence in the repository
- use cellar to interrogate third party dependancies

