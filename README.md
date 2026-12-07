# Smile's Radio

**English** | [简体中文](README.zh-CN.md)

A **radio that actually plays broadcasts** for Minecraft 1.20.1 (Fabric). Place a radio block, right-click to tune in, and hear the stations your server configured — local playlists, internet radio, synchronized multiplayer playback, spatial audio, and an LCD that shows `NOSIGNAL` when the signal dies. Carry a personal **Walkman**, pair it to a radio as a remote speaker, and put on **headphones** to listen in your own ears.

## Features

| Feature | Description |
| --- | --- |
| Radio block | Slim form factor, faces the player when placed, needs solid support below |
| Station picker | Search, scrollable list, volume slider (5% steps), scan, confirm |
| Audio sources | Single-track loop / folder playlist / txt playlist (local + remote URLs) / MP3 live stream |
| Multiplayer sync | Every player hears the same content at the same moment |
| Spatialization | Distance attenuation (48 blocks) + constant-power L/R panning |
| Fault display | Red lamp blinking + LCD showing `NOSIGNAL`; normal LCD shows the station frequency |
| Audio processing | Per-track loudness normalization, remote audio download / MP3 transcode / auto-managed cache |
| Walkman | Personal player for every player (Insert key by default); pairs to a radio as a remote speaker, state saved with the player |
| Headphones | Wearable headphones (helmet slot); a noise-cancelling variant turns down the rest of the game; both dyeable in 16 colors |
| Station icons | Local file or image URL, downscaled server-side per requested size |

## Installation

1. Minecraft **1.20.1** + Fabric Loader (≥ 0.20.1) + [Fabric API](https://modrinth.com/mod/fabric-api) (≥ 0.92.12+1.20.1).
2. Put `radio-smile-1.1.1.jar` into `mods/` on both client and server.
3. Optional, client only: install **[Smile's Lib Box](https://github.com/Smile-Wood/Smiles-Lib-Box)** for the in-game config screen, and [ModMenu](https://modrinth.com/mod/modmenu) to open it. Without it, edit `config/radio-smile-client.json` by hand.
4. Non-MP3 audio (ogg / flac / wav …) requires **ffmpeg** on `PATH`, or set the `ffmpeg` field in `stations.json` to an absolute path.

## Server configuration: `config/radio-smile/stations.json`

Located in the game root (global, independent of world saves). Older configs inside `serverconfig/radio-smile/` are migrated automatically. On the first startup a sample file with a reserved `example` entry is generated; change its `id` to activate it. Missing top-level keys are filled in automatically on every startup; existing keys are never overwritten.

```json
{
  "ffmpeg": "",
  "targetLoudness": -19,
  "cache_limit_mb": 0,
  "max_concurrent_downloads": 5,
  "fast_download": false,
  "stations": [
    {
      "id": "fm907",
      "name": "Hangzhou Pop Music Radio",
      "icon": "fm907.png",
      "file": "https://lhttp-hw.qtfm.cn/live/15318146/64k.mp3",
      "mode": "block",
      "rate": "FM90.7"
    },
    {
      "id": "mixlist",
      "name": "Mixed playlist",
      "file": "mylist.txt",
      "mode": "sequence",
      "rate": "FM101.7"
    }
  ]
}
```

| Top-level field | Meaning |
| --- | --- |
| `ffmpeg` | Executable path; empty means use `PATH` |
| `targetLoudness` | Per-track LUFS target (default `-19`, `0` disables); aligns local tracks to internet radio, attenuation only |
| `cache_limit_mb` | Cache cap in MB; `0` (recommended) decides from free disk space automatically |
| `max_concurrent_downloads` | Concurrent remote downloads (default `5`), range `1`–`32` |
| `fast_download` | Skip per-source pre-verification before downloading (faster, less polite) |
| `http_audio` | Optional high-quality HTTP audio service (BETA) — see [`docs/HTTP_STREAMING.md`](docs/HTTP_STREAMING.md) |

| Station field | Meaning |
| --- | --- |
| `id` / `name` / `file` | Unique id (`example` reserved), display name, file / folder / `.txt` list / `http(s)` stream |
| `icon` | Filename in `icons/` or an image URL |
| `mode` | `block`/`single` (single loop), `sequence`/`order` (ordered loop), `random`/`shuffle` (shuffled); default single loop |
| `rate` | Frequency shown on the LCD; `NETWORK` when empty |
| `seed` | Shuffle seed; derived from the id when omitted, keeping all players in sync |

Directory layout: `stations.json`, `audio/` (audio and txt lists), `icons/`, and `cache/` (derived data, safe to delete — transcoded MP3 in `cache/baked/`, downloaded audio and txt caches in `cache/remote/`).

### txt playlists

Point `file` at a `.txt` (also `.list` / `.m3u` / `.m3u8`), local or a **remote URL** (`https://…/list.txt`). First line is the shuffle switch (`false` / `true`), then one source per line:

```text
false
song_a.mp3
folder/song_b.ogg
https://example.com/song.mp3
```

Blank lines and `#` comments are ignored; local paths resolve relative to the txt's directory, then `audio/`, then the config root. Remote audio entries are downloaded, transcoded and cached; live streams (no `Content-Length`) cannot be listed. Remote txt lists are re-checked on every `/radio reload` via ETag/Last-Modified (304 = reuse the local copy) and cached in the same format as audio. Unplayable entries are commented out automatically with a reason at startup.

## In-game usage

| Action | Effect |
| --- | --- |
| Place the radio | Faces the player automatically |
| **Right-click** the radio | Open the station picker (never misplaces a block) |
| Click a station / scroll / ↑↓ | Select; clicking the selected entry again deselects |
| Enter / volume slider / Scan | Confirm / 5% steps / re-fetch the station list |
| **Pair Walkman** button | Bind your walkman to this radio (within 15 blocks); the radio then plays the walkman's channel |
| **Insert** key (default) | Open your personal walkman screen (station + volume, independent of any block) |
| MagicLink button | Copy the radio's station and volume to your walkman |

Wearing headphones while the walkman is **not** paired plays the walkman's channel in your own ears (no attenuation); once paired, audio moves back to the radio. Listening range of a radio block is **48 blocks**. On a fault the LCD shows `NOSIGNAL` and the red lamp blinks (internet radio only); a missing local file is logged only.

| Command | Permission | Description |
| --- | --- | --- |
| `/radio reload` | 2 | Reload config and rebuild all subscriptions |
| `/radio reload <station>` | 2 | Refresh one station; others keep playing |
| `/radio play <station> <track>` | 2 | Jump to track *n* of the current round |
| `/radio status` | 2 | Show station count, epoch and HTTP audio service state |
| `/reload` | 2 | Also reloads the station config |

## Known limitations

- Internet live streams must be MP3 and cannot be seeked; no HLS / HE-AAC.
- Non-MP3 local audio requires ffmpeg; the first start waits for transcoding.
- Playlist track changes are not gapless (short gap while the decoder is rebuilt).

## Build

```bash
./gradlew build
# artifact: build/libs/radio-smile-1.1.1.jar
```

Requires JDK 17+. The prerequisite library Smile's Lib Box must be available locally (built and published to mavenLocal, or checked out as CI does).

## License

MIT — see [LICENSE](LICENSE).
