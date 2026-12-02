A radio block for Minecraft **1.20.1 (Fabric)** that actually plays audio. Place it, right-click, pick a station — a local playlist, an internet radio stream, or a plain `.txt` that mixes both.

## Features

- **Radio block** — slim slab-style model that faces the player when placed; needs a solid block underneath
- **Station picker** — search, scrolling list, 5%-step volume slider, scan, confirm
- **Local audio** — a single track, or a playlist played in natural filename order or shuffled
- **Internet radio** — direct MP3 streams
- **txt redirect playlists** — one `.txt` mixing local files and URLs; relative paths resolve against the list file, and dead entries get commented out in place with the reason (`HTTP 403`, `file missing`, `live stream`)
- **Network cache** — remote tracks are downloaded, transcoded to MP3 and cached locally, verified by a lightweight digest; parallel fetching is capped by `max_concurrent_downloads` (default 5), and `fast_download` splits one track into ranges
- **Station icons** — a file under `icons/` or any `http(s)` image URL; the server downsizes and converts it to PNG at exactly the pixel size each client's GUI scale needs, and drops the cache when a station is removed or its icon changes
- **Multiplayer sync** — every player hears the same moment of the same track
- **Spatial audio** — 48-block distance falloff with constant-power stereo panning
- **Failure display** — blinking red lamp and `NOSIGNAL` on the LCD; normally it shows the frequency, e.g. `FM90.7`
- **Tuning sounds** — a short burst when switching stations, plus crackle when the network degrades

## Installation

1. Minecraft **1.20.1** with **Fabric Loader** (>= 0.20.1)
2. [Fabric API](https://modrinth.com/mod/fabric-api) — required
3. *Optional, client only:* [Smile's Lib Box](https://modrinth.com/mod/smile-lib-box) for the in-game settings screen, plus [Mod Menu](https://modrinth.com/mod/modmenu) to open it
4. *Optional:* `ffmpeg` on `PATH` to play non-MP3 sources (ogg / flac / wav)

**Dedicated servers do not need Smile's Lib Box.** Nothing server-side uses it. A client without it plays audio just fine; settings live in `config/radio-smile-client.json`.

## Usage

Place the block, right-click it, pick a station, confirm. Stations are defined server-side in `config/radio-smile/stations.json`, and OPs can drive them from the console:

| Command | Permission | What it does |
|---|---|---|
| `/radio reload` | 2 | Reload config and rebuild every subscription |
| `/radio reload <station>` | 2 | Refresh one station without interrupting the others |
| `/radio play <station> <index>` | 2 | Jump to the n-th track of the current round |

## 中文说明

Minecraft **1.20.1 (Fabric)** 的收音机方块：放下、右键、选台，就能听到服务端配置的电台。

本地歌单（自然序 / 打乱）、网络电台直连、一个 txt 混写本地文件与网址；网络音频会自动下载、转成 MP3 并缓存（并发上限可配，可开分片下载）；电台图标可以放 `icons/` 里，也可以直接写图片网址，服务端按每个客户端的界面缩放出对应尺寸的 PNG；所有玩家听到同一时刻的同一内容；48 格距离衰减与左右声像；故障时红灯闪烁、液晶屏显示 `NOSIGNAL`。

服务端无需安装 Smile's Lib Box，只有客户端的图形化配置界面需要它。

## Links

- [Source code](https://github.com/Smile-Wood/Smiles-Radio)
- [中文 README](https://github.com/Smile-Wood/Smiles-Radio/blob/main/README.zh-CN.md)
