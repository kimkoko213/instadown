package com.kimkoko.instadown

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

/**
 * CDN에서 트랙 mp4를 내려받고, MediaExtractor + MediaMuxer로 영상·오디오를 하나의 mp4로 합쳐
 * 갤러리(Movies/InstaDown)에 저장한다. 모든 처리는 기기 안에서만 한다.
 */
object MediaTools {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    /**
     * url을 dest로 내려받는다. bytestart/byteend를 전체 범위로 바꾼 주소를 먼저 시도하고,
     * 실패하면 원래 주소를 시도한다. (일시적 403 대비 짧은 대기 후 1회 재시도)
     */
    fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit) {
        if (dest.exists()) dest.delete()
        val full = StoryCollector.fullFileUrl(url)
        val variants = ArrayList<String>()
        variants.add(full)
        if (full != url) variants.add(url)

        var lastErr: Throwable? = null
        for (u in variants) {
            for (attempt in 0 until 2) {
                try {
                    tryOnce(u, dest, onProgress)
                    return
                } catch (t: Throwable) {
                    lastErr = t
                    if (dest.exists()) dest.delete()
                    if (attempt == 0) {
                        try {
                            Thread.sleep(1200)
                        } catch (_: InterruptedException) {
                        }
                    }
                }
            }
        }
        val msg = lastErr?.message ?: lastErr?.javaClass?.simpleName ?: "알 수 없는 오류"
        throw IOException("다운로드 실패: $msg")
    }

    private fun tryOnce(url: String, dest: File, onProgress: (Long, Long) -> Unit) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 60000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Referer", "https://www.instagram.com/")
                setRequestProperty("Accept-Encoding", "identity")
            }
            val code = conn.responseCode
            if (code != 200) {
                throw IOException("HTTP $code")
            }
            val total = conn.contentLengthLong
            var done = 0L
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport >= 256 * 1024) {
                            lastReport = done
                            onProgress(done, total)
                        }
                    }
                }
            }
            onProgress(done, total)
            if (done < 1024) throw IOException("받은 데이터가 너무 작음 ($done bytes)")
            if (total > 0 && done < total) throw IOException("다운로드가 덜 됨 ($done / $total)")
            if (!looksLikeMp4(dest)) throw IOException("MP4 파일이 아님")
        } finally {
            conn?.disconnect()
        }
    }

    private fun looksLikeMp4(file: File): Boolean {
        val header = ByteArray(16)
        val n = FileInputStream(file).use { it.read(header) }
        if (n < 8) return false
        val box = String(header, 4, 4, Charsets.ISO_8859_1)
        return box == "ftyp" || box == "styp" || box == "moov" || box == "free" || box == "wide"
    }

    /**
     * 무음 영상 fMP4(vp9 등)와 오디오 fMP4(aac)를 하나의 MP4로 합친다.
     * 코덱 데이터(csd)는 MediaExtractor의 MediaFormat을 그대로 MediaMuxer.addTrack에 넘긴다.
     */
    fun merge(video: File, audio: File, out: File) {
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        var muxerRef: MediaMuxer? = null
        try {
            vEx.setDataSource(video.absolutePath)
            val vIdx = findTrack(vEx, "video/")
            if (vIdx < 0) throw IOException("영상 트랙을 찾지 못했습니다")
            val vFormat = vEx.getTrackFormat(vIdx)
            vEx.selectTrack(vIdx)

            aEx.setDataSource(audio.absolutePath)
            val aIdx = findTrack(aEx, "audio/")
            var aFormat: MediaFormat? = null
            if (aIdx >= 0) {
                aFormat = aEx.getTrackFormat(aIdx)
                aEx.selectTrack(aIdx)
            }

            val vBuf = ByteBuffer.allocate(4 * 1024 * 1024)
            val aBuf = ByteBuffer.allocate(1024 * 1024)
            val vInfo = MediaCodec.BufferInfo()
            val aInfo = MediaCodec.BufferInfo()

            var vHas = readSample(vEx, vBuf, vInfo)
            var aHas = aFormat != null && readSample(aEx, aBuf, aInfo)
            if (!vHas) throw IOException("영상 샘플을 읽지 못했습니다")
            if (!aHas) aFormat = null

            if (out.exists()) out.delete()
            val mx = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxerRef = mx

            if (vFormat.containsKey("rotation-degrees")) {
                val rot = try {
                    vFormat.getInteger("rotation-degrees")
                } catch (t: Throwable) {
                    0
                }
                if (rot != 0) mx.setOrientationHint(rot)
            }

            val outV = mx.addTrack(vFormat)
            val fmtA = aFormat
            val outA = if (fmtA != null) mx.addTrack(fmtA) else -1
            mx.start()

            // 두 트랙을 시간(PTS) 순으로 번갈아 쓴다.
            while (vHas || aHas) {
                if (vHas && (!aHas || vInfo.presentationTimeUs <= aInfo.presentationTimeUs)) {
                    mx.writeSampleData(outV, vBuf, vInfo)
                    vHas = readSample(vEx, vBuf, vInfo)
                } else {
                    mx.writeSampleData(outA, aBuf, aInfo)
                    aHas = readSample(aEx, aBuf, aInfo)
                }
            }

            mx.stop()
            mx.release()
            muxerRef = null

            // 결과 파일 검증: 열리고 트랙이 읽히는지 확인
            val check = MediaExtractor()
            try {
                check.setDataSource(out.absolutePath)
                if (check.trackCount < 1) throw IOException("합친 파일에 트랙이 없습니다")
                var d = 0L
                for (i in 0 until check.trackCount) {
                    try {
                        val f = check.getTrackFormat(i)
                        if (f.containsKey(MediaFormat.KEY_DURATION)) {
                            d = maxOf(d, f.getLong(MediaFormat.KEY_DURATION))
                        }
                    } catch (_: Throwable) {
                    }
                }
                if (d <= 0L) throw IOException("합친 파일 길이를 읽지 못했습니다")
            } finally {
                check.release()
            }
        } finally {
            try {
                vEx.release()
            } catch (_: Throwable) {
            }
            try {
                aEx.release()
            } catch (_: Throwable) {
            }
            try {
                muxerRef?.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun findTrack(ex: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until ex.trackCount) {
            val fmt = ex.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun readSample(ex: MediaExtractor, buf: ByteBuffer, info: MediaCodec.BufferInfo): Boolean {
        buf.clear()
        val size = ex.readSampleData(buf, 0)
        if (size < 0) return false
        info.offset = 0
        info.size = size
        info.presentationTimeUs = ex.sampleTime
        info.flags = ex.sampleFlags
        ex.advance()
        return true
    }

    /**
     * 완성된 mp4를 갤러리에 저장한다.
     * Android 10+: MediaStore.Video (Movies/InstaDown, IS_PENDING 사용)
     * 그 이전 또는 MediaStore 실패 시: 앱 전용 외부 저장소(.../files/downloads)
     */
    fun saveToGallery(context: Context, src: File, displayName: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val resolver = context.contentResolver
                val values = ContentValues()
                values.put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/InstaDown")
                values.put(MediaStore.Video.Media.IS_PENDING, 1)
                val uri: Uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("MediaStore insert 실패")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(src).use { input -> input.copyTo(out, 64 * 1024) }
                    } ?: throw IOException("출력 스트림을 열지 못했습니다")
                    val done = ContentValues()
                    done.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, done, null, null)
                    return "Movies/InstaDown/$displayName"
                } catch (t: Throwable) {
                    try {
                        resolver.delete(uri, null, null)
                    } catch (_: Throwable) {
                    }
                    throw t
                }
            } catch (t: Throwable) {
                // 아래 앱 전용 폴더로 대체 저장
            }
        }
        val base = context.getExternalFilesDir("downloads") ?: File(context.filesDir, "downloads")
        if (!base.exists()) base.mkdirs()
        val target = File(base, displayName)
        FileInputStream(src).use { input ->
            FileOutputStream(target).use { out -> input.copyTo(out, 64 * 1024) }
        }
        return target.absolutePath
    }
}
