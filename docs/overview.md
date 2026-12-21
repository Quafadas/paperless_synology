# Overview

The project shows hearted Synology Photos favourites on paperlesspaper e-ink frames. Each frame gets its own photo, and the photos change at 00:00 and 11:30. Nothing leaves the home network.

Two small Scala Native binaries run on the NAS (a DS118: 1 GB RAM, so no JVM and no Docker). They share only the `cache/` folder:

| Process | Runs | Job |
|---|---|---|
| `frame-indexer` | daily (Task Scheduler, 23:00) | Fetches the favourites and renders a panel-ready BMP of each one, for every frame size. |
| `frame-server` | always (started at boot) | Answers the frames' wake-ups with settings and today's picture. |

The frames run the offline firmware (paperlesspaper-firmware-offline v0.1.41). Each frame wakes up, asks the server for its picture over HTTP, shows it, and sleeps until the next change.

## Architecture

```mermaid
flowchart LR
    subgraph LAN["Home network (no vendor cloud)"]
        subgraph NAS["Synology DS118"]
            photos[("Synology Photos<br/>favourites (hearts)")]
            subgraph frame["/volume1/frame (user: frame)"]
                conf[/"conf/frame.conf<br/>conf/credentials"/]
                indexer["frame-indexer<br/>daily, 23:00"]
                cache[("cache/<br/>portrait.tsv, landscape.tsv<br/>WxH-cw or WxH-ccw folders of BMPs")]
                server["frame-server<br/>:8090, started at boot"]
            end
        end
        f1["Frame 'living'<br/>7.3-inch Spectra 6, portrait<br/>480x800 cw"]
        f2["Future frame<br/>e.g. landscape"]
    end

    conf --> indexer
    conf --> server
    indexer -- "HTTP API: login, list favourites,<br/>xl thumbnails, logout" --> photos
    indexer -- "render BMPs, write indexes atomically" --> cache
    server -- "read index + stream BMP" --> cache
    f1 -- "GET settings.json, current.bmp<br/>(identified by IP)" --> server
    f2 -. "same two routes" .-> server
```

Each frame is a `frame.<name> = <ip> <w>x<h> [cw|ccw]` line in `conf/frame.conf`, so give each frame a fixed IP in the router. The only links are LAN HTTP: indexer → Photos API, and frame → server.

```
/volume1/frame/
  bin/frame-indexer, bin/frame-server
  conf/frame.conf           frames, API URL, port, crop bias, saturation/contrast
  conf/credentials          account<TAB>password[<TAB>deviceToken], chmod 600
  cache/portrait.tsv        pool per orientation: <itemId>\t<file>.bmp
  cache/landscape.tsv
  cache/480x800-cw/*.bmp    one render per frame size and rotation
  logs/
```

## Indexer

The indexer is a batch job. It never runs at the same time as the frames' fetches, and it swaps in the new indexes atomically.

```mermaid
flowchart TD
    start([daily run]) --> conf["read frame.conf + credentials"]
    conf --> acct{for each account}
    acct --> login[login, with device token if 2FA]
    login --> list[list favourites, paged, per space]
    list --> logout[logout]
    logout --> acct
    acct -- done --> merge[merge and dedupe by item id]
    merge --> orient{orientation?}
    orient -- square --> skip[skip]
    orient -- "portrait / landscape, no frame for it" --> skip
    orient -- "frame exists" --> cached{BMP already in cache?}
    cached -- yes --> pool[add to orientation pool]
    cached -- no --> thumb[fetch xl thumbnail]
    thumb --> render["render per frame size:<br/>crop (upward bias) → resize →<br/>saturation + contrast →<br/>Floyd–Steinberg onto measured Spectra 6 palette →<br/>4-bit BMP, turned cw/ccw"]
    render --> pool
    pool --> ok{any failures?}
    ok -- no --> write[write portrait.tsv / landscape.tsv atomically]
    write --> prune[delete unused BMPs and size folders]
    prune --> exit0([exit 0])
    ok -- yes --> partial["write merged index, keep the last run's entries,<br/>delete nothing"]
    partial --> exit1([exit 1])
```

If no favourites come back but the old indexes have photos, the indexer keeps the old cache and exits with 1, in case the API changed.

## Server

The server keeps no state and decodes no images. It handles one request at a time, on three fixed routes: the two the frames use, and a read-only `/admin` status page for anyone on the LAN. It never builds a file path from the request.

```mermaid
sequenceDiagram
    participant F as Frame (ESP32, offline firmware)
    participant S as frame-server :8090
    participant C as cache/

    Note over F: wakes (timer, button or reset)
    F->>S: GET /frame/settings.json<br/>If-None-Match
    S->>S: look up frame by peer IP (unknown → 403)
    S-->>F: 304, or 200 fixed JSON {timeout, autoRotation:false, …} + ETag
    F->>S: GET /frame/current.bmp<br/>If-None-Match + X-OpenPaper-* status headers
    S->>S: log battery, RSSI, wake reason, firmware
    S->>C: re-read the index for its orientation
    alt index missing or empty
        S-->>F: 503 (firmware retries after 5 min, 15 min, then hourly)
    else
        S->>S: Slots.plan(now) → current slot, seconds to next change
        S->>S: Pick(date, slot, n, k of m) → file
        alt ETag matches file name
            S-->>F: 304 + X-OpenPaper-Sleep-Seconds
        else
            S->>C: stream the BMP from its size folder
            S-->>F: 200 image/bmp + ETag + Last-Modified + X-OpenPaper-Sleep-Seconds
        end
    end
    Note over F: shows the BMP as is, then sleeps until 00:00 or 11:30
```

- **Picking:** a seeded shuffle (FNV-1a + splitmix) for each cycle through the pool. Frames of one orientation share the walk (`slot × m + k`), so they show different photos until the pool runs out.
- **Slots:** 00:00 and 11:30, with a 20-minute tolerance, so a frame that wakes a little early still gets the next slot's photo.
- **Last-Modified is always sent:** without it, firmware v0.1.41 treats a 200 as "not modified" when its stored validator is empty.
- **Settings ETag:** a 304 means the frame doesn't rewrite its flash on every wake.

## See also

- [README.md](../README.md): build, configuration format and update flow.
- [reinstall.md](reinstall.md): step-by-step setup or rebuild.
- [colour.md](colour.md): how photos are toned and dithered for the six-ink panel.
