# Smile's Radio

**English** | [简体中文](README.zh-CN.md)

A **radio block that actually plays broadcasts** for Minecraft 1.20.1 (Fabric). Place a radio, right-click to tune in, and hear the stations your server configured — local playlists, internet radio, synchronized multiplayer playback, spatial audio, and an LCD that shows errors when the signal dies.

## Features

| Feature | Description |
| --- | --- |
| Radio block | Slim form factor, faces the player when placed, needs solid support below |
| Station picker | Search, scrollable list, volume slider (5% steps), scan, confirm |
| Audio sources | Single-track loop / folder playlist / txt redirect list (local + remote URLs) / MP3 live stream |
| Multiplayer sync | Every player hears the same content at the same moment |
| Spatialization | Distance attenuation (48 blocks) + constant-power L/R panning |
| Fault display | Red light blinking + LCD showing `NOSIGNAL`; normal LCD shows the station frequency |
| Audio processing | Per-track loudness normalisation, remote audio download / MP3 transcode / local cache |

## Installation

1. Minecraft **1.20.1** + Fabric Loader (≥ 0.20.1) + [Fabric API](https://modrinth.com/mod/fabric-api) (≥ 0.92.12+1.20.1).
2. Put `radio-smile-1.1.0.jar` into `mods/`.
3. Optional, client only: install **smile_libbox** for the in-game config screen and [ModMenu](https://modrinth.com/mod/modmenu) to open it. Without it, edit `config/radio-smile-client.json` by hand.
4. Non-MP3 audio (ogg / flac / wav …) needs **ffmpeg** on `PATH`, or set the `ffmpeg` field to an absolute path.

## Server configuration: `config/radio-smile/stations.json`

Located in the game root (global, independent of world saves). Older configs in `serverconfig/radio-smile/` are migrated automatically.

```json
{
  "ffmpeg": "",
  "targetLoudness": -19,
  "max_concurrent_downloads": 5,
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
| `max_concurrent_downloads` | Concurrent remote downloads (default `5`), `1`–`32` |
| `cache_limit_mb` | Optional cache cap; `0` (recommended) follows free disk space automatically |

| Station field | Meaning |
| --- | --- |
| `id` / `name` / `file` | Unique id (`example` reserved), display name, file / folder / `.txt` / `http(s)` stream |
| `icon` | Filename in `icons/` or an image URL |
| `mode` | `block`/`single` (single loop), `sequence`/`order` (ordered loop), `random`/`shuffle` (shuffled); default single loop |
| `rate` | Frequency shown on the LCD; `NETWORK` when empty |
| `seed` | Shuffle seed; derived from id when omitted to keep players in sync |

Directory layout: `stations.json`, `audio/` (audio and txt lists), `icons/`, and `cache/` (derived data, safe to delete; transcoded MP3, loudness data, remote cache).

### txt playlists

Point `file` at a `.txt` (also `.list` / `.m3u` / `.m3u8`); first line is the shuffle switch (`false` / `true`), then one source per line. Blank lines and `#` comments are ignored; local paths resolve relative to the txt's directory, then `audio/`, then the config root. Remote URLs are downloaded, transcoded and cached; live streams cannot be used here. Unplayable entries are commented out automatically with a reason at startup.

## In-game usage

| Action | Effect |
| --- | --- |
| Place the radio | Faces the player automatically |
| **Right-click** | Open the station picker (never misplaces a block) |
| Click a station / scroll / ↑↓ | Select; clicking the selected entry again deselects |
| Enter / volume slider / Scan | Confirm / 5% steps / re-fetch station list |

Listening range is **48 blocks**. On a fault the LCD shows `NOSIGNAL` and the red light blinks (internet radio only); a missing local file is logged only.

| Command | Permission | Description |
| --- | --- | --- |
| `/radio reload` | 2 | Reload config and rebuild all subscriptions |
| `/radio reload <station>` | 2 | Refresh one station; others keep playing |
| `/radio play <station> <track>` | 2 | Jump to track *n* of the current round |
| `/reload` | 2 | Also reloads the station config |

## Known limitations

- Internet live streams must be MP3 and cannot be seeked; no HLS / HE-AAC.
- Non-MP3 local audio requires ffmpeg; first start waits for transcoding.
- Playlist track changes are not gapless (short gap while the decoder is rebuilt).

## Build

```bash
./gradlew build
# artifact: build/libs/radio-smile-1.1.0.jar
```

Requires JDK 17+. More notes in [`docs/`](docs/).

## License

MIT — see [LICENSE](LICENSE).
