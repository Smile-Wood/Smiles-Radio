# Smile's Radio

**English** | [简体中文](README.zh-CN.md)

A **radio block that actually plays broadcasts** for Minecraft 1.20.1 (Fabric).

Place a radio, right-click to tune in, and you hear the stations your server configured — local
playlists, internet radio, synchronized multiplayer playback, spatial audio, and an LCD that shows
an error when the signal dies.

---

## Features

| Feature | Description |
|---|---|
| Radio block | Slim form factor (Arknights-inspired), faces the player when placed, needs solid support below |
| Station picker | Search, scrollable list, volume slider (5% steps), scan, confirm |
| Local audio | Single-track loop / playlist (natural filename order / shuffled) |
| Internet radio | Direct connection to a live stream (MP3) |
| **txt redirect playlists** | One txt file mixing local files and remote URLs |
| **Remote audio cache** | Remote URLs are downloaded, transcoded to MP3 and cached locally, with a lightweight proof file |
| Multiplayer sync | Every player hears the same content at the same moment |
| Spatialization | Distance attenuation (audible within 48 blocks) + constant-power L/R panning |
| Fault display | Red light blinking + LCD showing `NOSIGNAL` |
| Normal display | LCD shows the station frequency (e.g. `FM90.7`) |
| Sound effects | Tuning noise on station change, static on a bad network link |

---

## Installation

1. Install Minecraft **1.20.1** + **Fabric Loader** (>= 0.20.1)
2. Add the required dependency:
   - [Fabric API](https://modrinth.com/mod/fabric-api) (>= 0.92.12+1.20.1)
3. Drop `radio-smile-1.0.0.jar` into `mods/`
4. **Optional, client only**: install **smile_libbox** for the in-game config screen (see below) and
   [ModMenu](https://modrinth.com/mod/modmenu) to open it

### Optional (client only): Smile's Lib Box

`smile_libbox` is listed under `recommends`, not `depends`: the mod loads and plays without it.
It is used only to render the config screen, which means:

- **Dedicated servers do not need it at all** — nothing server-side touches the library.
- A client without it still works; edit `config/radio-smile-client.json` by hand instead.
- If it is installed, every option in the ModMenu screen is declared through its
  `ConfigSpec` / `ConfigScreen` API.

Without the library the ModMenu entry returns no screen and logs one warning at startup, rather than
failing to load the mod.

Builds are published per game version (`+1.20.1` … `+1.21.11`). For 1.20.1 use
`smile_libbox-1.0.26+1.20.1.jar` or newer — this mod recommends `>= 1.0.26`. A `+generic.jar` exists
for versions without an exact build, but it carries only the predicate API and enables no
Minecraft-side adapter, so it is not a substitute on 1.20.1. Install exactly one build, and make
sure it matches the game version.

### Optional: ffmpeg

**Non-MP3 audio (ogg / flac / wav ...) needs ffmpeg to be transcoded** before it can play.

- Installed and on `PATH` -> works out of the box
- Not installed -> non-MP3 stations are rejected explicitly (never silently degraded into broken audio)
- If ffmpeg is not on `PATH`, point the `ffmpeg` field in the config at an absolute path

---

## Configuration

### Server: `config/radio-smile/stations.json`

> Location: **game root/config/radio-smile/** (global, independent of the world save)
> Configs from older versions stored in `serverconfig/radio-smile/` inside the world are **migrated automatically**.

```json
{
  "ffmpeg": "",
  "targetLoudness": -19,
  "max_concurrent_downloads": 5,
  "fast_download": false,
  "stations": [
    {
      "id": "tiehen",
      "name": "Tiehen Radio #02",
      "icon": "fm907.png",
      "file": "qtfm_tiehen.ogg",
      "mode": "block",
      "rate": "FM105.7"
    },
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
      "icon": "",
      "file": "mylist.txt",
      "mode": "sequence",
      "rate": "FM101.7"
    }
  ]
}
```

#### Top-level fields (outside the station list)

| Field | Description |
|---|---|
| `ffmpeg` | Path to the ffmpeg executable. **Leave empty to use ffmpeg from `PATH`**; only set it when ffmpeg is not on `PATH` or you need a specific build (e.g. `C:\\tools\\ffmpeg\\bin\\ffmpeg.exe` or `/usr/local/bin/ffmpeg`) |
| `targetLoudness` | Target level for **per-track loudness normalisation** (LUFS, default `-19`; set `0` to disable). When enabled the server measures every local track with ffmpeg during prewarm and stores the result under `cache/loudness/` (named by file content hash); at playback the gain is derived as "target − measured". **This lines up tracks from different masters**, which a single fixed gain cannot do (so there is no `outputGain` anymore). The default `-19` is the **measured level of an internet radio stream**: local tracks are aligned *to* internet radio, while the stream itself is passed through untouched. Attenuation only, never boosting: tracks already quieter than the target stay as they are (gain is clamped to 0~1). Changing this value takes effect immediately with no re-measurement; to re-measure a track, delete its entry under `cache/loudness/` and reload. Setting `0` plays local tracks **raw, with no processing at all** |
| `cache_limit_mb` | Optional cap on the **total cache size** in MB. **Leave `0` (recommended)** — the budget then follows free disk space automatically (see [Cache budget and disk pressure](#cache-budget-and-disk-pressure)). A manual value can tighten it (e.g. `300`), but never exceeds 60% of free space |
| `max_concurrent_downloads` | How many network tracks may be downloading **at the same time** (default `5`, range `1`–`32`). Entries in a `.txt` playlist that are not cached yet are fetched in the background **in playback order**: the next track to air is fetched first, then the rest follow. Too many connections compete with the stream that is currently playing (audible as "it stutters whenever a download starts") — on a small uplink use `2`–`3`; on a fat pipe with long playlists `8`–`16` warms the list up much faster. Takes effect on `/radio reload` |
| `fast_download` | `true` splits **a single file** into as many `Range` segments as `max_concurrent_downloads` and fetches them in parallel (default `false`). Requires the origin to support `Range` — if it answers `200` instead of `206` the download automatically falls back to a single stream and logs one line. **Trade-off: no progressive playback** — segments are written at their offsets, so a track only becomes playable once the whole file has arrived; with it off you keep the usual "publish after 512 KB and keep buffering". Enable it when you care more about filling the whole list quickly than about time-to-first-sound |

#### Station fields

| Field | Required | Description |
|---|---|---|
| `id` | Yes | Unique identifier. **`example` is reserved**: entries with that id are not loaded |
| `name` | Yes | Display name |
| `file` | Yes | Single file / folder (playlist) / `.txt` (redirect) / `http(s)` live stream |
| `icon` | | Icon source: a filename in `icons/`, or an `http(s)` image URL. The server scales it to the client UI size and always re-encodes to PNG; remote icons are cached in `icons/.remote/` and purged when the station is removed or its URL changes |
| `mode` | | See the table below, defaults to single-track loop |
| `rate` | | Frequency/slot shown on the LCD and at the right of the list, e.g. `FM90.7`, `Episode 1`. Empty shows `NETWORK` |
| `seed` | | Seed for shuffling; derived from the id when omitted (keeps every player in sync) |

#### `mode` (playback mode)

| Mode | Accepted values |
|---|---|
| **Single-track loop** | `block` / `single` / `false` / `0` |
| **Sequential loop** (plays the whole list in order, then restarts) | `sequence` / `order` / `loop` / `true` / `1` |
| **Shuffle** (reshuffled every round, identical order for every player within a round) | `random` / `shuffle` |

> Case-insensitive, leading/trailing whitespace allowed. Omitting `mode` means single-track loop.
> When `file` points at a `.txt` the station **cycles through the list even without `mode`**; whether it shuffles
> is decided by the txt's first line.

### Directory layout

```
config/radio-smile/
├── stations.json        station list (+ top-level ffmpeg path)
├── audio/               raw audio / folder playlists / .txt redirect lists
├── icons/               station icons
└── cache/               generated automatically, safe to delete
    ├── manifest.json    audio hash manifest (lightweight verification)
    ├── baked/           transcoded MP3 (ffmpeg output)
    ├── loudness/        measured loudness per track
    └── remote/          remote audio cache + .proof verification files
```

Everything under `cache/` is derived data: delete it at any time and it is rebuilt on the
next start. Its total size is capped automatically — see below.

---

## txt redirect playlists

Point `file` at a `.txt` (also `.list` / `.m3u` / `.m3u8`) to chain several sources into one playlist.

```text
# First line: shuffle switch (the whole line may be omitted = false)
false

# One source per line from here on
song_a.mp3
folder/song_b.ogg
https://example.com/song.mp3
```

### First line: shuffle

| Value | Meaning |
|---|---|
| `false` / `0` / omitted | **No shuffle**: strict top-to-bottom file order (default) |
| `true` / `1` | **Shuffle**: reshuffled every round, identical order for every player within a round |

> Legacy spellings still work: `random`/`shuffle` = shuffle, `sequence`/`order`/`loop` = no shuffle.

### Rules

- **Without shuffle**: playback order = top to bottom in the file; **with shuffle**: reshuffled at the start of every round
- Blank lines and lines starting with `#` are ignored; trailing comments are supported (whitespace required before `#`)
- Local paths are tried against three bases in order: **the txt's own directory → `audio/` → the config root**
  (so `../hit.mp3` inside `audio/lists/rock.txt` points at `audio/hit.mp3`, and `audio/01.mp3` also resolves)
- **Remote URLs are downloaded, transcoded to MP3 and then take part in playback** (that is what gives them a definite duration and lets them join the sync timeline)

### Dead entries are commented out automatically

When the startup check finds an entry that simply cannot be played, the mod **comments that line out and states the
reason**, instead of only spamming the log:

```text
# [已禁用：文件不存在] gone.mp3
# [已禁用：HTTP 403，源文件已失效] https://.../expired.mp3
# [已禁用：流式传输，无法缓存] https://.../live.mp3
```

- The original text is kept verbatim; **delete the `# [已禁用…] ` prefix** to restore the line once it is fixed;
- Remote sources are only commented out on **deterministic 4xx** (400/401/403/404/410) — an expired signed link
  typically answers 403. **408 / 429 / 5xx / timeouts** are treated as transient: logged, file untouched;
- Local files are commented out only when missing, and **only during the startup check** (never mid-playback);
- **If not a single entry resolves, nothing is touched** (WARN only) — all-missing almost always means a wrong path,
  not that every file vanished;
- A remote entry that already has a complete local copy is **never** commented out — an upstream failure does not stop it
  from playing;
- Commenting is **idempotent**: prefixes are never stacked.

---

## Remote audio and caching

### Live streams vs. finite audio

| Type | Detection | Handling |
|---|---|---|
| **Live stream** (unbounded) | no `Content-Length` | **Cannot go into a txt**, only usable as a station `file` |
| **Finite audio file** | has `Content-Length` | Can go into a txt; downloaded, cached, transcoded to MP3, then played |

If a live stream URL appears in a txt, the mod **comments that line out automatically** and states why:

```text
# [disabled: streaming source cannot be cached] https://x/live.mp3
```

### Cache and verification

- Every remote audio file is downloaded into `cache/remote/`
- A few-KB **`.proof`** file is written alongside it (first 8KB of the file + total size)
- On the next start only a Range request for the header is needed — **no re-download**
- When the link expires (e.g. a temporary signed URL with `deadline`) the **existing cache keeps being used**,
  because the local file is complete

> Downloads are transcoded to MP3 automatically. Entries that are not finished stay **pending**:
> reaching that line in the playlist **skips straight to the next track** while the download continues in the background.

---

## Cache budget and disk pressure

Neither cache directory has a fixed size: both follow **free disk space** automatically,
and no configuration is required.

This is not a nicety. On a small VPS disk, an uncapped cache eventually fills the volume, and
then Minecraft fails to write the world save — the only failure in this system that can cause
real damage. Cache, by contrast, is derived data and can be rebuilt at any time, so it is
always the first thing to give way.

**Budget** — the cache may occupy up to **25% of the free space you would have after deleting
the cache**, and nothing at all is written once less than **800 MB** remains. Of that budget,
75% goes to `cache/baked` (transcoded output) and 25% to `cache/remote` (downloaded originals).

**Quality ladder** — as free space tightens, *newly transcoded* tracks use a lower bitrate:

| Free space | Bitrate | Output size vs. 128k |
|---|---|---|
| ≥ 3 GB | 128k | 100% |
| 1.5 – 3 GB | 96k | ~75% |
| 0.8 – 1.5 GB | 64k | ~50% |
| < 0.8 GB | no new cache is written; everything already cached still plays | — |

The bitrate is part of the cache filename, so **already-transcoded tracks are never touched**:
a 128k file is not overwritten by a 64k version when space gets tight, and it is not re-encoded
when space comes back.

**Eviction** — when a directory exceeds its share, files are deleted **oldest access first**.
"Last access" is the file's modification time, refreshed the moment a track actually starts
playing, so frequently played tracks stay and long-unplayed ones are dropped. Anything touched
in the last **45 minutes** is never evicted — the window has to cover the length of a single
track, otherwise a 20-minute mix would be "overdue" halfway through and get deleted mid-stream.

Two consequences worth knowing:

- The first round of playback after a long gap may re-transcode a few tracks (they were evicted).
  That costs CPU time, not data.
- Evicting is logged (`缓存超出预算…`) with sizes, so you can see when the budget is too tight
  for your library. Raise `cache_limit_mb`, or move `config/radio-smile/` to a larger volume.

---

## Client configuration

### ModMenu screen

| Option | Default | Description |
|---|---|---|
| `enableStreaming` | true | Whether to receive the audio stream |
| `maxBandwidthKbps` | 64 | Expected bandwidth |
| `maxChunkBytes` | 8192 | Upper bound for a single chunk |
| `bufferMillis` | 1000 | Jitter buffer length (larger = more resilient, higher latency) |
| `showNetworkStats` | false | Show network debug information |

You can also edit `config/radio-smile-client.json` directly.

---

## In-game usage

| Action | Effect |
|---|---|
| Place the radio | Automatically faces the player |
| **Right-click** (with any item in hand) | Opens the station picker (never places a block by mistake) |
| Click a station in the list | Selects it; **clicking the selected entry again deselects it** |
| Scroll wheel / Arrow up, down | Moves the selection |
| Enter | Confirms and closes |
| Volume slider | 5% per drag step |
| Scan | Re-fetches the station list (does **not** reconnect the stream that is currently playing) |

**Listening range is 48 blocks**; beyond that the server stops pushing audio.

### Fault display

On a fault the LCD shows `NOSIGNAL` and the red light blinks:

| Situation | Behaviour |
|---|---|
| Upstream internet radio died | Continuous static + `NOSIGNAL` |
| Station config invalid / removed | Continuous static + `NOSIGNAL` |
| Player walked away | Quietly stops (not a fault) |
| Local station cannot read its audio | Logged only; the screen does not claim "no signal" |

> "No signal" belongs to **internet radio only** — a missing local file has no signal to lose.

The static obeys that radio's **volume slider**: at 0 both the programme and the static go
completely quiet, at 30% the static is at 30%, and it attenuates with distance just like the
programme. Vanilla "Blocks" / master volume still applies as well.

### Commands

| Command | Permission | Description |
|---|---|---|
| `/radio reload` | 2 | Reloads the config and rebuilds all subscriptions (progress reset) |
| `/radio reload <station>` | 2 | Refreshes one station only; other stations keep playing. The reshuffled round never starts with the track that was playing |
| `/radio play <station> <track>` | 2 | Jumps the station to track `n` of the round it is currently playing (also works for shuffled stations; `n` is the position in that round's order) |
| `/reload` | 2 | Also reloads the station config |

Both `<station>` and `<track>` are tab-completable: station ids come from `stations.json`, track numbers from the station's actual track count.

---

## Known limitations

- Internet live streams **must be MP3** and cannot be seeked; playback is sequential from the moment of connection
- Non-MP3 local audio **hard-depends on ffmpeg**
- The first start waits for transcoding (tens of seconds for large files); afterwards it opens instantly from cache
- Track changes in a playlist are not gapless: the decoder is rebuilt, leaving a very short gap
  (the tail of the previous track plays out first; the server also declares a 500 ms transition window)
- HLS / HE-AAC streams are not supported
- Live streams **cannot** go into a txt playlist (no duration, so they cannot join the sync timeline)

---

## Building from source

```bash
./gradlew build
# artifact: build/libs/radio-smile-1.0.0.jar
```

Requires JDK 17+.

---

## Developer documentation

The engineering handover covers the architecture, network protocol, the audio pipeline and the
pitfalls that have already been hit (English: [HANDOVER.md](HANDOVER.md), Chinese:
[HANDOVER.zh-CN.md](HANDOVER.zh-CN.md)).

---

## License

MIT — see [LICENSE](LICENSE).
