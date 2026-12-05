# Smile's Radio 1.1.1

Maintenance release: network-hosted txt playlists and a unified remote cache format.

## Added

- **Network txt playlists**: a station's `file` may now be an `http(s)` URL pointing to a `.txt` playlist, in exactly the same format as local txt files. The list is downloaded in the background, validated with `ETag` / `Last-Modified` conditional requests (304 reuses the cached copy), and atomically swapped in. All existing txt parsing, timeline and pre-download logic is reused unchanged.
- Links inside such a playlist that return plain text rather than audio are handled by the same txt pipeline.

## Changed & Fixed

- All remote cache entries now share one directory and one naming scheme: data in `<id>.tmp`, validation in `<id>.proof`.
- Txt playlists are distinguished from audio by a `SRTXT1` magic line in the `.proof` file, so the startup sweep no longer mistakes a cached playlist for an incomplete download and deletes it.
- Beta builds no longer upload to Modrinth; they are archived as GitHub Releases only. Full releases still publish to both GitHub and Modrinth.

## Requires

- Minecraft **1.20.1 (Fabric)** and [Fabric API](https://modrinth.com/mod/fabric-api)
- *Optional, client only:* [Smile's Lib Box](https://modrinth.com/mod/smile-lib-box) 1.0.26+ for the in-game settings screen, plus [Mod Menu](https://modrinth.com/mod/modmenu)

## Links

- Source code: [GitHub](https://github.com/Smile-Wood/Smiles-Radio) · Bug reports: [Issues](https://github.com/Smile-Wood/Smiles-Radio/issues)
