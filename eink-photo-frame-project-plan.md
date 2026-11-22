# E-ink photo frame — project plan

Nov 22, 2026

## Goal and scope

The 7" paperlesspaper frame shows a hearted family photo from the Synology DS118, changing at 00:00 and 11:30, with nothing leaving the home network.

- **Photos:** portrait favourites (hearts) from Synology Photos only. The frame hangs in portrait at 480 × 800.
- **Schedule:** 00:00 gives a fresh photo for the morning; 11:30 gives one for the afternoon and evening.
- **Local-only:** the frame runs the offline firmware and fetches from the NAS over the LAN. No vendor cloud.
- **Constraints:** DS118 has 1 GB RAM, so no JVM and no Docker. Two small Scala Native binaries.
- **Out of scope for now:** calendar or dashboard views, landscape photos.

## Architecture

Two programs share one folder on the NAS: a weekly indexer builds a cache of ready-made images, and an always-on server hands one to the frame at each slot.

```
+---------------------- Synology DS118 (1 GB RAM) ----------------------+
|                                                                       |
|  frame-indexer · weekly       --HTTP-->  Synology Photos API          |
|  Fetches portrait favourites             127.0.0.1:5000 (loopback)    |
|  Crops to 480 × 800 JPEG                 Favourites, XL thumbnails    |
|          |                                                            |
|          | writes weekly                                              |
|          v                                                            |
|  frame/cache folder           --reads-->  frame-server · always on    |      E-ink frame
|  One JPEG per photo + index               Picks photo by date + slot  | <--  Offline firmware
|  Index swapped by rename                  Sends sleep time to next    | LAN  Wakes 00:00, 11:30
|                                           slot                        | :8090
+-----------------------------------------------------------------------+
```

The frame asks the server for `/frame/settings.json` (sleep time to the next slot) and `/frame/current.jpg`; the server never calls the API or decodes an image.

- **Image work happens only in the weekly job.** The server picks a file and streams it, so it has almost no code that can fail.
- **The index is replaced in one step.** The indexer writes a temp file and renames it over the old one; the server never reads a half-written index.
- **A failed weekly run is harmless.** The old cache stays in place and the frame keeps working.

## Tech stack

One Scala 3 + Scala Native 0.5.x build produces two aarch64 binaries; only the weekly indexer does any image or HTTP work.

| Component | Role | Dependencies |
| --- | --- | --- |
| `frame-server` | Always running; serves two routes to the frame | Standard library only: `ServerSocket`, libc `localtime_r` |
| `frame-indexer` | Weekly; builds the photo cache | ujson, stb C headers, a small HTTP client |
| Offline firmware | Runs on the frame; wakes, fetches settings and image, sleeps | Beta; flashed via Chrome Web-UI |

**HTTP client.** requests-scala is not published for Scala Native ([lihaoyi announcement](https://github.com/orgs/com-lihaoyi/discussions/1); tracking issue [requests-scala#156](https://github.com/com-lihaoyi/requests-scala/issues/156)). The API is on `127.0.0.1:5000`, plain HTTP, so a ~50-line client over `java.net.Socket` is enough. Send `HTTP/1.0` so responses are not chunked; read until the connection closes. Fallback: sttp's curl backend, if DSM forces HTTPS (see API section).

**Images.** `stb_image`, `stb_image_resize2` and `stb_image_write`, placed in `src/main/resources/scala-native/` with a small C shim and three `@extern` bindings. Input is the 1280 px XL thumbnail; output is a 480 × 800 JPEG at about quality 90 (~150 KB, short Wi-Fi time).

**Time.** `java.time` is not in Scala Native's standard library. Use libc `localtime_r`; the NAS timezone handles Zurich daylight saving.

**Slot logic.** The server works everything out from the request time, so early or late wakes self-correct:

```scala
val slots = Vector(0, 11 * 3600 + 30 * 60) // seconds since local midnight
val tol   = 20 * 60                        // wakes up to 20 min early count as on time
val day   = 86400

/** Index of the slot this wake belongs to, and seconds to sleep until the next one. */
def plan(nowSec: Int): (Int, Int) =
  val shifted = (nowSec + tol) % day
  val current = slots.lastIndexWhere(_ <= shifted) match
    case -1 => slots.length - 1
    case i  => i
  val next  = slots.find(_ > shifted).getOrElse(slots.head + day)
  val sleep = ((next - nowSec) % day + day) % day
  (current, sleep)
```

The photo for a slot is the index line chosen by `hash(date, slotIndex)`: no stored state, and retries show the same photo.

**Build.** GitHub Actions `ubuntu-24.04-arm` runner, or cross-compile with `withTargetTriple("aarch64-linux-gnu")` and a sysroot. Build against a glibc no newer than DSM's (`ldd --version` on the NAS). Avoid qemu builds in WSL2: LLVM under emulation is very slow.

## Early risks and spikes

Retire the toolchain risk first: if a Scala Native binary will not run on the DS118, the rest of the plan changes.

| # | Risk | Why it matters | Spike to retire it |
| --- | --- | --- | --- |
| 1 | Binary won't run on the DS118 | glibc version, CPU architecture, linking | Hello-world with `ServerSocket` and `localtime_r`, built in CI, run on the NAS. Check `uname -m` and `ldd --version` first. |
| 2 | Favourites API behaves unexpectedly | Undocumented API; Personal vs Shared Space; 2FA; whether width/height account for rotation | Capture the call in Chrome DevTools, replay it with `curl` on the NAS |
| 3 | Firmware behaviour | Beta; whether `timeout` applies in the same wake; portrait orientation; crop vs letterbox | Flash the frame, point it at a static test image from the spike server |
| 4 | 3:5 crop cuts people out | Phone portraits are 3:4; cropping to 3:5 removes 20% of the width | Review ~20 real favourites after cropping; bias the crop upward if heads clip |
| 5 | Wi-Fi at the frame's spot | A failed wake means a stale photo for 12 hours | Check signal strength in the Web-UI before mounting |
| 6 | DSM update changes the API | Indexer stops finding favourites | Indexer failure keeps the old cache; check the weekly log |
| 7 | Hearts on shared-album photos | The second account sees photos through a shared album; its hearts may list different item IDs, or its session may not fetch those thumbnails | In spike 2, heart one photo from each account, list both, compare IDs, fetch the thumbnail with each session |

## DSM setup and security

The service never touches the photo folders: thumbnails come through the API, so its account needs access to one folder of its own and nothing else.

1. **Create a `frame` shared folder** (Control Panel → Shared Folder) with `bin/`, `cache/`, `conf/` and `logs/`.
2. **Create a `frame` user** (Control Panel → User & Group).
   - Not in the administrators group.
   - Read/write on the `frame` folder only; no access to any other folder.
   - Every application permission set to Deny (File Station, SMB, Photos and so on).
3. **Copy the binaries** with File Station. Uploaded files are not executable, so one `chmod +x` over SSH is needed.
4. **Use SSH only for setup.** Enable it (Control Panel → Terminal & SNMP), run `chmod`, lock the credentials file (`chmod 600`, owner `frame`), then disable SSH. DSM only allows administrator-group accounts to log in over SSH.
5. **Task Scheduler, both running as `frame`, not root.**
   - Triggered task at boot-up: start `frame-server`.
   - Scheduled weekly task: run `frame-indexer`, writing a log to `logs/`.
6. **Network.**
   - DHCP reservation on the router for the frame.
   - If DSM's firewall is on, allow port 8090 from the frame's IP only.
   - No router port forwarding for 8090; check DSM's automatic router configuration (UPnP) forwards nothing.
   - Port 5000 needs no change: the indexer reaches it via loopback only.
7. **Keep the server minimal.** Two fixed routes, no file paths taken from the request, reads only from `cache/`. Worst case, someone on the LAN sees one favourite photo.

**Decision: credentials.** Hearts belong to a user, so the indexer logs in as the person who hearts, and that password sits in a file on the NAS.

- **Decided:** one credentials entry per family account, all non-admin, in one `chmod 600` file owned by `frame`.
- Each person whose password is stored should agree to it; a changed password breaks only their part of the weekly run.
- With 2FA on an account, store its device token after the first login so the weekly run needs no OTP.
- Admin rights are not needed: the indexer only needs the Synology Photos permission that daily accounts already have.

## Calling the Synology Photos API

The API is local: DSM serves it on the DS118 itself at `http://127.0.0.1:5000/webapi/entry.cgi`, so nothing leaves the box. It is undocumented; the community notes in [SynologyPhotosAPI](https://github.com/zeichensatz/SynologyPhotosAPI) list the relevant APIs.

1. **Log in** with `SYNO.API.Auth`, method `login`, account, password and `format=sid`. Pass the returned session ID as `_sid` on later calls.
   - With 2FA on, the first login needs an OTP and the device-token option. Store the token; later logins skip the OTP.
2. **List favourites** with the exact call captured in Chrome DevTools (open Synology Photos, Network tab, click Favourites). `SYNO.Foto.*` covers Personal Space; `SYNO.FotoTeam.*` covers Shared Space. Keep portrait items only, once rotation handling is confirmed.
3. **Fetch thumbnails** with `SYNO.Foto.Thumbnail`, `size=xl`, plus the item's ID and cache key.
4. **Log out.**

**Several accounts.** Run steps 1–4 once per account, then merge the favourite lists and drop duplicates by item ID before fetching thumbnails. A photo hearted by both people appears once. Whether an item has the same ID for both users when one sees it through a shared album is part of spike 2.

Test the whole flow with `curl` over SSH before writing Scala. If DSM redirects HTTP to HTTPS, port 5000 may redirect even on localhost; then use `https://127.0.0.1:5001`, accept the self-signed certificate, and switch to the sttp curl backend.

## Process

Three one-evening spikes come before any real code; each retires a risk that could change the design.

**Decisions (22 Nov 2026)**

- **Whose hearts:** several family accounts, combined. Hearts from both family accounts count.
- **Hearts, not an album.** The photos sit in one shared album today; hearts are made on top of that.
- **Accounts are not administrators** (to confirm in Control Panel → User & Group). Admin rights are not needed and not wanted.

**Order of work**

1. **Confirm accounts:** neither family account is in the administrators group, and each person agrees to their password being stored.
2. **Spikes**, about one evening each: toolchain binary running on the NAS (risk 1), API flow with `curl` (risk 2), frame flashed and showing a static test image (risk 3).
3. **Build the indexer:** HTTP client, favourites list, thumbnails, crop, temp-then-rename index.
4. **Build the server:** slot logic and the two routes.
5. **Deploy and lock down:** user, folder, Task Scheduler, firewall, SSH off again.
6. **Run for a week:** check logs, wake times, and whether crops clip people.
7. **Updates:** CI builds the binary, upload with File Station, stop and start the boot-up task.
