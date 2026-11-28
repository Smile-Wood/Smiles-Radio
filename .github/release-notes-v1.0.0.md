# Smile's Radio 1.0.0

First stable release. A radio block for Minecraft **1.20.1 (Fabric)** that actually plays audio: place it, right-click, pick a station.

## Features

- **Radio block** — slim slab-style model facing the player; needs a solid block underneath
- **Station picker** — search, scrolling list, 5%-step volume slider, scan, confirm
- **Local audio** — a single track, or a playlist played in filename order or shuffled
- **Internet radio** — direct MP3 streams
- **txt redirect playlists** — one `.txt` mixing local files and URLs; relative paths resolve against the list file, and dead entries get commented out in place with the reason (`HTTP 403`, `file missing`, `live stream`)
- **Network cache** — remote tracks are downloaded, transcoded to MP3 and cached locally, verified by a lightweight digest
- **Multiplayer sync** — every player hears the same moment of the same track
- **Spatial audio** — 48-block distance falloff with constant-power stereo panning, mixed through the vanilla sound settings
- **Failure display** — blinking red lamp and `NOSIGNAL` on the LCD; normally it shows the frequency, e.g. `FM90.7`
- **Tuning sounds** — a short burst when switching stations, plus crackle when the network degrades

## Requirements

1. Minecraft **1.20.1** with **Fabric Loader** (>= 0.20.1)
2. [Fabric API](https://modrinth.com/mod/fabric-api) — required
3. *Optional, client only:* [Smile's Lib Box](https://modrinth.com/mod/smile-lib-box) for the in-game settings screen, plus [Mod Menu](https://modrinth.com/mod/modmenu) to open it
4. *Optional:* `ffmpeg` on `PATH` to play non-MP3 sources (ogg / flac / wav)

Dedicated servers do **not** need Smile's Lib Box — nothing server-side uses it. A client without it plays audio just fine; settings live in `config/radio-smile-client.json`.

## Setup

Stations are defined server-side in `config/radio-smile/stations.json`. Operators can drive them from the console:

| Command | Permission | What it does |
|---|---|---|
| `/radio reload` | 2 | Reload config and rebuild every subscription |
| `/radio reload <station>` | 2 | Refresh one station without interrupting the others |
| `/radio play <station> <index>` | 2 | Jump to the n-th track of the current round |

## Notes

- Source code: [GitHub](https://github.com/Smile-Wood/Smiles-Radio) · Bug reports: [Issues](https://github.com/Smile-Wood/Smiles-Radio/issues)
