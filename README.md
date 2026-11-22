# paperless_synology

Shows a hearted family photo from Synology Photos on a 7" paperlesspaper e-ink frame, changing at 00:00 and 11:30. Everything stays on the home network. The design and its reasoning are in [eink-photo-frame-project-plan.md](eink-photo-frame-project-plan.md).

| Binary | Runs | Does |
| --- | --- | --- |
| `frame-indexer` | weekly (Task Scheduler) | Logs in as each family account, lists favourites, fetches XL thumbnails, keeps portrait ones, writes 480 × 800 JPEGs and `cache/index.tsv` |
| `frame-server` | always (boot-up task) | Serves `/frame/settings.json` (sleep until the next slot) and `/frame/current.jpg` on :8090 |
| `frame-spike` | once | Spike 1: proves a Scala Native binary runs on the DS118 |

## Build and test

Requires JDK 17+ and clang. Mill is bootstrapped by `./mill`.

```sh
./mill __.test                                   # all tests (Scala Native)
FRAME_RELEASE=1 ./mill '{server,indexer,spike}.nativeLink'
FRAME_RELEASE=1 FRAME_STATIC=1 ./mill ...        # fully static (Linux only)
```

The binaries land in `out/<module>/nativeLink.dest/out`. Binaries for the NAS come from CI ([.github/workflows/build.yml](.github/workflows/build.yml)). CI runs on `ubuntu-24.04-arm` and uploads two artifact sets, `frame-aarch64-dynamic` and `frame-aarch64-static`. Its log prints the newest glibc symbol each dynamic binary needs.

## Code map

- [core/src](core/src): `Slots` (slot plan), `Pick` (which photo a slot shows), `PhotoIndex` (index format, atomic write), `Config`, `LocalTime` (libc `localtime_r`).
- [server/src](server/src): `FrameServer` (two fixed routes) and `Settings` (the firmware's JSON).
- [indexer/src](indexer/src): `HttpClient` (HTTP/1.0 over a socket), `SynologyApi`, `Crop`, `Images` + [frame_image.c](indexer/resources/scala-native/frame_image.c) (vendored stb), `Indexer` (the weekly job).

**Photo choice.** Slots are numbered (two per day). Each run of *n* slots walks one seeded shuffle of the index, so no photo repeats until all have been shown, and a retried wake gets the same photo. There is still no stored state.

**Weekly run safety.** Image files and the index are written to a temp file and renamed into place. If one account or space fails (for example a changed password), the run is partial: last week's photos stay in the index, nothing is deleted, and the exit code is 1. A complete run that finds zero favourites while the old index has photos is treated as an API change, and the old cache is kept.

## Still to confirm on hardware

| What | Where to change it |
| --- | --- |
| Spike 1: the binary runs on the DS118 (dynamic or static) | Pick the CI artifact set that works |
| Spike 2: the exact favourites call, Personal vs Shared Space, IDs across accounts | `favourites.*` / `thumbnail.*` in `conf/frame.conf`; no rebuild needed. Run [scripts/spike-api.sh](scripts/spike-api.sh) on the NAS |
| Spike 2: whether port 5000 redirects to HTTPS | The indexer says so in its log; needs the sttp curl backend fallback |
| Spike 3: the offline firmware's settings format (`timeout` name and unit) | [server/src/Settings.scala](server/src/Settings.scala) |
| Risk 4: crops cutting people out | `crop.mode` (`cover`/`contain`) and `crop.bias` |

## Deploy on the DS118

Follow "DSM setup and security" in the plan. In short:

1. Create the `frame` shared folder with `bin/ cache/ conf/ logs/`, and a non-admin `frame` user with access to that folder only.
2. Upload `frame-server` and `frame-indexer` to `bin/`. Copy [conf/frame.conf.example](conf/frame.conf.example) to `conf/frame.conf` and [conf/credentials.example](conf/credentials.example) to `conf/credentials`.
3. Over SSH (temporarily enabled): `chmod +x bin/*`, `chmod 600 conf/credentials`, `chown frame conf/credentials`. For a 2FA account, run `bin/frame-indexer /volume1/frame --device-token <account> <otp>` and add the token as the third column. Then disable SSH again.
4. Set up Task Scheduler, with both tasks running as `frame`:
   - Boot-up: `/volume1/frame/bin/frame-server /volume1/frame >> /volume1/frame/logs/server.log 2>&1`
   - Weekly: `/volume1/frame/bin/frame-indexer /volume1/frame >> /volume1/frame/logs/indexer.log 2>&1`

   Run the weekly task once by hand before the first boot-up start.
5. Point the frame at `http://<nas-ip>:8090/frame/settings.json`. Add a DHCP reservation for the frame, and allow :8090 from its IP only.

**Updates:** CI builds the binaries. Upload them with File Station, then stop and start the boot-up task.

## Third-party code

`stb_image.h` and `stb_image_write.h` come from [nothings/stb](https://github.com/nothings/stb), and `stb_image_resize2.h` from [nothings/stb_image_resize](https://github.com/nothings/stb_image_resize). They are vendored at the commits noted in `frame_image.c`, under a public domain / MIT licence. The stb projects do not accept AI-generated or AI-assisted contributions, so don't file issues or PRs there from this work.
