# paperless_synology

Shows hearted family photos from Synology Photos on paperlesspaper e-ink frames, changing at 00:00 and 11:30. Each frame shows a different photo. Today that is one 7.3" frame (800 × 480 panel) hung in portrait; more frames, other sizes and landscape frames are a line each in `conf/frame.conf`. Everything stays on the home network. A short overview with diagrams is in [docs/overview.md](docs/overview.md); the design and its reasoning are in [eink-photo-frame-project-plan.md](eink-photo-frame-project-plan.md).

| Binary | Runs | Does |
| --- | --- | --- |
| `frame-indexer` | daily at 23:00 (Task Scheduler) | Logs in as each family account, lists favourites, fetches XL thumbnails, sorts them into portrait and landscape pools (only orientations some frame uses), renders one dithered 4-bit BMP per configured frame size into `cache/<w>x<h>[-cw\|-ccw]/`, and writes `cache/portrait.tsv` / `cache/landscape.tsv`. Favourites no frame can show (wrong orientation, square) go in `cache/skipped.tsv`, so they are not downloaded again |
| `frame-server` | always (boot-up task) | Serves `/frame/settings.json` (fixed settings) and `/frame/current.bmp` (with the sleep until the next slot) on :8090, recognising each frame by its IP, plus a read-only status page at `/admin` |
| `frame-spike` | once | Spike 1: proves a Scala Native binary runs on the DS118 |

## Build and test

Requires JDK 17+ and clang. Mill is bootstrapped by `./mill`.

```sh
./mill __.test                                   # all tests (Scala Native)
FRAME_RELEASE=1 ./mill '{server,indexer,spike}.nativeLink'
FRAME_RELEASE=1 FRAME_STATIC=1 ./mill ...        # fully static (Linux only)
```

The binaries land in `out/<module>/nativeLink.dest/out`. Binaries for the NAS come from CI ([.github/workflows/build.yml](.github/workflows/build.yml)). CI runs on `ubuntu-24.04-arm` and uploads two artifact sets, `frame-aarch64-dynamic` and `frame-aarch64-static`. Its log prints the newest glibc symbol each dynamic binary needs.

**Deploy the `frame-aarch64-dynamic` set.** Spike 1 (2026-11-22) ran both sets on the DS118 (aarch64, DSM glibc has `GLIBC_2.34`). Both work and read the local time correctly. Dynamic is the normal way to link glibc and needs no `dlopen` workaround, and DSM updates only raise glibc. If a DSM update ever breaks it, switch to the static set, which is also tested.

## Code map

- [core/src](core/src): `Slots` (slot plan), `Pick` (which photo a frame shows in a slot), `PhotoIndex` (index format, atomic write), `Frames` (frame list, orientation, lookup by IP), `Config`, `LocalTime` (libc `localtime_r`).
- [server/src](server/src): `FrameServer` (three fixed routes), `Admin` (the `/admin` status page) and `Settings` (what the firmware reads: settings JSON, sleep header, status headers).
- [indexer/src](indexer/src): `HttpClient` (HTTP/1.0 over a socket), `SynologyApi`, `Crop`, `Images` + [frame_image.c](indexer/resources/scala-native/frame_image.c) (vendored stb), `Indexer` (the daily job).

**Images (spike 3).** The 7.3" panel is a 6-colour Spectra 6 e-paper with muted inks: its white is a light grey and its green is nearly black. The offline firmware shows a 4-bit, top-down BMP of exactly the panel size without touching it, and dithers anything else itself against ideal colours, which looks washed out. So the indexer boosts saturation and contrast (`image.saturation`, `image.contrast`), dithers against the panel's measured colours (a palette each for the 7.3" and the 13.3" L, picked from the panel size), and writes that BMP (about 190 KB for 800 × 480, 960 KB for the L's 1200 × 1600). The firmware never turns a picture by 90°, so a portrait-hung 7.3" frame is configured `480x800 cw` and the indexer turns the picture for it.

**Frames.** Each frame is a `frame.<name> = <ip> <width>x<height> [cw|ccw]` line in `conf/frame.conf`. The size is the picture as it hangs: it sets the orientation (taller than wide = portrait) and, with the rotation, the cache folder it is served from. Add `cw` or `ccw` when the frame hangs the other way round from its panel (the 7.3" panel is 800 × 480, so hung in portrait it is `480x800 cw`; the 13.3" panel is 1200 × 1600 portrait). The server recognises a frame by its IP (give each frame a DHCP reservation) and answers unknown IPs with 403. With no `frame.*` lines there is one `480x800 cw` frame that answers any IP, which is the single-frame setup.

**Photo choice.** Slots are numbered (two per day). The frames of one orientation share one seeded shuffle of that orientation's pool: in each slot, frame *k* of *m* (by name) takes the next position after frame *k − 1*. So two frames never show the same photo in the same slot, nothing repeats until a cycle of the pool has been shown, and a retried wake gets the same photo. With *m* frames a cycle is the largest multiple of *m* that fits in the pool, so up to *m − 1* photos wait for the next cycle. Adding or removing a frame starts a new sequence. There is still no stored state.

**Indexer run safety.** Image files and the indexes are written to a temp file and renamed into place. If one account or space fails (for example a changed password), the run is partial: the last run's photos stay in the indexes, nothing is deleted, and the exit code is 1. A complete run that finds zero favourites while the old indexes have photos is treated as an API change, and the old cache is kept. A complete run deletes images that are no longer in an index, and the size folders of panels no longer configured.

**Status page.** `http://<nas-ip>:8090/admin` shows how many photos each pool has, when the indexer last wrote it, how many hearted photos are skipped (no frame of their orientation, or square), and the photo each frame gets this slot. Anyone on the LAN can open it. It only reads the cache.

**Adding a frame.** Add its line to `conf/frame.conf`, give it a DHCP reservation, allow its IP on :8090, run the indexer by hand (it renders only what is missing for a new size), and restart the server. The XL thumbnail is 1280 px on its short side (spike 2: 1280 × 1919 for a 2:3 photo), so a panel up to 1280 px wide in its orientation gets no upscaling.

## Still to confirm on hardware

| What | Where to change it |
| --- | --- |
| Risk 4: crops cutting people out | `crop.mode` (`cover`/`contain`) and `crop.bias` |
| How photos look on the panel (too flat, too harsh) | `image.saturation` and `image.contrast`; no rebuild needed, but delete the size folder so the indexer renders again |
| After a DSM update: the favourites call still works (spike 2's call is the default) | `favourites.*` / `thumbnail.*` in `conf/frame.conf`; no rebuild needed. Run [scripts/spike-api.sh](scripts/spike-api.sh) on the NAS |
| The peer IP the server sees for a frame | `logs/server.log` prints it; it must match the `frame.*` line |

## Deploy on the DS118

For a full step-by-step setup or reinstall (NAS, frame firmware, router, troubleshooting), follow [docs/reinstall.md](docs/reinstall.md). In short:

1. Create the `frame` shared folder with `bin/ cache/ conf/ logs/`, and a non-admin `frame` user with access to that folder only.
2. Upload `frame-server` and `frame-indexer` to `bin/`. Copy [conf/frame.conf.example](conf/frame.conf.example) to `conf/frame.conf` and [conf/credentials.example](conf/credentials.example) to `conf/credentials`.
3. Over SSH (temporarily enabled): `chmod +x bin/*`, `chmod 600 conf/credentials`, `chown frame conf/credentials`. For a 2FA account, run `bin/frame-indexer /volume1/frame --device-token <account> <otp>` and add the token as the third column. Run both as `frame` (`sudo -u frame …`). Then disable SSH again.

   Write `conf/credentials` over SSH, not in File Station, and check it before the first run. A password pasted from a password manager can bring line breaks along, and then the indexer stops with `credentials: expected account<TAB>password[<TAB>deviceToken]`:

   ```sh
   sudo sh -c 'umask 077; touch conf/credentials' && sudo chown frame:users conf/credentials
   read -s -p "<Account1>'s DSM password: " P1; echo
   read -s -p "<Account2>'s DSM password: " P2; echo
   case "$P1$P2" in *[![:print:]]*) echo "control characters in a password, not written";; *)
     printf '<Account1>\t%s\n<Account2>\t%s\n' "$P1" "$P2" | sudo tee conf/credentials >/dev/null && echo written;; esac
   unset P1 P2
   sudo awk -F'\t' '{print NR ": [" $1 "] " NF " columns, password length " length($2)}' conf/credentials
   ```

   `conf/credentials` holds full DSM logins (password plus a device token that skips 2FA), not Photos-only ones. Only non-admin accounts go in it, and `conf/` stays out of Hyper Backup, Snapshot Replication and Cloud Sync. If the indexer log says the device token was revoked or expired (DSM error 404), run `--device-token` again and replace the third column. Until then the frame keeps showing the existing cache.
4. Set up Task Scheduler, with both tasks running as `frame`:
   - Boot-up: `/volume1/frame/bin/frame-server /volume1/frame >> /volume1/frame/logs/server.log 2>&1`
   - Daily at 23:00: `/volume1/frame/bin/frame-indexer /volume1/frame >> /volume1/frame/logs/indexer.log 2>&1`

   Run the indexer task once by hand before the first boot-up start.
5. Set up each frame in the firmware's Web UI ([paperlesspaper.github.io/paperlesspaper-firmware-offline](https://paperlesspaper.github.io/paperlesspaper-firmware-offline/), Chrome, Bluetooth; press reset once to connect): Wi-Fi, **Download-URL** `http://<nas-ip>:8090/frame/current.bmp`, **Settings-JSON-URL** `http://<nas-ip>:8090/frame/settings.json`, auto rotation off. The Web UI's **Prüfen** cannot read a local `http://` address, so ignore its warning. Add a DHCP reservation for each frame, put its IP, size and rotation in a `frame.<name>` line in `conf/frame.conf`, and allow :8090 from the frames' IPs only.

**Updates:** after CI has built the push, turn SSH on in DSM and run `FRAME_NAS=<admin-account>@<nas-ip> scripts/deploy.sh` on the Mac. It downloads the CI binaries for `origin/main`, checks they run on the NAS, swaps them in (keeping the old ones as `bin/*.prev`) and restarts `frame-server`. `scripts/deploy.sh --rollback` puts the previous ones back. `scripts/deploy-op.sh` does the same with the admin login from 1Password. Details in [docs/reinstall.md](docs/reinstall.md#day-to-day).

## Third-party code

`stb_image.h` and `stb_image_write.h` come from [nothings/stb](https://github.com/nothings/stb), and `stb_image_resize2.h` from [nothings/stb_image_resize](https://github.com/nothings/stb_image_resize). They are vendored at the commits noted in `frame_image.c`, under a public domain / MIT licence. The stb projects do not accept AI-generated or AI-assisted contributions, so don't file issues or PRs there from this work.
