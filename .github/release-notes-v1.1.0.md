# Smile's Radio 1.1

Major feature release: portable Walkmans, headphones, network radio downloads and channel cover art, plus a large audio and GUI polish pass.

## Added

- **Walkman (portable receiver)**: pair a handheld Walkman with a radio block (Bluetooth-style pairing, separate from connection state). Station and volume sync both ways, automatic reconnect after relogin, cross-dimension standby, and switching stations on the Walkman mutes the paired radio.
- **Headphones & noise-cancelling variant**: two wearable armor-textured headphone items. Craft headphones with wool for the noise-cancelling version, dye it with wool colors, wash dye off in a cauldron, and strip noise cancellation with shears. Wearing the NC pair reduces game sounds to 30%.
- **Network radio downloads**: configurable concurrent downloads, playback-priority scheduling, segmented fast downloads, and a persistent disk cache with content-hash reload detection.
- **Channel cover art**: network-sourced icons scaled to the current GUI size, progressive loading, per-endpoint rate limiting and HTTP fallback.
- **Disc-change sound** (Beta): a short vinyl-stop effect on track changes, previewable from the config screen.

## Changed & Fixed

- Volume semantics reworked: actual gain and device volume are now separate; volume 0 means standby (no subscription, no packets, display off).
- Fixed silent headphone channels, the transient audio burst when switching to a network station, and Walkman volume being overwritten by radio standby.
- Playlist timeline is pinned per station, so resubscribing no longer reshuffles the track order.
- Pending/transcoding remote playlist entries stay in the pool as placeholders instead of being dropped.
- DRM-protected entries are detected and skipped with a clear notice, instead of a false "downloading" message.
- Signal-loss messages now follow the block's NOSIGNAL display state; headphones have their own fault watchdog.
- Fixed the scrollbar thumb jumping to the other half of the track after dragging to the bottom (drag anchor coordinate fix).
- Diagnostic logging lowered to DEBUG by default; dedicated servers still need no Smile's Lib Box.

## Requires

- Minecraft **1.20.1 (Fabric)** and [Fabric API](https://modrinth.com/mod/fabric-api)
- *Optional, client only:* [Smile's Lib Box](https://modrinth.com/mod/smile-lib-box) 1.0.26+ for the in-game settings screen, plus [Mod Menu](https://modrinth.com/mod/modmenu)

## Links

- Source code: [GitHub](https://github.com/Smile-Wood/Smiles-Radio) · Bug reports: [Issues](https://github.com/Smile-Wood/Smiles-Radio/issues)
