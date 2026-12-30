# Canadian IPTV Mobile

Mobile & tablet Android APK companion for **Canadian IPTV** (`ca.canadianiptv.mobile`), built for touch navigation in both portrait and landscape modes.

## Features
- **Docked 16:9 Portrait Player + Fullscreen Landscape Toggle**: Keep browsing channels, EPG, or episodes below while watching video in portrait, or tap `⛶ Full` (or rotate) for edge-to-edge fullscreen without restarting playback.
- **Touch Video Controls**: Scrubber `SeekBar`, `-15s` / `+15s`, Play/Pause, Next Episode, Alternate Channel Versions, Audio & Subtitle track selection, Playback Speed (`0.5x–2.0x`), Sleep Timer, Technical Stats HUD, Surface/Decoder switching (`SurfaceView` / `TextureView` Compatibility / Safe Software), and Recent Channel chips.
- **Xtream Codes & M3U Multi-Playlist Support**: Add, edit, toggle, and test multiple Xtream or M3U playlists.
- **TV Guide & Catch-up**: Live Now/Next EPG rows, full programme details + provider Catch-up playback, instant filter bar, category pills, natural sorting, adult filter, and group cleanup.
- **Free TV & FAST Sources + Country → Language Drill-Down**: Includes an explicit open-source & FAST stream notice (`All Open + FAST` vs `Public / FTA Only`), Country → Language → Source sub-menu chips, and an on-demand stream **Health Monitor** to detect and hide offline feeds.
- **Movies & TV Shows Poster Grid**: Adaptive 3–5 column poster cards, 7 sort modes (`Latest Releases`, `Recently Added`, `Most Popular`, `Top Rated`, `A–Z`, `Z–A`, `Provider Order`), resume points & watched badges, and Series Detail season/episode lists.
- **Cross-Device Sync (`canadian-iptv-backup.json`)**: Export/Import backup `.json` files via Android Storage (`Downloads`/Drive), HTTP URL import, Clipboard Sync, or the built-in LAN QR/Web setup server—100% compatible with **Canadian IPTV (Android TV)** and **Canadian IPTV (Tizen)**.
- **In-App Updates & Parental PIN**: Checks GitHub Releases (`DeadManBP/Canadian-IPTV-Mobile`) for newer APK builds and supports 4-digit PIN locks on launch, settings, and adult categories.

## GitHub Actions Signing Secrets
To maintain consistent app signatures across in-app APK updates on `DeadManBP/Canadian-IPTV-Mobile`, set these repository Actions secrets (`Settings -> Secrets and variables -> Actions`):
- `KEYSTORE_BASE64`: Base64-encoded PKCS12 keystore (`base64 -w0 keystore.p12`)
- `KEYSTORE_PASSWORD`: Keystore & key password
- `KEY_ALIAS`: Key alias inside the keystore

If those secrets are not configured yet, the release workflow falls back to a temporary signing certificate so CI still produces an installable release APK.
