package top.bridgeapi.ytmusicpresence

/** Supported Android media players and their corresponding Discord Rich Presence applications. */
enum class MediaPlayerSource(
    val prefValue: String,
    val displayName: String,
    val shortLabel: String,
    val packageName: String,
    val discordApplicationId: Long,
    val playBadgeAssetId: String,
    val activityType: Int,
    val useDetailsStatusDisplay: Boolean
) {
    YOUTUBE_MUSIC(
        prefValue = "youtube_music",
        displayName = "YouTube Music",
        shortLabel = "YT Music",
        packageName = "com.google.android.apps.youtube.music",
        discordApplicationId = 1572968343231533076L,
        playBadgeAssetId = "1587101526332018811",
        activityType = 2,
        useDetailsStatusDisplay = true
    ),
    YOUTUBE(
        prefValue = "youtube",
        displayName = "YouTube",
        shortLabel = "YouTube",
        packageName = "com.google.android.youtube",
        discordApplicationId = 1587106490064445644L,
        playBadgeAssetId = "1587106657190682776",
        activityType = 3,
        useDetailsStatusDisplay = false
    ),
    LARK_PLAYER(
        prefValue = "lark_player",
        displayName = "Lark Player",
        shortLabel = "Lark Player",
        packageName = "com.dywx.larkplayer",
        discordApplicationId = 1587106743593345066L,
        playBadgeAssetId = "1587107008178552943",
        activityType = 2,
        useDetailsStatusDisplay = true
    );

    companion object {
        const val ACTIVE_PREF_KEY = "activePlayer"

        fun fromPref(value: String?): MediaPlayerSource? =
            entries.firstOrNull { it.prefValue == value }

        fun fromPackageName(packageName: String?): MediaPlayerSource? =
            entries.firstOrNull { it.packageName == packageName }
    }
}

/** User-selectable player detection mode: Smart Detection (Auto) or pinned to a single player. */
enum class PlayerSelectionMode(
    val prefValue: String,
    val menuLabel: String,
    val pinnedPlayer: MediaPlayerSource?
) {
    AUTO(
        prefValue = "auto",
        menuLabel = "Smart Detection (Auto)",
        pinnedPlayer = null
    ),
    YOUTUBE_MUSIC(
        prefValue = "youtube_music",
        menuLabel = "YouTube Music only",
        pinnedPlayer = MediaPlayerSource.YOUTUBE_MUSIC
    ),
    YOUTUBE(
        prefValue = "youtube",
        menuLabel = "YouTube only",
        pinnedPlayer = MediaPlayerSource.YOUTUBE
    ),
    LARK_PLAYER(
        prefValue = "lark_player",
        menuLabel = "Lark Player only",
        pinnedPlayer = MediaPlayerSource.LARK_PLAYER
    );

    fun acceptsPackage(packageName: String?): Boolean = when (val pinned = pinnedPlayer) {
        null -> MediaPlayerSource.fromPackageName(packageName) != null
        else -> packageName == pinned.packageName
    }

    companion object {
        const val PREF_KEY = "detectionMode"

        fun fromPref(value: String?): PlayerSelectionMode =
            entries.firstOrNull { it.prefValue == value } ?: AUTO
    }
}
