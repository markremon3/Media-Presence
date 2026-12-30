package top.bridgeapi.ytmusicpresence

/** Small JNI facade over the supplied Discord Social SDK C++ API. */
internal class DiscordBridge {
    external fun nativeStart(applicationId: Long): Boolean
    external fun nativePump()
    external fun nativePublish(
        appName: String,
        activityType: Int,
        useDetailsStatusDisplay: Boolean,
        smallImageAssetId: String,
        title: String,
        artist: String,
        album: String,
        artworkUrl: String,
        detailsUrl: String,
        stateUrl: String,
        largeUrl: String,
        startMs: Long,
        endMs: Long
    )
    external fun nativeClear()
    external fun nativeStop()

    companion object {
        init { System.loadLibrary("ytmusic_presence") }
    }
}
