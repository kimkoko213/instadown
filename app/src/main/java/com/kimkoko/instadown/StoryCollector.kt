package com.kimkoko.instadown

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.math.max

/** 저장 후보 스토리 영상 1개 (영상 트랙 + 선택적 오디오 트랙) */
data class StoryCandidate(
    val key: String,
    val title: String,
    val videoUrl: String,
    val audioUrl: String?,
    val durationSec: Int,
    val videoTag: String,
    val audioTag: String?,
    val end: Double
)

/**
 * 스토리 뷰어 페이지에서 .mp4 리소스 URL을 모으고, efg(base64url JSON) 안의
 * xpv_asset_id(영상 1개 고유 ID)와 vencode_tag(화질/오디오)로 짝을 지어 후보를 만든다.
 */
object StoryCollector {

    /**
     * WebView 안에서 실행하는 수집 스크립트. JSON 문자열로 [{url, end, src}] 를 돌려준다.
     *  - performance.getEntriesByType('resource'): 스토리 재생 중 요청된 DASH mp4 트랙들
     *  - <video> 태그: progressive mp4(릴스·게시물 등)가 직접 걸린 경우
     */
    val JS_COLLECT: String = """
(function(){
  try {
    var out = [], seen = {};
    function okHost(u){
      return /^https:\/\/([a-z0-9-]+\.)*(cdninstagram\.com|instagram\.com|fbcdn\.net)\//i.test(u);
    }
    function add(u, end, src){
      if (!u || typeof u !== 'string') return;
      if (u.indexOf('http') !== 0) return;
      if (!/\.mp4(\?|#|$)/i.test(u)) return;
      if (!okHost(u)) return;
      if (seen[u]) return;
      seen[u] = 1;
      out.push({url: u, end: Number(end) || 0, src: src || ''});
    }
    var es = [];
    try { es = performance.getEntriesByType('resource') || []; } catch (e) {}
    for (var i = 0; i < es.length; i++) {
      add(es[i].name, es[i].responseEnd || es[i].startTime || 0, es[i].initiatorType || '');
    }
    var vs = document.querySelectorAll('video');
    for (var j = 0; j < vs.length; j++) {
      var v = vs[j];
      try { add(v.currentSrc, 9e12 - j, 'video'); } catch (e) {}
      try { add(v.src, 9e12 - j, 'video'); } catch (e) {}
    }
    return JSON.stringify(out);
  } catch (e) {
    return JSON.stringify({error: String(e)});
  }
})()
""".trimIndent()

    /** evaluateJavascript 결과(JSON 문자열 리터럴)를 풀어 문자열로 만든다. */
    fun decodeJsString(raw: String): String {
        val t = raw.trim()
        if (t.startsWith("\"")) {
            return try {
                (JSONTokener(t).nextValue() as? String) ?: t
            } catch (e: Throwable) {
                t
            }
        }
        return t
    }

    /** URL의 efg 쿼리(base64url JSON)를 디코딩한다. 없거나 깨졌으면 null. */
    fun parseEfg(url: String): JSONObject? {
        val efg = try {
            Uri.parse(url).getQueryParameter("efg")
        } catch (t: Throwable) {
            null
        }
        if (efg.isNullOrEmpty()) return null
        return try {
            JSONObject(decodeBase64Url(efg))
        } catch (t: Throwable) {
            null
        }
    }

    fun decodeBase64Url(input: String): String {
        var s = input.trim().replace('-', '+').replace('_', '/')
        s = s.replace(Regex("\\s"), "")
        val pad = (4 - s.length % 4) % 4
        if (pad > 0) s += "=".repeat(pad)
        val bytes = Base64.decode(s, Base64.DEFAULT)
        return String(bytes, Charsets.UTF_8)
    }

    /**
     * URL의 bytestart/byteend 범위를 파일 전체(0 ~ 99999999)로 바꾼다.
     * CDN이 이 요청에 파일 전체를 200 OK로 내려주는 것을 확인했다.
     */
    fun fullFileUrl(url: String): String {
        if (!url.contains("bytestart=") && !url.contains("byteend=")) return url
        var out = url
        out = Regex("([?&])bytestart=[0-9]+").replace(out) { m -> m.groupValues[1] + "bytestart=0" }
        out = Regex("([?&])byteend=[0-9]+").replace(out) { m -> m.groupValues[1] + "byteend=99999999" }
        if (!out.contains("bytestart=")) {
            out = appendQuery(out, "bytestart=0")
        }
        if (!out.contains("byteend=")) {
            out = appendQuery(out, "byteend=99999999")
        }
        return out
    }

    private fun appendQuery(url: String, kv: String): String {
        return if (url.contains("?")) "$url&$kv" else "$url?$kv"
    }

    private fun isAudioTag(tag: String): Boolean = tag.lowercase().contains("audio")

    private fun videoRank(tag: String): Int {
        val t = tag.lowercase()
        return when {
            t.isEmpty() -> 0
            t.contains("2160p") || t.contains("1440p") -> 5
            t.contains("1080p") -> 4
            t.contains("720p") -> 3
            t.contains("540p") || t.contains("480p") -> 2
            t.contains("360p") || t.contains("240p") -> 1
            else -> 2
        }
    }

    private fun audioRank(tag: String): Int {
        val t = tag.lowercase()
        return when {
            t.contains("heaac") -> 3
            t.contains("aac") -> 2
            else -> 1
        }
    }

    private fun qualityLabel(tag: String): String {
        val t = tag.lowercase()
        val m = Regex("(\\d{3,4}p)").find(t)
        if (m != null) return m.value
        return when {
            t.isEmpty() -> "MP4"
            t.contains("vp9") -> "VP9"
            t.contains("avc") || t.contains("h264") -> "H.264"
            t.contains("hevc") || t.contains("h265") -> "HEVC"
            else -> "기본화질"
        }
    }

    /** 수집 결과 문자열을 파싱해 저장 후보 목록(최근 로드 순)으로 바꾼다. */
    fun buildCandidates(rawResult: String?): List<StoryCandidate> {
        if (rawResult.isNullOrBlank()) return emptyList()
        val jsonText = decodeJsString(rawResult)
        val arr = try {
            JSONArray(jsonText)
        } catch (t: Throwable) {
            return emptyList()
        }

        class Track(val tag: String, val url: String, val bitrate: Long, val durationSec: Int, val end: Double)
        class Asset(val key: String, var latestEnd: Double = 0.0, var durationSec: Int = 0) {
            val videos = ArrayList<Track>()
            val audios = ArrayList<Track>()
        }

        val assets = LinkedHashMap<String, Asset>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url", "")
            if (url.isEmpty()) continue
            val end = o.optDouble("end", 0.0)
            val efg = parseEfg(url)
            val tag = efg?.optString("vencode_tag", "")?.trim().orEmpty()
            var assetId = efg?.optString("xpv_asset_id", "")?.trim().orEmpty()
            if (assetId.equals("null", true)) assetId = ""
            if (assetId.isEmpty() && efg != null) {
                val vid = efg.optString("video_id", "").trim()
                if (vid.isNotEmpty() && !vid.equals("null", true)) assetId = "vid:$vid"
            }
            val bitrate = efg?.optLong("bitrate", 0L) ?: 0L
            val dur = efg?.optInt("duration_s", 0) ?: 0

            val isEfgTrack = efg != null && tag.isNotEmpty() && assetId.isNotEmpty()
            if (!isEfgTrack) {
                // efg 정보가 없는 일반 mp4 주소(릴스·게시물의 직접 mp4 등)는 경로 단위로 묶는다.
                val path = url.substringBefore('?')
                val key = "direct:$path"
                val a = assets.getOrPut(key) { Asset(key) }
                a.latestEnd = max(a.latestEnd, end)
                a.videos.add(Track("", url, 0L, 0, end))
                continue
            }
            val a = assets.getOrPut(assetId) { Asset(assetId) }
            a.latestEnd = max(a.latestEnd, end)
            if (dur > 0) a.durationSec = dur
            val tr = Track(tag, url, bitrate, dur, end)
            if (isAudioTag(tag)) a.audios.add(tr) else a.videos.add(tr)
        }

        val out = ArrayList<StoryCandidate>()
        for (a in assets.values) {
            if (a.videos.isEmpty()) continue
            val video = a.videos.sortedWith(
                compareByDescending<Track> { videoRank(it.tag) }
                    .thenByDescending { it.bitrate }
                    .thenByDescending { it.end }
            ).first()
            val audio = a.audios.sortedWith(
                compareByDescending<Track> { it.bitrate }
                    .thenByDescending { audioRank(it.tag) }
                    .thenByDescending { it.end }
            ).firstOrNull()
            val durSec = if (a.durationSec > 0) a.durationSec else video.durationSec
            val q = qualityLabel(video.tag)
            val title = buildString {
                if (durSec > 0) append(durSec).append("초 · ")
                append(q)
                if (audio == null && video.tag.isNotEmpty()) append(" · 무음")
            }
            out.add(
                StoryCandidate(
                    key = a.key,
                    title = title,
                    videoUrl = video.url,
                    audioUrl = audio?.url,
                    durationSec = durSec,
                    videoTag = video.tag,
                    audioTag = audio?.tag,
                    end = a.latestEnd
                )
            )
        }
        out.sortWith(compareByDescending<StoryCandidate> { it.end }.thenBy { it.key })
        return if (out.size > 12) ArrayList(out.subList(0, 12)) else out
    }

    /** 스토리 URL에서 사용자명 추출 */
    fun extractUsername(pageUrl: String): String {
        val m = Regex("/stories/([^/?#]+)").find(pageUrl)
        if (m != null) return m.groupValues[1]
        if (pageUrl.contains("/reel")) return "reel"
        if (pageUrl.contains("/p/")) return "post"
        return "ig"
    }
}
