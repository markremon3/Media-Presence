#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <cctype>
#include <exception>
#include <memory>
#include <optional>
#include <string>
#include <utility>
#define DISCORDPP_IMPLEMENTATION
#include <discordpp.h>

namespace {
constexpr char kLogTag[] = "YTMusicPresence";
constexpr uint64_t kDefaultApplicationId = 1572968343231533076ULL;
constexpr char kDefaultPlayBadgeAssetId[] = "1587101526332018811";
constexpr char kPlayBadgeHoverText[] = "markremon3 on github";
std::unique_ptr<discordpp::Client> client;
uint64_t activeApplicationId = 0;
struct PendingPresenceUpdate {
    std::optional<discordpp::Activity> activity;
    uint64_t generation;
    bool clear;
};
std::optional<PendingPresenceUpdate> pendingPresenceUpdate;
bool presenceUpdateInFlight = false;
uint64_t presenceGeneration = 0;

std::string cleanPresenceText(const char* raw) {
    if (!raw) return {};
    std::string text(raw);
    for (char& character : text) {
        const auto byte = static_cast<unsigned char>(character);
        if (byte < 0x20 || byte == 0x7f) character = ' ';
    }
    const auto first = text.find_first_not_of(" \t\r\n");
    if (first == std::string::npos) return {};
    const auto last = text.find_last_not_of(" \t\r\n");
    text = text.substr(first, last - first + 1);

    std::string normalized = text;
    for (char& character : normalized) {
        character = static_cast<char>(std::tolower(static_cast<unsigned char>(character)));
    }
    if (normalized == "null" || normalized == "unknown" || normalized == "undefined" || normalized == "n/a") {
        return {};
    }
    return text;
}

bool hasByPrefix(const std::string& text) {
    return text.size() >= 3 &&
        std::tolower(static_cast<unsigned char>(text[0])) == 'b' &&
        std::tolower(static_cast<unsigned char>(text[1])) == 'y' &&
        std::isspace(static_cast<unsigned char>(text[2]));
}

void dispatchPresenceUpdate(discordpp::Activity activity, uint64_t generation) {
    if (!client || generation != presenceGeneration) return;
    if (presenceUpdateInFlight) {
        // Keep just the newest full activity; older timer ticks must not overtake it.
        pendingPresenceUpdate = PendingPresenceUpdate{std::move(activity), generation, false};
        return;
    }

    presenceUpdateInFlight = true;
    client->UpdateRichPresence(std::move(activity), [](discordpp::ClientResult result) {
        if (result.Successful()) {
            __android_log_print(ANDROID_LOG_INFO, kLogTag, "Discord SDK Rich Presence update succeeded");
        } else {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "Discord SDK Rich Presence update failed: errorType=%d errorCode=%d error=%s",
                                static_cast<int>(result.Type()), result.ErrorCode(), result.Error().c_str());
        }
        presenceUpdateInFlight = false;
        if (!pendingPresenceUpdate || !client) return;

        PendingPresenceUpdate next = std::move(*pendingPresenceUpdate);
        pendingPresenceUpdate.reset();
        if (next.generation != presenceGeneration) return;
        if (next.clear) {
            __android_log_print(ANDROID_LOG_INFO, kLogTag, "Applying queued Discord Rich Presence clear");
            client->ClearRichPresence();
        } else if (next.activity) {
            dispatchPresenceUpdate(std::move(*next.activity), next.generation);
        }
    });
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_top_bridgeapi_ytmusicpresence_DiscordBridge_nativeStart(JNIEnv*, jobject, jlong applicationId) {
    const uint64_t targetAppId = applicationId > 0 ? static_cast<uint64_t>(applicationId) : kDefaultApplicationId;
    if (client && activeApplicationId == targetAppId) return JNI_TRUE;
    if (client) {
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "Switching Discord SDK application ID from %llu to %llu",
                            static_cast<unsigned long long>(activeApplicationId),
                            static_cast<unsigned long long>(targetAppId));
        ++presenceGeneration;
        pendingPresenceUpdate.reset();
        presenceUpdateInFlight = false;
        client->ClearRichPresence();
        discordpp::RunCallbacks();
        client.reset();
        activeApplicationId = 0;
    }
    try {
        client = std::make_unique<discordpp::Client>();
        if (!*client) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Discord SDK client construction returned an invalid client");
            client.reset();
            return JNI_FALSE;
        }
        client->SetApplicationId(targetAppId);
        activeApplicationId = targetAppId;
        // Android's SDK 1.11 unauthenticated presence transport publishes against the
        // signed-in Discord app through UpdateRichPresence; OAuth/Client::Connect is not used.
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "Discord SDK client initialized; application ID=%llu configured",
                            static_cast<unsigned long long>(targetAppId));
        return JNI_TRUE;
    } catch (const std::exception& error) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Discord SDK initialization threw: %s", error.what());
        client.reset();
        activeApplicationId = 0;
        return JNI_FALSE;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Discord SDK initialization threw an unknown exception");
        client.reset();
        activeApplicationId = 0;
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_top_bridgeapi_ytmusicpresence_DiscordBridge_nativePump(JNIEnv*, jobject) {
    if (client) discordpp::RunCallbacks();
}

extern "C" JNIEXPORT void JNICALL
Java_top_bridgeapi_ytmusicpresence_DiscordBridge_nativePublish(
    JNIEnv* env, jobject, jstring appName, jstring smallImageAssetId,
    jstring title, jstring artist, jstring album, jstring artworkUrl,
    jlong startMs, jlong endMs) {
    if (!client) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Rich Presence update rejected: SDK client is not initialized");
        return;
    }
    const char* appNameChars = env->GetStringUTFChars(appName, nullptr);
    const char* smallImageChars = env->GetStringUTFChars(smallImageAssetId, nullptr);
    const char* titleChars = env->GetStringUTFChars(title, nullptr);
    const char* artistChars = env->GetStringUTFChars(artist, nullptr);
    const char* albumChars = env->GetStringUTFChars(album, nullptr);
    const char* artworkChars = env->GetStringUTFChars(artworkUrl, nullptr);
    const std::string appNameValue = cleanPresenceText(appNameChars);
    const std::string resolvedAppName = appNameValue.empty() ? "YouTube Music" : appNameValue;
    const std::string smallImageValue = (smallImageChars && *smallImageChars) ? std::string(smallImageChars) : std::string(kDefaultPlayBadgeAssetId);
    const std::string titleValue = cleanPresenceText(titleChars);
    std::string artistValue = cleanPresenceText(artistChars);
    discordpp::Activity activity;
    activity.SetName(resolvedAppName);
    activity.SetType(discordpp::ActivityTypes::Listening);
    activity.SetStatusDisplayType(discordpp::StatusDisplayTypes::Details);
    if (!titleValue.empty()) activity.SetDetails(titleValue);
    if (!artistValue.empty()) {
        if (hasByPrefix(artistValue)) {
            artistValue[0] = 'B';
            artistValue[1] = 'y';
        } else {
            artistValue = "By " + artistValue;
        }
        activity.SetState(artistValue);
    }
    discordpp::ActivityAssets assets;
    assets.SetSmallImage(smallImageValue);
    assets.SetSmallText(kPlayBadgeHoverText);
    const std::string imageValue = artworkChars ? artworkChars : "";
    if (imageValue.rfind("https://", 0) == 0 && imageValue.size() <= 300) {
        assets.SetLargeImage(imageValue);
        const std::string albumValue = cleanPresenceText(albumChars);
        if (albumValue.size() >= 2 && albumValue.size() <= 128) {
            assets.SetLargeText(albumValue);
        }
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "Rich Presence large image set from validated HTTPS image URL");
    } else if (!imageValue.empty()) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "Ignoring unsupported Discord image value: expected HTTPS URL of at most 300 characters");
    } else {
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "No Discord large image URL supplied; Discord may show the application icon with the play badge");
    }
    activity.SetAssets(std::move(assets));
    // This publisher is called only for active playback. Paused/buffering states clear the
    // whole activity from PresenceService; do not send a timestamp-only partial update.
    activity.SetTimestamps(std::nullopt);
    if (startMs > 0) {
        discordpp::ActivityTimestamps timestamps;
        timestamps.SetStart(static_cast<uint64_t>(startMs));
        if (endMs > startMs) timestamps.SetEnd(static_cast<uint64_t>(endMs));
        activity.SetTimestamps(timestamps);
    }
    __android_log_print(ANDROID_LOG_INFO, kLogTag,
                        "Submitting complete Listening activity: name=%s appId=%llu startMs=%lld endMs=%lld timestamps=%s",
                        resolvedAppName.c_str(),
                        static_cast<unsigned long long>(activeApplicationId),
                        static_cast<long long>(startMs), static_cast<long long>(endMs),
                        startMs > 0 ? "set" : "explicitly cleared");
    dispatchPresenceUpdate(std::move(activity), presenceGeneration);
    if (appNameChars) env->ReleaseStringUTFChars(appName, appNameChars);
    if (smallImageChars) env->ReleaseStringUTFChars(smallImageAssetId, smallImageChars);
    if (titleChars) env->ReleaseStringUTFChars(title, titleChars);
    if (artistChars) env->ReleaseStringUTFChars(artist, artistChars);
    if (albumChars) env->ReleaseStringUTFChars(album, albumChars);
    if (artworkChars) env->ReleaseStringUTFChars(artworkUrl, artworkChars);
}

extern "C" JNIEXPORT void JNICALL
Java_top_bridgeapi_ytmusicpresence_DiscordBridge_nativeClear(JNIEnv*, jobject) {
    if (client) {
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "Clearing Discord Rich Presence");
        ++presenceGeneration;
        pendingPresenceUpdate.reset();
        if (presenceUpdateInFlight) {
            pendingPresenceUpdate = PendingPresenceUpdate{std::nullopt, presenceGeneration, true};
        } else {
            client->ClearRichPresence();
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_top_bridgeapi_ytmusicpresence_DiscordBridge_nativeStop(JNIEnv*, jobject) {
    if (client) {
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "Stopping Discord SDK client and clearing presence");
        ++presenceGeneration;
        pendingPresenceUpdate.reset();
        presenceUpdateInFlight = false;
        client->ClearRichPresence();
        client.reset();
        activeApplicationId = 0;
    }
}
