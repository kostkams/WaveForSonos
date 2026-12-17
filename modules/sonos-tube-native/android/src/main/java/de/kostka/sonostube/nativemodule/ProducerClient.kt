package de.kostka.sonostube.nativemodule

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Fallback for videos NewPipeExtractor cannot play: YouTube's player API asked as the
 * IOS_PRODUCER client (the "YouTube Create" app). NewPipe's visionOS client gets UNPLAYABLE
 * for "made for kids" videos; this client still returns plain audio-only M4A URLs that need
 * neither signature deciphering nor a PO token. Same approach as yt-dlp's `ios_producer`.
 */
object ProducerClient {
  private const val CLIENT_NAME = "IOS_PRODUCER"
  private const val CLIENT_ID = "92"
  private const val CLIENT_VERSION = "0.147.945"
  const val USER_AGENT =
    "com.google.ios.youtubeproducer/$CLIENT_VERSION (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
  private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"

  class Unplayable(message: String) : Exception(message)

  data class AudioFormat(
    val itag: Int,
    val url: String,
    val contentLength: Long,
    val initEnd: Int,
    val indexStart: Int,
    val indexEnd: Int,
    val approxDurationMs: Long
  )

  data class Details(
    val title: String,
    val channel: String,
    val durationSec: Long,
    val live: Boolean,
    val thumbnail: String?,
    val viewCount: Long?
  )

  data class Player(val details: Details, val audio: AudioFormat?)

  /** @throws IOException on network trouble, [Unplayable] when YouTube refuses the video. */
  fun fetch(videoId: String): Player {
    val client = JSONObject()
      .put("clientName", CLIENT_NAME)
      .put("clientVersion", CLIENT_VERSION)
      .put("deviceMake", "Apple")
      .put("deviceModel", "iPhone16,2")
      .put("userAgent", USER_AGENT)
      .put("osName", "iPhone")
      .put("osVersion", "18.3.2.22D82")
      .put("hl", "de")
      .put("gl", "DE")
    val body = JSONObject()
      .put("context", JSONObject().put("client", client))
      .put("videoId", videoId)
      .put("contentCheckOk", true)
      .put("racyCheckOk", true)
    val request = Request.Builder()
      .url(PLAYER_URL)
      .header("User-Agent", USER_AGENT)
      .header("X-YouTube-Client-Name", CLIENT_ID)
      .header("X-YouTube-Client-Version", CLIENT_VERSION)
      .header("Origin", "https://www.youtube.com")
      .post(body.toString().toRequestBody("application/json".toMediaType()))
      .build()
    val text = OkHttpDownloader.get().client.newCall(request).execute().use { response ->
      if (!response.isSuccessful) throw IOException("YouTube player API responded HTTP ${response.code}")
      response.body?.string() ?: throw IOException("Empty YouTube player API response")
    }
    return parse(text)
  }

  fun parse(text: String): Player {
    val json = try {
      JSONObject(text)
    } catch (e: org.json.JSONException) {
      throw Unplayable("Unreadable player response: ${e.message}")
    }
    val playability = json.optJSONObject("playabilityStatus")
    val status = playability?.optString("status").orEmpty()
    if (!status.equals("OK", ignoreCase = true)) {
      throw Unplayable("$status: ${playability?.optString("reason").orEmpty()}")
    }
    val vd = json.optJSONObject("videoDetails") ?: JSONObject()
    val details = Details(
      title = vd.optString("title"),
      channel = vd.optString("author"),
      durationSec = vd.optString("lengthSeconds").toLongOrNull() ?: -1L,
      live = vd.optBoolean("isLive", false),
      thumbnail = pickThumbnail(vd.optJSONObject("thumbnail")?.optJSONArray("thumbnails")),
      viewCount = vd.optString("viewCount").toLongOrNull()
    )
    val formats = json.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
    return Player(details, pickAudio(formats))
  }

  /** Best AAC-in-M4A format with a direct URL: original track, no DRC, itag 140 preferred. */
  private fun pickAudio(formats: JSONArray?): AudioFormat? {
    if (formats == null) return null
    var best: JSONObject? = null
    var bestScore = -1
    for (i in 0 until formats.length()) {
      val f = formats.optJSONObject(i) ?: continue
      if (!f.optString("mimeType").startsWith("audio/mp4")) continue
      if (f.optString("url").isEmpty()) continue
      var score = 0
      val track = f.optJSONObject("audioTrack")
      if (track == null || track.optBoolean("audioIsDefault", false)) score += 1000
      if (!f.optBoolean("isDrc", false)) score += 500
      if (f.optInt("itag") == 140) score += 200
      score += (f.optInt("bitrate", 0) / 1000).coerceIn(0, 199)
      if (score > bestScore) {
        bestScore = score
        best = f
      }
    }
    val f = best ?: return null
    val init = f.optJSONObject("initRange")
    val index = f.optJSONObject("indexRange")
    return AudioFormat(
      itag = f.optInt("itag"),
      url = f.optString("url"),
      contentLength = f.optString("contentLength").toLongOrNull() ?: -1L,
      initEnd = init?.optString("end")?.toIntOrNull() ?: 0,
      indexStart = index?.optString("start")?.toIntOrNull() ?: 0,
      indexEnd = index?.optString("end")?.toIntOrNull() ?: 0,
      approxDurationMs = f.optString("approxDurationMs").toLongOrNull() ?: -1L
    )
  }

  /** Same rule as [YouTubeRepository.pickThumbnail]: the smallest one at least 320 px high. */
  private fun pickThumbnail(thumbnails: JSONArray?): String? {
    if (thumbnails == null || thumbnails.length() == 0) return null
    val all = (0 until thumbnails.length()).mapNotNull { thumbnails.optJSONObject(it) }
      .filter { it.optString("url").isNotEmpty() }
      .sortedBy { it.optInt("height") }
    if (all.isEmpty()) return null
    return (all.firstOrNull { it.optInt("height") >= 320 } ?: all.last()).optString("url")
  }
}
