package com.boz.platformdetector.extraction.youtube

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Only the two unauthenticated native clients supported by this extractor. Order is configurable. */
enum class YoutubeClient { VISIONOS, ANDROID_VR }

/** Protocol data, verified against yt-dlp INNERTUBE_CLIENTS and live requests on 2026-10-18. */
internal data class ClientProfile(
    val name: YoutubeClient,
    val numericId: Int,
    val version: String,
    val userAgent: String,
    val deviceMake: String,
    val deviceModel: String,
    val osName: String,
    val osVersion: String,
    val androidSdk: Int? = null,
    val needsJsPlayer: Boolean = false,
    val needsPlayerPoToken: Boolean = false,
    val needsMediaPoToken: Boolean = false,
    val supportsCookies: Boolean = false,
)

internal val clientProfiles = mapOf(
    YoutubeClient.VISIONOS to ClientProfile(
        YoutubeClient.VISIONOS, 101, "1.02",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        "Apple", "RealityDevice17,1", "visionOS", "26.5.23O471",
    ),
    YoutubeClient.ANDROID_VR to ClientProfile(
        YoutubeClient.ANDROID_VR, 28, "1.65.10",
        "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        "Oculus", "Quest 3", "Android", "12L", androidSdk = 32, needsMediaPoToken = true,
    ),
)

internal fun clientContext(profile: ClientProfile, visitor: String?): JsonObject = buildJsonObject {
    put("clientName", profile.name.name)
    put("clientVersion", profile.version)
    put("userAgent", profile.userAgent)
    put("deviceMake", profile.deviceMake)
    put("deviceModel", profile.deviceModel)
    put("osName", profile.osName)
    put("osVersion", profile.osVersion)
    profile.androidSdk?.let { put("androidSdkVersion", it) }
    put("hl", "en")
    visitor?.let { put("visitorData", it) }
}

internal fun playerRequest(
    profile: ClientProfile,
    visitor: String? = null,
    videoId: String? = null,
): Request {
    val endpoint = if (videoId == null) "visitor_id" else "player"
    val body = buildJsonObject {
        put("context", buildJsonObject { put("client", clientContext(profile, visitor)) })
        videoId?.let { put("videoId", it) }
    }
    return Request.Builder()
        .url("https://www.youtube.com/youtubei/v1/$endpoint?prettyPrint=false")
        .header("User-Agent", profile.userAgent)
        .header("X-YouTube-Client-Name", profile.numericId.toString())
        .header("X-YouTube-Client-Version", profile.version)
        .apply { visitor?.let { header("X-Goog-Visitor-Id", it) } }
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()
}

internal object YoutubeUrls {
    private val hosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "mobile.youtube.com",
        "music.youtube.com", "youtu.be", "www.youtu.be", "youtube-nocookie.com", "www.youtube-nocookie.com")
    private val idPattern = Regex("[A-Za-z0-9_-]{11}")
    fun isHost(url: HttpUrl): Boolean = url.host in hosts
    fun videoId(url: HttpUrl): String? {
        if (!isHost(url) || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val path = url.pathSegments.filter { it.isNotEmpty() }
        val id = when {
            url.host == "youtu.be" || url.host == "www.youtu.be" -> path.singleOrNull()
            path == listOf("watch") -> url.queryParameterValues("v").singleOrNull()
            path.size == 2 && path.first() in setOf("shorts", "live", "embed") -> path[1]
            else -> null
        }
        return id?.takeIf(idPattern::matches)
    }

    fun webUrl(id: String): HttpUrl = "https://www.youtube.com/watch?v=$id".toHttpUrl()
}
