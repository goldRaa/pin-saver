package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/** Що вдалося дізнатися про пін. */
sealed interface PinMedia {
    data class Video(
        val pinId: String,
        val title: String,
        val url: String,
        val hls: Boolean,
        val width: Int?,
        val height: Int?,
    ) : PinMedia

    data object NotVideo : PinMedia
}

/**
 * Fetches pin metadata through Pinterest's internal web endpoint `PinResource/get/`.
 * The endpoint is undocumented and may change without notice.
 */
class PinApi(
    private val client: OkHttpClient,
    private val baseUrl: String = "https://www.pinterest.com",
) {

    fun fetch(pinId: String, quality: Quality = Quality.BEST): PinMedia {
        val options = JSONObject()
            .put("options", JSONObject()
                .put("field_set_key", "unauth_react_main_pin")
                .put("id", pinId))
        val data = URLEncoder.encode(options.toString(), "UTF-8")
        val request = Request.Builder()
            .url("$baseUrl/resource/PinResource/get/?data=$data")
            .header("User-Agent", USER_AGENT)
            .header("X-Pinterest-PWS-Handler", "www/[username].js")
            .header("Accept", "application/json")
            .build()

        val body = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Pinterest HTTP ${response.code}")
            response.body?.string() ?: throw IOException("Pinterest: порожня відповідь")
        }

        val root = JSONObject(body)
        val resource = root.optJSONObject("resource_response")
            ?: throw IOException("Pinterest: немає resource_response")
        val pin = resource.optJSONObject("data")
            ?: throw IOException(
                "Pinterest: пін недоступний" + resource.optString("error").orEmpty().let {
                    if (it.isBlank()) "" else " ($it)"
                },
            )

        val title = firstNonBlank(
            pin.optString("title"),
            pin.optString("grid_title"),
            pin.optString("seo_title"),
        )

        val formats = collectVideoLists(pin)
            .flatMap { list -> list.keys().asSequence().map { list.getJSONObject(it) } }
        if (formats.isEmpty()) return PinMedia.NotVideo

        val progressive = formats.filter { !isHls(it.optString("url")) }
        val cap = quality.capDimension
        val eligible = if (cap == 0) progressive else progressive.filter {
            val width = it.optInt("width", 0)
            val height = it.optInt("height", 0)
            val qualityDimension = minOf(width, height)
            qualityDimension in 1..cap
        }
        val selectedProgressive = eligible.maxByOrNull {
            minOf(it.optInt("width", 0), it.optInt("height", 0))
        }

        // If no progressive file satisfies the requested cap, prefer HLS because
        // its master playlist can select a compliant rendition.
        if (selectedProgressive != null) {
            return PinMedia.Video(
                pinId, title, selectedProgressive.getString("url"), hls = false,
                width = selectedProgressive.optInt("width", 0).takeIf { it > 0 },
                height = selectedProgressive.optInt("height", 0).takeIf { it > 0 },
            )
        }

        val hls = formats.firstOrNull { isHls(it.optString("url")) }
        if (hls != null) {
            return PinMedia.Video(pinId, title, hls.getString("url"), hls = true, width = null, height = null)
        }
        if (progressive.isNotEmpty()) {
            throw IOException("Pinterest: немає progressive-відео в межах ${cap}p і HLS-версії")
        }
        throw IOException("Pinterest: не знайдено підтримуваний відеоформат")
    }

    /** `videos.video_list` піна і кожен блок у `story_pin_data` (їх може бути кілька). */
    private fun collectVideoLists(pin: JSONObject): List<JSONObject> {
        val lists = mutableListOf<JSONObject>()
        pin.optJSONObject("videos")?.optJSONObject("video_list")?.let(lists::add)
        val pages = pin.optJSONObject("story_pin_data")?.optJSONArray("pages") ?: JSONArray()
        for (p in 0 until pages.length()) {
            val blocks = pages.getJSONObject(p).optJSONArray("blocks") ?: continue
            for (b in 0 until blocks.length()) {
                blocks.getJSONObject(b).optJSONObject("video")
                    ?.optJSONObject("video_list")?.let(lists::add)
            }
        }
        return lists
    }

    private fun isHls(url: String): Boolean = url.contains(".m3u8")

    private fun firstNonBlank(vararg values: String): String = values.firstOrNull { it.isNotBlank() } ?: ""

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0 Safari/537.36"
    }
}
