# TODO: left to verify

The code is written and the 76 tests pass on macOS. Everything below needs CI, the NAS or the frame. The order follows the plan: retire the risk that could change the design first.

## 0. CI

- [x] The first workflow run on `main` passes: tests on `ubuntu-24.04-arm`, and both the `dynamic` and `static` matrix jobs build.
- [x] The static link works. It has never been built, because macOS can't link `-static`. If it fails, read the linker error before dropping it.
- [x] Note the newest `GLIBC_x.y` printed for each dynamic binary in the "Report linking" step. All three need `GLIBC_2.34` (run 45050992214).
- [x] The smoke test (`frame-spike --once`) prints a sane local time on the runner. Both builds: `17:45 local, slot 1, next wake in 374 min` (runner is UTC).

## 1. Accounts (before any spike)

Decision: keep hearts, so each person's own DSM login is stored in `conf/credentials`. It is a full DSM login, not a Photos-only one, so these checks matter.

- [x] `<Account1>` is no longer in the administrators group. A separate admin account (with 2FA) does DSM administration.
- [x] `<Account2>` is not in the administrators group either.
- [x] The built-in `admin` account is disabled.
- [x] Each person agrees to their password being stored in `conf/credentials`.
- [x] Neither stored password is reused anywhere else.
- [x] Find out which accounts use 2FA. `<Account1>`: yes, needs a device token. `<Account2>`: no, password only.
- [ ] `conf/` (or the whole `frame` share) is excluded from Hyper Backup, Snapshot Replication and Cloud Sync, so the credentials never leave the NAS.

## 2. Spike 1: binary runs on the DS118 (risk 1)

- [x] On the NAS: `uname -m` prints `aarch64`. DSM has no `ldd`, but `/lib/libc.so.6` is a plain file (glibc 2.34+ naming), and the dynamic build runs, so `GLIBC_2.34` is there.
- [x] Download both CI artifact sets, then run `frame-spike --once` from each one. Both print `20:1x local, slot 1, next wake in 22x min`, matching `date` (CET).
- [x] Run `frame-spike` (no args) and `curl http://<nas-ip>:8090/` from a laptop. The curl from the Mac returned the `ok` line. Time zone checked: `TZ` unset, `/etc/localtime` → `Europe/Amsterdam`, which has the same DST rules as Zurich.
- [x] Decide on dynamic or static and note it in the README. Dynamic; static is the tested fallback.

## 3. Spike 2: Synology Photos API (risks 2 and 7)

Run `scripts/spike-api.sh <account>` on the NAS over SSH, once per account. Family accounts have no SSH, so log in as `<admin-account>` and pass the family account as the argument. The script logs in over the API, so that still tests the non-admin login.

- [x] Port 5000 doesn't redirect to HTTPS (`200`, no redirect URL). No sttp curl fallback needed.
- [x] Login with `SYNO.API.Auth` v6 and `format=sid` works for a non-admin account, but **only without a `session` parameter**. `session=SynologyPhotos` gave error 402 (permission denied). It's now removed from `SynologyApi` login, device-token login and logout, and the script sends no session by default (`SESSION=<name>` to try one).
  - [x] `<Account2>`: logs in. Its first 400s were an old password, now reset. Put the new one in `conf/credentials` at deploy.
  - [x] `<Account1>` (2FA): confirm the no-session run with `OTP=` logged in. The pasted output had no `device_id`, so it may have been `<Account2>` again.
- [x] Find the real favourites call. Captured in Chrome DevTools: favourites are a filter on the item list, `api=SYNO.FotoTeam.Browse.Item&method=list_with_filter&version=7&favorite=[true]`. Now the default in `Config`, `conf/frame.conf.example` and the script. The fake NAS in the tests answers only this call.
  - [x] The 2021 defaults are wrong on this DSM: `SYNO.Foto.Favorite` / `list` gives 103 (no such method), and `SYNO.FotoTeam.Favorite` gives 102 (no such API).
  - [x] **Shared Space only.** Personal Space is empty and not used, so `spaces = shared` is the default. The `personal` call is the same pattern on `SYNO.Foto.Browse.Item`, unconfirmed.
- [x] Run `sh spike-api.sh <Account2>` on the NAS with the new default. It lists 2 favourites (items 19661 landscape, 19725 portrait), and the XL thumbnail of 19725 comes back `200 image/jpeg`, 650 KB.
- [x] The response has `list[].id`, `type`, `additional.thumbnail.cache_key`, `xl: ready`, `resolution` and `orientation`, as `SynologyApi.parseItems` expects (seen in DevTools).
- [x] How big `xl` is: 1280 px on the **short** side (1280 × 1919 for a 5464 × 8192 photo), not the long side. That leaves plenty of room for 480 × 800 and any panel up to 1280 px wide. Other sizes seen in the response: `sm`, `m`, `preview` (broken here); not needed.
- [x] The thumbnail call (`type=unit`, `size=xl`) returns an upright `image/jpeg` with no EXIF orientation tag (`sips`: orientation nil), so stb decodes it the right way up. Only checked on one `orientation: 1` photo; a photo shot sideways (orientation 6/8) is still worth one look in week 1.
- [x] Risk 7: run the script for both accounts.
  - [x] **Hearts are per person.** The favourite filter returns each account's own hearts: `<Account2>` gets 19661 and 19725, `<Account1>` gets 19661, 19649, 19840, 19668, 19662 (first page of 5). So reading every account and merging is needed, as built.
  - [x] Both accounts list the same item ID for the same photo (19661, `<photo>.jpg`), so `Indexer.collect` dedupes it and the cache holds it once.
  - [x] Each account's session fetches thumbnails of Shared Space items (`<Account2>`: 19725, `<Account1>`: 19662, both `200 image/jpeg`).
- [ ] 2FA accounts: `frame-indexer /volume1/frame --device-token <account> <otp>` returns a token, and a later login with it needs no OTP.
- [ ] The token shows up in DSM (Personal → Security → trusted devices) as `frame-indexer`. Revoke it there, run the indexer, and check the log says "device token was revoked" (error 404). Then set it up again.
- [x] `<Account1>` has Secure SignIn approve-sign-in (`authenticator`) as well as OTP, and an OTP login through the API still works (no session parameter, `enable_device_token=yes`). DSM returned the token as `did`; there is no separate `device_id` field, which matches `SynologyApi.deviceToken`.
- [ ] The login response's `did` (the device token the indexer stores) appeared in chat output before the script hid it. After Spike 2, revoke any `frame-indexer` trusted device for `<Account1>` and create a new one at deploy.

## 4. Spike 3: the frame (risk 3)

The firmware is [paperlesspaper-firmware-offline](https://github.com/paperlesspaper/paperlesspaper-firmware-offline); its README and source answered most of the questions.

- [x] Flash the offline firmware with the Chrome Web-UI. v0.1.41, over Bluetooth on 2026-12-19: Web Serial wasn't available in that browser, so there is **no certificate backup**. Going back to the cloud firmware would need paperlesspaper support.
  - Saving settings over Bluetooth first failed with `InvalidStateError: GATT Service no longer exists`: Chrome on the Mac had cached the cloud firmware's Bluetooth layout. A fresh connection fixed it.
- [x] Settings format: `timeout` in seconds (60 to 30 days), `downloadUrl` (full URL, at most 128 characters), `autoRotation`, `motionWakeup`. Our `settings.json` is now fixed: `{"timeout":3600,"autoRotation":false,"motionWakeup":false}`. The download URL is set once over Bluetooth.
- [x] Which wake the sleep applies to: the image response's `X-OpenPaper-Sleep-Seconds` header (60–86400) sets the sleep after **this** wake, on 200 and 304. The server sends `Slots.plan`'s sleep there. `Slots.plan` needs no change.
- [x] Portrait orientation: the 7.3" panel is **800 × 480**, and the firmware never turns a picture by 90°. With the frame hung in portrait (autoRotation off), an 800 × 480 picture turned **clockwise** shows upright. Config: `frame.<name> = <ip> 480x800 cw`, which is also the default.
- [x] Size: a 4-bit, top-down BMP of exactly 800 × 480 is shown as it is. Anything else is fitted (scaled down, centred, white bars) and dithered by the frame.
- [x] Colours: the panel's inks are muted (its white is a light grey, its green nearly black), and the frame's own dithering of a JPEG looks washed out. A BMP dithered by us against the measured colours, after a saturation and contrast boost, looked best. The indexer now does this (`image.saturation`, `image.contrast`).
- [x] The frame's IP is `<frame-ip>` (needs its DHCP reservation in step 5).
- [x] With the real `frame-server` (test folder on the Mac, port 8091): the frame gets `settings.json` and `current.bmp`, the photo shows upright, and the log shows its IP plus `mV=… usb=… rssi=… wake=… fw=0.1.41 display=epd7`. The frame's own log (USB serial, `/dev/cu.usbserial-*`, 115200) confirmed: `4-bit BMP detected. Already dithered.`, `Loading Image H: 480 W: 800`, `Server-directed wake in … seconds`.
- [x] **Firmware bug (v0.1.41), worked around in the server:** a 200 without `Last-Modified` counts as "not modified" whenever the frame's stored validator is empty, which it is after a URL change or a failed download. The frame then skips the download and keeps the old picture or the error text. `current.bmp` now always sends `Last-Modified`. Worth reporting upstream (`(validator == settings.lastModified || lastMod == settings.lastModified)` in `downloadAndSaveFile`).
- [x] Every `http://` download starts with a GET that only checks for a redirect: the frame reads the headers and hangs up. The server logs it as `(client hung up: …)`, which is harmless.
- [x] A repeat wake in the same slot (one press of reset) gets a 304 for both `settings.json` and `current.bmp`: no flash write, no redraw, and the sleep header still applies.
- [x] Recovery: with the server down, the frame showed "download failed" once and retried after 5 minutes. After the `Last-Modified` fix, the next wake replaces the error with the photo.
- [ ] Reset presses: two quick presses were sometimes counted as one (setup mode, 30 s, then a normal update). Space them about a second apart. Five presses is a factory reset.
- [ ] Risk 5: Wi-Fi signal at the mounting spot. −58 to −62 dBm at the desk. Once it hangs, the server log shows `rssi=` on every wake.
- [ ] On battery (`usb=0`): a normal timed wake works. The earlier battery failures were the `Last-Modified` bug, but check the first nights in the server log.

## 5. Deploy and lock down

Deployed 2026-12-19 from CI run 50540365971 (`cb593df`, dynamic build). NAS `<nas-ip>`, frame `<frame-ip>`.

- [x] `frame` shared folder (`bin/ cache/ conf/ logs/`, hidden, no recycle bin) and a `frame` user (group `users` only, Read/Write on `frame` only, every application Deny).
- [x] `frame` is in no Cloud Sync task.
- [ ] `frame` is excluded from Hyper Backup and Snapshot Replication too, if either is used.
- [x] `chmod +x bin/*`; `chown -R frame:users`; `conf/credentials` is `-rw------- frame users`.
  - Pasting a password from the password manager into `read -s` brought along two CRs and extra text, and the indexer failed with `credentials: expected account<TAB>password[<TAB>deviceToken]`. Check for control characters before writing (README).
- [x] New device token for `<Account1>` (`--device-token`), stored as the third column. Login with it works.
- [ ] Revoke the Spike 2 token for `<Account1>`. DSM showed no trusted-device list under Personal → Security; if nothing else works, turning 2FA off and on clears every token (then run `--device-token` again).
- [x] `conf/frame.conf`: `frame.living = <frame-ip> 480x800 cw` (the first indexer run had no conf file and fell back to the default frame).
- [x] First indexer run as `frame`: <Account1> 7 + <Account2> 2 hearts, 6 portrait rendered, 2 landscape skipped, 0 failures.
- [x] Frame's URLs point at the NAS: `http://<nas-ip>:8090/frame/current.bmp` and `/frame/settings.json`. The frame shows a photo from the NAS.
- [x] Task Scheduler, both as `frame`: boot-up `frame-server` → `logs/server.log`; daily `frame-indexer` (23:00; was weekly Sunday 03:00) → `logs/indexer.log`.
- [ ] Reboot the NAS and confirm `frame-server` comes back (a new `listening on :8090` block in `logs/server.log`).
- [ ] FRITZ!Box: fixed IPv4 for the NAS (`<nas-ip>`) and the frame (`<frame-ip>`). No port forwarding or UPnP rules to the NAS.
- [ ] DSM firewall: off for now. If it is turned on later, allow the LAN for DSM services first, then TCP 8090 from `<frame-ip>`, then default deny.
- [ ] Disable SSH again.

## 6. Run for a week

- [ ] Wake times in `logs/server.log` fall near 00:00 and 11:30, early wakes within 20 minutes.
- [ ] Morning and afternoon photos differ, with no repeats until every photo has been shown.
- [ ] Risk 4: review about 20 real crops. If heads clip, lower `crop.bias` or set `crop.mode = contain`.
- [ ] The daily log reports `0 failures` and exit code 0.
- [ ] Check memory and CPU on the DS118 during the indexer run.
- [ ] Risk 6, after the next DSM or Photos update: the indexer still finds favourites. If not, the old cache stays, and the log says so.

## Housekeeping

- [x] The CLAUDE.md layout section matches the code again (no `Favourites.scala`; `Pick` is a shared seeded shuffle; multi-frame cache layout).
