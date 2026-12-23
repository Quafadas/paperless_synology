# Reinstall playbook

How to set up the photo frame from scratch: a new NAS, a factory-reset frame, or a rebuild after something broke. Follow it top to bottom. Each step ends with what you should see.

It takes about an hour. Most of that is DSM clicking. Why things are the way they are is in [the project plan](../eink-photo-frame-project-plan.md) and [TODO.md](../TODO.md). This page is only the how.

## Values for this home

The repository is public, so the addresses are placeholders: `<nas-ip>` and `<frame-ip>` are the fixed addresses the router gives the NAS and the frame (FRITZ!Box: Home Network → Network). Keep the real values in your own notes.

| What | Value |
| --- | --- |
| NAS | Synology DS118, `<nas-ip>` |
| Frame | paperlesspaper 7.3" (Spectra 6, 800 × 480 panel), hung in portrait, `<frame-ip>` |
| Frame line in `conf/frame.conf` | `frame.living = <frame-ip> 480x800 cw` |
| Port | `8090` |
| Frame folder on the NAS | `/volume1/frame` |
| Router | FRITZ!Box |

If an address changes, change it everywhere in this table. The frame line in `conf/frame.conf` and the frame's two URLs (step 7) both depend on it.

## What you need

- An **admin account** on the NAS (with 2FA), separate from the family accounts. Only administrators can log in over SSH.
- The **family accounts** whose hearts count, and their passwords. They must not be administrators. An account with 2FA needs its authenticator app at hand once.
- A Mac with **Chrome** (or Edge). Safari and Firefox can't talk to the frame.
- The frame and a USB-C **data** cable (needed for the certificate backup in step 7).
- The `gh` CLI logged in to GitHub, or the repo's Actions page in a browser.

## 1. Get the binaries

CI builds them on every push to `main`. Use the **dynamic** set (Spike 1 found that both sets work on the DS118; dynamic is the normal one, static is the fallback).

```sh
gh run list --limit 3                                     # pick the newest run with status "success"
gh run download <run-id> -n frame-aarch64-dynamic -D ~/Downloads/frame-bin
```

Or download `frame-aarch64-dynamic` from the run's page under Actions. You need `frame-server` and `frame-indexer`. `frame-spike` was only for Spike 1.

## 2. NAS: folder and user (DSM web UI, as the admin account)

1. **Shared folder:** Control Panel → Shared Folder → Create.
   - Name `frame` on `volume1`.
   - Tick **Hide this shared folder in "My Network Places"**.
   - Untick **Enable Recycle Bin**.
   - No encryption. Leave every user at **No access** for now.
2. **User:** Control Panel → User & Group → User → Create.
   - Name `frame`, with a long random password. Nobody ever logs in with it.
   - Groups: only `users`, **not** `administrators`.
   - Shared folders: `frame` **Read/Write**, everything else **No access**.
   - Applications: **every one Deny**.
3. **Subfolders:** in File Station, create `bin`, `cache`, `conf` and `logs` inside `frame`.
4. **Backups:** keep `frame` out of Cloud Sync, Hyper Backup and Snapshot Replication. It will hold passwords.
   - Cloud Sync: check each connection's task list. No task's local path may be `/frame`.

## 3. Upload the binaries

File Station: upload `frame-server` and `frame-indexer` to `frame/bin/`.

Don't upload anything to `conf/`. Both config files are written over SSH in step 4.

## 4. Over SSH: permissions, config, credentials

Turn SSH on: Control Panel → Terminal & SNMP → **Enable SSH service**. Then, from the Mac:

```sh
ssh <admin-account>@<nas-ip>
cd /volume1/frame
```

If `ls` says *Permission denied*, that's expected (the admin has no access to the share). Use `sudo` as below.

**4a. Owner and executables.**

```sh
sudo chmod +x bin/frame-server bin/frame-indexer
sudo chown -R frame:users /volume1/frame
```

**4b. `conf/frame.conf`.** Only the frame line differs from the defaults. Every other key and its default is in [conf/frame.conf.example](../conf/frame.conf.example).

```sh
sudo -u frame tee conf/frame.conf >/dev/null <<'EOF'
# frame/conf/frame.conf: see conf/frame.conf.example in the repo for every key and its default.
frame.living = <frame-ip> 480x800 cw
EOF
sudo grep -n '^frame\.' conf/frame.conf
```

You should see `frame.living = <frame-ip> 480x800 cw`.

**4c. `conf/credentials`.** One line per family account: `account<TAB>password[<TAB>deviceToken]`. Create the file locked down first. Then **type** the passwords at the prompts, or paste only the password field. A paste from a password manager can bring line breaks along, which breaks the file. The `case` line refuses to write if that happens. Copy the lines as they are: the prompts ask for each password, and nothing shows while you type.

```sh
sudo sh -c 'umask 077; touch conf/credentials'
sudo chown frame:users conf/credentials && sudo chmod 600 conf/credentials

read -s -p "First account's DSM password: " P1; echo
read -s -p "Second account's DSM password: " P2; echo
case "$P1$P2" in *[![:print:]]*) echo "control characters in a password, not written";; *)
  printf '<Account1>\t%s\n<Account2>\t%s\n' "$P1" "$P2" | sudo tee conf/credentials >/dev/null && echo written;; esac
unset P1 P2

sudo awk -F'\t' '{print NR ": [" $1 "] " NF " columns, password length " length($2)}' conf/credentials
sudo ls -l conf/credentials
```

Replace `<Account1>` and `<Account2>` with the exact DSM login names, capitals included. You should see `written`, each account with `2 columns` and the right password length, and `-rw------- … frame users`.

**4d. Device token, for each account with 2FA.** The daily run can't answer a 2FA prompt, so it uses a device token instead.

1. Open the authenticator app and run this straight away (the code is 6 digits and lasts about 30 s):
   ```sh
   sudo -u frame bin/frame-indexer /volume1/frame --device-token <Account1> 123456
   ```
   It prints the token on its own line. Keep it out of chats and screenshots: it skips 2FA for that account.
2. Add the token as the account's third column:
   ```sh
   read -s -p "Device token: " T; echo
   case "$T" in ""|*[![:print:]]*|*[[:space:]]*) echo "bad token, not written";; *)
     sudo awk -v a="<Account1>" -v t="$T" 'BEGIN{FS=OFS="\t"} $1==a{$0=$1 OFS $2 OFS t} {print}' conf/credentials | sudo tee conf/credentials.new >/dev/null &&
     sudo chown frame:users conf/credentials.new && sudo chmod 600 conf/credentials.new && sudo mv conf/credentials.new conf/credentials && echo written;; esac
   unset T
   sudo awk -F'\t' '{print NR ": [" $1 "] " NF " columns"}' conf/credentials
   ```
   That account now has `3 columns`.

When you're rebuilding, revoke the old token first. It's in the account's DSM security settings, or turn 2FA off and on for that account, which clears every token. Then get a new token.

## 5. First indexer run

```sh
sudo -u frame bin/frame-indexer /volume1/frame 2>&1 | sudo -u frame tee -a logs/indexer.log
```

You should see:

```
… frame-indexer starting: 2 accounts, spaces shared, http://127.0.0.1:5000
… frames: living 480x800-cw                     ← if it says "frame", conf/frame.conf wasn't found
… <Account1>: N favourites in shared space
… <Account2>: N favourites in shared space
… N portrait favourites (N new, N skipped: no frame for their orientation), 0 failures
… indexes replaced: N portrait photos, 0 old files removed
```

Landscape and square photos are skipped while there is no landscape frame. That's intended.

## 6. Task Scheduler (DSM web UI, as the admin account)

Control Panel → Task Scheduler. **Both tasks run as `frame`, not root.**

| Task | Type | Trigger | Run command |
| --- | --- | --- | --- |
| `frame-server` | Triggered Task → User-defined script | Boot-up | `/volume1/frame/bin/frame-server /volume1/frame >> /volume1/frame/logs/server.log 2>&1` |
| `frame-indexer` | Scheduled Task → User-defined script | Daily, 23:00 | `/volume1/frame/bin/frame-indexer /volume1/frame >> /volume1/frame/logs/indexer.log 2>&1` |

For `frame-indexer`, tick **Send run details only when the script terminates abnormally** if DSM email is set up. A partial run (for example after a password change) exits with 1.

Select `frame-server` → **Run** to start it now, then check:

```sh
sudo tail -3 /volume1/frame/logs/server.log        # "frame-server listening on :8090", "N portrait photos", "frame living: …"
ps aux | grep '[f]rame-server'                     # one process, user frame
```

From any computer on the LAN, `http://<nas-ip>:8090/admin` shows the photo counts and each frame's photo for this slot.

## 7. The frame

The frame runs the community **offline firmware**: [paperlesspaper-firmware-offline](https://github.com/paperlesspaper/paperlesspaper-firmware-offline). Its Web UI is in German: Bild = picture, Gerät = device, Prüfen = check, Verbinden = connect, Trennen = disconnect.

Buttons: press reset (the big button on the back) **once** for Bluetooth setup mode (30 s). Press it **twice, about a second apart**, to force a new download. **Five** presses is a factory reset, which wipes Wi-Fi and URLs.

**7a. Flash the firmware** (only if the frame still runs the cloud firmware, or after a factory reset)

1. Open the [Web UI](https://paperlesspaper.github.io/paperlesspaper-firmware-offline/) in Chrome.
2. **Back up the certificates first, if USB works:** connect the cable, then Firmware → USB-Kabel → Zertifikate sichern. Keep the `.bin` file, but not in this repo. Without it, only paperlesspaper support can restore the cloud firmware. On 2026-12-19, Web Serial wasn't available in Chrome and the frame was flashed over Bluetooth, so **no backup exists**.
3. Flash: Firmware → **Offline Firmware**, over USB or Bluetooth. Over Bluetooth, the cloud firmware only offers Bluetooth after a factory reset (5 presses).

**7b. Set it up** (press reset once, then click **Verbinden** and pick `epd7-…`)

1. **WLAN:** your 2.4 GHz network. The frame tests the password before saving it.
2. **Gerät:**
   - Download-URL: `http://<nas-ip>:8090/frame/current.bmp`
   - Settings-JSON-URL: `http://<nas-ip>:8090/frame/settings.json`
   - Auto rotation **off**. `settings.json` turns it off as well.
   - Click **Einstellungen speichern**.
   - Ignore the warning that the browser can't read the URL: a web page can't read a local `http://` address, but the frame can.
3. Click **Trennen**. The frame updates within about a minute.

Then add the frame's IP to `conf/frame.conf` if it changed (step 4b), and restart the `frame-server` task.

## 8. Network

- **FRITZ!Box**, Home Network → Network → device → edit → **Always assign this network device the same IPv4 address**: once for the NAS, once for the frame.
- **No port forwarding** to the NAS, and no UPnP rules (DSM: Control Panel → External Access → Router Configuration).
- **DSM firewall:** optional (the server only answers the frame's IP anyway). If you turn it on, allow your LAN for DSM's own services first, then TCP 8090 from the frame's IP, and only then set the default to deny.

## 9. Check and lock down

1. Press reset on the frame once. After about a minute, `sudo tail -4 /volume1/frame/logs/server.log` should show:
   ```
   … <frame-ip> (living) GET /frame/settings.json 200 mV=… rssi=… wake=button …
   … <frame-ip> (living) GET /frame/current.bmp 200 … (client hung up: …)    ← redirect check, harmless
   … <frame-ip> (living) GET /frame/current.bmp 200 sleep=…s …               ← or 304 if the photo is unchanged
   ```
2. **Reboot the NAS.** `server.log` gets a new `listening on :8090` block.
3. **Turn SSH off** (Control Panel → Terminal & SNMP).
4. Unplug the USB cable and hang the frame.

## Day to day

**What normal looks like** in `logs/server.log`: two `wake=timer` visits a day, near 00:00 and 11:30. Each has a `200` and a sleep of about 41,400 s (after midnight) or 45,000 s (after 11:30).
- `mV=` is the battery, in millivolts. Below 4000 mV, the frame stops updating to protect the batteries.
- `rssi=` is the Wi-Fi signal in dBm. −60 is good; below about −80, wakes start to fail.

**After the daily run** (23:00), `logs/indexer.log` should end with `0 failures` and `indexes replaced`. Photos hearted during the day join the pool before the 00:00 change. The `/admin` page shows the pool sizes and when the index was last written.

**Hearted a photo and want it now:** Task Scheduler → `frame-indexer` → **Run**. No server restart is needed: it re-reads the index on every request.

**New binaries:** push to `main`, turn SSH on (Control Panel → Terminal & SNMP), then from the Mac:

```sh
FRAME_NAS=<admin-account>@<nas-ip> scripts/deploy.sh
```

It waits for the CI run of `origin/main` if it is still going, downloads the dynamic binaries, and uploads them over SSH. On the NAS it checks their SHA-256 and runs each once to prove it loads, before anything in `bin/` changes. Then it keeps the old binaries as `bin/*.prev`, swaps the new ones in, owned by `frame`, and restarts `frame-server` through its Task Scheduler task. It ends with the last lines of `server.log` and `OK: /admin answers`. You type the SSH login once and the sudo password once. Turn SSH off again afterwards.

- With the admin login in 1Password: `scripts/deploy-op.sh` (same options). It reads the username and password with the `op` CLI, so nothing is typed, and the password is never on a command line or in a file. Put the item and address in `.deploy.env` in the repo root. It is gitignored:
  ```sh
  FRAME_OP_ITEM="op://<vault>/<item>"   # fields "username" and "password"
  FRAME_NAS_HOST="<nas-ip>"
  ```
- A particular CI run: `scripts/deploy.sh --run <run-id>`. The static set: `FRAME_LINK=static`.
- Something wrong after a deploy: `scripts/deploy.sh --rollback` puts `bin/*.prev` back and restarts the server.
- By hand, if the script can't be used: get the binaries (step 1), upload them to `frame/bin/` with File Station, then over SSH `sudo chmod +x bin/*` and `sudo chown frame:users bin/*`, and stop and start `frame-server` in Task Scheduler.

**A password changed:** the indexer logs `FAILED <account>: …` and keeps the last run's photos. Rewrite `conf/credentials` (step 4c, plus 4d for 2FA accounts).

**"device token was revoked" (DSM error 404):** run step 4d again for that account.

**Photos look wrong:**
- Too flat or too harsh: change `image.saturation` (default 1.6) and `image.contrast` (default 4) in `conf/frame.conf`.
- Heads cut off: change `crop.bias` (lower keeps more of the top) or set `crop.mode = contain`.

Already rendered photos keep their old look. Delete `cache/480x800-cw/` and run the indexer task by hand.

**Adding a frame:**
1. Add its line to `conf/frame.conf`. A 7.3" frame hung in landscape is `frame.<name> = <ip> 800x480`, with no rotation.
2. Give it a fixed IP in the FRITZ!Box, and set its URLs (step 7b).
3. Run the indexer task by hand, then restart `frame-server`.

## Troubleshooting

| Symptom | Cause | Fix |
| --- | --- | --- |
| Indexer: `credentials: expected account<TAB>password[<TAB>deviceToken]` | A line in `conf/credentials` is broken, usually line breaks from a paste | Check with `sudo awk -F'\t' '{p=$2; cr=gsub(/\r/,"",p); print $1 ": " cr " CR, " length(p) " chars"}' conf/credentials`, then redo step 4c |
| Indexer log says `frames: frame 480x800-cw` | `conf/frame.conf` is missing or has no `frame.` line | Step 4b |
| Server log: `GET … 403` | A device other than a configured frame asked. From your Mac's IP that's just the Web UI's check | Nothing. If it's the frame, its IP changed: update `conf/frame.conf` and restart the task |
| Server log: `GET /frame/current.bmp 503` | No photos indexed for that orientation, or a file is missing from the cache | Run the indexer task, then check `logs/indexer.log` |
| Nothing from the frame in the server log | The frame can't reach the NAS: wrong URL, `frame-server` not running, Wi-Fi | `ps aux \| grep '[f]rame-server'`; check the URLs in the Web UI; check `rssi=` in older lines |
| The frame shows "download failed" | It couldn't reach the server at its last wake | It retries after 5 min, 15 min, then hourly. Press reset twice to retry now |
| A `(client hung up: …)` line before every download | The firmware checks for a redirect with a GET and hangs up after the headers | Nothing, it's harmless |
| The frame keeps an old picture or error text although the server answered `200` | Firmware v0.1.41 bug: it skips a `200` without `Last-Modified` when its stored validator is empty. The server always sends `Last-Modified`, so this shouldn't happen any more | Press reset twice (forces a download). If it happens regularly, check the response still has `Last-Modified` |
| Web UI: `InvalidStateError: GATT Service no longer exists` | Chrome on the Mac kept a stale Bluetooth connection, e.g. from before a firmware change | Trennen, reload the page, press reset once, Verbinden. If that fails: remove the frame from Chrome's site settings and toggle the Mac's Bluetooth |
| Web UI: "Dieser Browser unterstützt keine serielle Verbindung" | Not desktop Chrome or Edge (e.g. VS Code's built-in browser, Brave), or a policy blocks it | Use desktop Chrome, or flash over Bluetooth (no certificate backup) |
| Two presses of reset only start setup mode | The presses were too quick and counted as one | Press about a second apart |

**The frame's own log** is the last resort. Connect the USB cable; the frame shows up as `/dev/cu.usbserial-*` (115200 baud). Read it with any serial terminal, e.g. `screen /dev/cu.usbserial-1130 115200`; Ctrl-A then K quits. Don't type in it: sending `B` restarts the frame into flashing mode. The `[DL]`, `[IMAGE]` and `[SLEEP]` lines say what it fetched and why.
