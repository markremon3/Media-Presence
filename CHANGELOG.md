# Changelog

## v2.1.1 - 2026-12-30

- Made the `play_icon` corner badge clickable, linking to `https://github.com/markremon3/Media-Presence` via `ActivityAssets::SetSmallUrl`.

## v2.1.0 - 2026-12-30

- Matched Discord Rich Presence formatting and interactivity with the Chrome extension:
  - YouTube now publishes as **Watching YouTube** (Activity type `Watching`), while YouTube Music and Lark Player publish as **Listening to `<Player>`** with `StatusDisplayTypes::Details`.
  - Added clickable Discord links for song/video title (`details_url`), artist/channel (`state_url`), and cover artwork (`large_url`).
  - Added YouTube Music InnerTube (`WEB_REMIX`) lookup for watch, artist channel, and album links (falling back to YouTube search), extracted YouTube channel URLs from InnerTube search, and extracted iTunes `trackViewUrl`/`artistViewUrl`/`collectionViewUrl` for Lark Player.
  - Added UTF-8-safe truncation (≤ 128 bytes), 1-character zero-width-space padding, and title fallback for `large_text` when album text is blank.
  - Extended the metadata grace window to cover link lookups without firing unnecessary bitmap uploads when Discord artwork is already known.

## v2.0.0 - 2026-12-28

- Renamed the app, UI, notification, and APK output (`Media-Presence.apk`) to **Media Presence**.
- Added multi-player support for **YouTube Music**, **YouTube**, and **Lark Player**, each with its own Discord Application ID and `"Listening to <Player>"` header.
- Added **Smart Detection (Auto)** as the default mode, with a top-right **`⋮`** settings menu for pinning detection to a single player.
- Added the `play_icon` Rich Presence small-image badge with `"markremon3 on github"` hover text.
- Added hybrid HTTPS cover resolution (`DiscordArtworkResolver`): YouTube InnerTube thumbnail search for YouTube, iTunes Search API (`600x600`) for Lark Player / local music tracks, and scaled JPEG fallback uploads when no public match is found.
- Added a 1.8-second cover grace window and timestamp burst deduplication for faster first-paint artwork in Discord.
- Added a 2-second pause/buffering grace buffer for YouTube so timeline scrubbing does not flash or drop the Discord activity.
- Added optional local release signing in `app/build.gradle.kts` via gitignored `keystore.properties`.

## v1.0.0 - 2026-11-29

- Initial Android MediaSession monitoring for YouTube Music.
- Notification Listener Access onboarding and foreground sharing service with Start/Stop controls.
- Discord Listening Rich Presence via the Discord Social SDK and native C++ JNI bridge.
- Track title, artist, album, playing timestamps, local artwork caching, and matched queue artwork URL selection.
