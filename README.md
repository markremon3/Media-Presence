# Media Presence

Media Presence is a native Android application that detects active playback from supported media apps (**YouTube Music**, **YouTube**, and **Lark Player**) and publishes it as Discord Rich Presence using Discord's official Social SDK. Playback detection runs locally through Android MediaSession APIs; the app does not depend on PlayPresence or a separate playback service.

[Download Media Presence for Android](https://github.com/markremon3/Media-Presence/releases/latest)

**Repository:** [`markremon3/Media-Presence`](https://github.com/markremon3/Media-Presence)  
**APK downloads:** [Download Media Presence for Android](https://github.com/markremon3/Media-Presence/releases/latest)  
**Bug reports and requests:** [GitHub Issues](https://github.com/markremon3/Media-Presence/issues)

The original application source is licensed under the [MIT License](LICENSE). Third-party software remains under its own terms. In particular, Discord's proprietary Social SDK is not included in this repository and is not relicensed by the MIT notice.

## Features

- **Smart Detection (Auto):** Monitors active Android media sessions across **YouTube Music** (`com.google.android.apps.youtube.music`), **YouTube** (`com.google.android.youtube`), and **Lark Player** (`com.dywx.larkplayer`), automatically following whichever player is actively playing.
- **Manual player override:** Tap the top-right **`⋮`** menu anytime to switch between **Smart Detection (Auto)** or pin detection to **YouTube Music only**, **YouTube only**, or **Lark Player only**.
- Displays track/video title, artist/channel, album, playback state, active player mode, and locally cached artwork in the app.
- Publishes a Discord **Watching YouTube** activity for YouTube and **Listening to `<Player>`** for YouTube Music / Lark Player, with title, `By Artist`, album/title hover text, clickable song/video/artist/cover links, playback timestamps, and the `play_icon` badge overlay (`markremon3 on github`).
- Resolves HTTPS cover art for Discord automatically:
  - **YouTube Music:** uses supplied HTTPS metadata or matched MediaSession queue artwork.
  - **YouTube:** looks up official YouTube thumbnails via YouTube search (matched by channel, title, and duration).
  - **Lark Player:** looks up high-resolution album covers via the iTunes Search API.
  - **Fallback:** when no public cover match is found for local artwork, uploads a scaled JPEG copy of the local cover bitmap so Discord can still display it.
- Includes a 2-second pause/buffering grace window for YouTube so timeline scrubbing doesn't flash/drop the Discord card, while clearing presence cleanly when playback stops or Notification Listener Access is revoked.
- Provides a foreground service and **Stop Sharing** controls in the app and persistent service notification.

## Requirements

For the distributed app, you need:

- Android 8.0 (API 26) or newer.
- One or more supported players installed: **YouTube Music**, **YouTube**, or **Lark Player**.
- The official Discord Android app, signed in to the account whose activity should appear.
- Notification Listener Access enabled for Media Presence.

The project currently targets API 34.

## Install the APK (for users)

Download the latest APK from [GitHub Releases](https://github.com/markremon3/Media-Presence/releases/latest). Installing a released APK does not require Android Studio, a computer, developer tools, or the Discord Social SDK.

1. Download `Media-Presence.apk` from the release page to your Android phone.
2. Open the downloaded APK. If Android asks, allow your browser or file manager to install apps from this source (**Install unknown apps**), then confirm installation.
3. Open **Media Presence** and tap **Start Sharing**.
4. On first use, the app explains why **Notification Listener Access** is needed and opens Android's settings. Enable access for **Media Presence**, then return to the app.
   - **Android 13+ ("App was denied access" / Restricted setting):** Android blocks Notification Access for sideloaded APKs until unlocked. Tap **Open App Info** in the prompt (or go to **Settings → Apps → Media Presence**), tap the top-right **`⋮`** menu (or scroll to the bottom on Android 15+) → **Allow restricted settings**, then return to **Notification access** and toggle **Media Presence** on.
5. On Android 13 and newer, the app may ask for **Notifications** permission to display the persistent sharing notification and its **Stop sharing** action.
6. Start playback in **YouTube Music**, **YouTube**, or **Lark Player** while signed in to the official Discord app. Use the top-right **`⋮`** menu if you want to pin detection to a specific player.
7. Tap **Stop Sharing** in Media Presence or use **Stop sharing** in its notification when you are done.

### Play Protect & Android 13+ install warnings

Because Media Presence is distributed outside the Google Play Store and requires Android's **Notification Listener Access** (`BIND_NOTIFICATION_LISTENER_SERVICE`) to read active media sessions, Android may show one or both of these built-in sideload protections:

1. **Google Play Protect — *"App blocked to protect your device"* (with only a *"Got it"* button):**
   - **Why it happens:** In regions where Google Play Protect's **Enhanced Fraud Protection** is enabled, Android automatically blocks APKs sideloaded from browsers, Downloads, file managers, or messaging apps if they declare Notification Access. This is a blanket rule for sideloaded apps using that permission, not a malware flag.
   - **How to install:**
     - **With a PC (recommended — keeps Play Protect on):** Connect your phone with USB debugging enabled and run `adb install Media-Presence.apk`.
     - **Directly on your phone:** Open **Google Play Store → profile icon → Play Protect → ⚙️ (Settings)**, temporarily turn off **Scan apps with Play Protect**, install `Media-Presence.apk`, and then turn **Scan apps with Play Protect** back on.

2. **Android 13+ — *"App was denied access"* / *"Restricted setting"* when toggling Notification Access:**
   - Tap **Open App Info** in Media Presence's permission prompt (or go to **Settings → Apps → Media Presence**).
   - Tap the top-right **`⋮`** menu (or scroll to the bottom on newer Android 15+ builds) → **Allow restricted settings** and confirm with your PIN/fingerprint.
   - Return to **Notification access** and toggle **Media Presence** on.

### Permissions and access

| Access | Required? | Why |
| --- | --- | --- |
| Notification Listener Access | Yes | Lets Android expose active MediaSessions from other apps. The app filters for the supported media players and reads playback metadata, not notification contents. |
| Notifications (`POST_NOTIFICATIONS`, Android 13+) | Optional | Controls notification display permission for the ongoing sharing service notification. It is separate from MediaSession access. |
| Internet | Yes, granted automatically by Android | Used by the Discord Social SDK and to let Discord retrieve an eligible HTTPS artwork image URL. No runtime prompt is shown. |
| Foreground service | Used while sharing | Keeps the user-started playback monitor active and provides a persistent service notification. Android handles this through the app's service; there is no separate runtime permission prompt for this manifest permission. |

The app does not request Accessibility access, root access, Discord credentials, or OAuth login.

## Discord Rich Presence

The app switches between public Discord Application IDs matching the active player (**YouTube Music**, **YouTube**, or **Lark Player**) and communicates with the signed-in Discord Android client through the supplied Social SDK's Android presence transport. End users do not enter Discord credentials or tokens, perform OAuth login in this app, or create a Discord Developer application.

The activity is formatted as **Watching YouTube** for YouTube and **Listening to `<Player>`** for YouTube Music and Lark Player, with the track/video title, artist/channel prefixed by **By**, clickable links for the title, artist/channel, and cover artwork, album text (falling back to title when blank), an HTTPS cover image URL, the `play_icon` badge overlay, and timestamps while playback is active. The app does not publish a bot presence.

### Playback behavior

- **Playing:** publishes the activity and timestamps derived from MediaSession position and duration.
- **Seeking or track change:** publishes updated position or track information. On YouTube, a 2-second pause/buffering grace window keeps the card intact during timeline scrubbing.
- **Paused or buffering:** clears the Discord activity (after the 2-second grace window on YouTube) to avoid showing a timer that continues moving incorrectly. Track details remain available in the app; presence is published again when playback resumes.
- **Stopped, no usable session, or revoked Notification Access:** clears Discord activity.

## Album artwork

Android MediaSession often provides artwork only as a local bitmap or `content://` URI, which Discord cannot fetch directly.

The app caches local artwork for its own UI. For Discord, it resolves an HTTPS artwork URL in order:
1. Accepted HTTPS artwork URL from MediaSession metadata or a matched YouTube Music queue item.
2. Public lookup — YouTube search thumbnail (`i.ytimg.com`) for YouTube, or iTunes Search API (`600x600`) for Lark Player / local music tracks.
3. Scaled JPEG fallback upload to Catbox when no confident public lookup match is found and a local cover bitmap is available.

## Privacy

Playback is detected on-device. The app requests Notification Listener Access only because Android requires it to inspect active media sessions via `MediaSessionManager`; it filters sessions to the supported players and does not read notification text. When a player does not expose an HTTPS artwork URL directly, the app may query YouTube/iTunes with the track or video metadata, or upload a scaled copy of the local cover bitmap as a fallback so Discord can display artwork. Current track details and your detection mode preference are stored in app-private preferences.

## Build from source (for developers)

Installing the released APK does not require any of the tools or SDK files in this section.

### Development requirements

- Android Studio.
- JDK 17.
- Android Gradle Plugin 9.2.1 and the included Gradle Wrapper (Gradle 9.4.1).
- Android SDK Platform 37.
- Android NDK 28.2.13676358.
- CMake 3.22.1.
- An authorized local copy of Discord Social SDK 1.11.24259 for this integration. See [Discord Social SDK setup](#discord-social-sdk-setup).

### 1. Obtain the Discord Social SDK

The proprietary SDK is intentionally excluded from this repository. Do not commit or mirror it. Each contributor must obtain an authorized SDK copy through Discord's Developer Portal. Discord's [official release notes](https://discord.com/developers/docs/social-sdk/release_notes.html) describe the download location: open an application for which you are authorized and use its **Discord Social SDK** section. Access is application-scoped; ask the maintainer or Discord for an authorized route if you cannot access the SDK for this integration.

Extract SDK version 1.11.24259 so the following file exists relative to the repository root:

```text
DiscordSocialSdk-1.11.24259/discord_social_sdk/lib/release/discord_partner_sdk.aar
```

The AAR supplies the Prefab package that CMake links as `discord_partner_sdk::discord_partner_sdk`. The CMake project is at `app/src/main/cpp/CMakeLists.txt`. Keep the SDK binaries unchanged and preserve the package's `License-Notices.txt` locally. The repository is not buildable from a fresh checkout until an authorized SDK copy is installed at the expected path.

### 2. Install Android build components

Use Android Studio's SDK Manager to install Android SDK Platform 37, NDK 28.2.13676358, and CMake 3.22.1. Ensure Android Studio uses JDK 17.

### 3. Build the APK

Open the repository root in Android Studio, allow Gradle sync to complete, then build via Android Studio or the included Gradle Wrapper:

- **Debug APK:** `./gradlew :app:assembleDebug` → `app/build/outputs/apk/debug/Media-Presence.apk`
- **Signed Release APK:** create a local `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) pointing to your private keystore and run `./gradlew :app:assembleRelease` → `app/build/outputs/apk/release/Media-Presence.apk`

Do not commit the locally downloaded SDK, `local.properties`, `keystore.properties`, keystores, backups, or generated build output.

## Troubleshooting

- **"App was denied access" / "Restricted setting" when enabling Notification Access (Android 13+):** Open **Settings → Apps → Media Presence** (or tap **Open App Info** inside the app's permission dialog), tap the top-right **`⋮`** menu (or scroll to the bottom on newer Android skins) → **Allow restricted settings**, confirm with your PIN/fingerprint, then toggle **Notification access** on.
- **No track appears:** confirm a supported player is playing, sharing is enabled, the top-right **`⋮`** menu is set to **Smart Detection (Auto)** (or the right player), and Notification Listener Access is enabled for this app.
- **Android settings opened but sharing did not start:** return to Media Presence after granting access. If access was denied, press Start Sharing again and grant it.
- **Discord activity is missing:** make sure the official Discord Android app is installed and signed in, sharing is active, and the app has not been stopped by Android's foreground-service controls or OEM battery restrictions.
- **Artwork is missing in Discord:** the app first tries supplied HTTPS artwork, then public YouTube/iTunes lookup, then a scaled fallback upload of the local bitmap. If the device is offline or the player supplied no artwork, Discord falls back to the player's application icon with the play badge.
- **Gradle reports that the Discord SDK AAR or Prefab package is missing:** check the SDK version and exact local directory structure above. Do not add the SDK binaries to Git.
- **The foreground-service notification is absent from the notification drawer on Android 13+:** grant `POST_NOTIFICATIONS`. Notification Listener Access is a separate required setting.
- **Build tools are missing:** install the exact SDK, NDK, CMake, and JDK versions listed above, then sync again.

## Known limitations

- Discord presence is cleared during pause and buffering (after a 2-second seek grace window on YouTube); a frozen progress timer is not represented.
- Discord's client rate-limits Rich Presence updates, so rapid track changes can take a few seconds to reflect in Discord.
- The service currently declares the `dataSync` foreground-service type and targets API 34.
- Building from source requires authorized access to the proprietary Discord Social SDK (`1.11.24259`).

## License and third-party software

Original application source is licensed under MIT; see [`LICENSE`](LICENSE). The Discord Social SDK is proprietary and omitted from Git. It must be obtained and used only as authorized by Discord, and its terms are separate from this project's MIT license. Other dependencies and third-party materials retain their own license terms. Do not redistribute raw Discord SDK files.
