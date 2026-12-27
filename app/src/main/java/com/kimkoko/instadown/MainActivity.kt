package com.kimkoko.instadown

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * InstaDown — 개인용 인스타그램 스토리 영상 다운로더.
 *
 *  - WebView로 instagram.com에 사용자가 직접 로그인한다(쿠키는 앱 WebView 저장소에만 남는다).
 *  - 스토리 뷰어 페이지에서 "현재 스토리 영상 저장"을 누르면 페이지의 .mp4 리소스 주소를 수집해
 *    efg 정보로 원하는 화질(1080p 우선)의 영상 + 오디오를 내려받고, 기기 안에서 합쳐 갤러리에 저장한다.
 *  - 앱이 만든 서버·계정 전송·분석/광고 SDK는 없다.
 */
class MainActivity : Activity() {

    companion object {
        private const val TAG = "InstaDown"
        private const val HOME = "https://www.instagram.com/"
    }

    private lateinit var webView: WebView
    private lateinit var urlBar: EditText
    private lateinit var saveButton: Button
    private lateinit var statusText: TextView
    private lateinit var pageProgress: ProgressBar

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        setupWebView()

        val shared = if (intent?.action == Intent.ACTION_SEND) intent.getStringExtra(Intent.EXTRA_TEXT) else null
        val start = if (!shared.isNullOrBlank()) toUrl(shared) else HOME
        webView.loadUrl(start)
        if (!shared.isNullOrBlank()) urlBar.setText(shared.trim())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_SEND) {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!shared.isNullOrBlank()) {
                val url = toUrl(shared)
                urlBar.setText(url)
                webView.loadUrl(url)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        try {
            executor.shutdownNow()
        } catch (_: Throwable) {
        }
        try {
            webView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.WHITE)

        // 상단: 주소/사용자명 입력 + 열기
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.setPadding(dp(8), dp(6), dp(8), dp(6))
        top.setBackgroundColor(0xFFF2F2F5.toInt())

        urlBar = EditText(this)
        urlBar.hint = "인스타 주소 또는 사용자명"
        urlBar.setSingleLine(true)
        urlBar.imeOptions = EditorInfo.IME_ACTION_GO
        urlBar.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        urlBar.textSize = 14f
        urlBar.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                openFromInput()
                true
            } else {
                false
            }
        }
        top.addView(urlBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val openBtn = Button(this)
        openBtn.text = "열기"
        openBtn.isAllCaps = false
        openBtn.setOnClickListener { openFromInput() }
        top.addView(openBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(top)

        // 페이지 로딩 진행 막대
        pageProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        pageProgress.max = 100
        pageProgress.visibility = View.GONE
        root.addView(pageProgress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        // 웹뷰
        webView = WebView(this)
        root.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 하단: 상태 + 저장 버튼
        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.VERTICAL
        bottom.setPadding(dp(10), dp(6), dp(10), dp(8))
        bottom.setBackgroundColor(0xFFF2F2F5.toInt())

        statusText = TextView(this)
        statusText.textSize = 12f
        statusText.setTextColor(0xFF555555.toInt())
        statusText.maxLines = 3
        statusText.text = "인스타 로그인 후 스토리를 연 다음, 영상이 재생되면 아래 버튼을 누르세요."
        bottom.addView(statusText)

        saveButton = Button(this)
        saveButton.text = "현재 스토리 영상 저장"
        saveButton.isAllCaps = false
        saveButton.textSize = 16f
        saveButton.setOnClickListener { onSaveClicked() }
        bottom.addView(saveButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(bottom)
        setContentView(root)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.loadsImagesAutomatically = true
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportMultipleWindows(false)
        s.mediaPlaybackRequiresUserGesture = false
        s.cacheMode = WebSettings.LOAD_DEFAULT

        // 쿠키: 앱 안의 WebView 저장소에만 보관한다(로그인 세션 유지용).
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.setBackgroundColor(Color.WHITE)

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress >= 100) {
                    pageProgress.visibility = View.GONE
                } else {
                    pageProgress.visibility = View.VISIBLE
                    pageProgress.progress = newProgress
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                // 앱 딥링크로 넘어가면 WebView가 빈 화면이 되므로 막는다.
                if (u.startsWith("intent:") || u.startsWith("market:") ||
                    u.startsWith("instagram:") || u.startsWith("fb:") ||
                    u.startsWith("whatsapp:") || u.startsWith("tel:") ||
                    u.startsWith("mailto:")
                ) {
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url != null && urlBar.findFocus() == null) urlBar.setText(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && urlBar.findFocus() == null) urlBar.setText(url)
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun openFromInput() {
        val raw = urlBar.text.toString().trim()
        hideKeyboard()
        urlBar.clearFocus()
        webView.loadUrl(toUrl(raw))
    }

    /** 입력값을 인스타그램 주소로 바꾼다. 사용자명만 넣으면 프로필로 간다. */
    private fun toUrl(rawIn: String): String {
        val raw = rawIn.trim()
        if (raw.isEmpty()) return HOME
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        val found = Regex("https?://[^\\s]+").find(raw)
        if (found != null) return found.value
        if (raw.contains("instagram.com")) return "https://" + raw.trimStart('/')
        val name = raw.removePrefix("@").trim().trim('/')
        if (name.isNotEmpty() && Regex("^[A-Za-z0-9._]+$").matches(name)) {
            return "https://www.instagram.com/$name/"
        }
        return HOME
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(urlBar.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun onSaveClicked() {
        if (busy) return
        val pageUrl = webView.url ?: ""
        if (!pageUrl.contains("instagram.com")) {
            Toast.makeText(this, "인스타그램 페이지를 먼저 여세요.", Toast.LENGTH_SHORT).show()
            return
        }
        busy = true
        setStatus("페이지에서 영상 주소 찾는 중…")
        webView.evaluateJavascript(StoryCollector.JS_COLLECT) { raw ->
            val candidates = try {
                StoryCollector.buildCandidates(raw)
            } catch (t: Throwable) {
                Log.w(TAG, "collect parse error", t)
                emptyList()
            }
            if (candidates.isEmpty()) {
                busy = false
                setStatus("영상을 찾지 못했습니다. 스토리를 연 뒤 영상이 재생되기 시작하면 다시 눌러 주세요.")
                Toast.makeText(this, "현재 페이지에서 .mp4 영상 리소스를 찾지 못했습니다.", Toast.LENGTH_LONG).show()
            } else if (candidates.size == 1) {
                startDownload(candidates[0], pageUrl)
            } else {
                busy = false
                showPicker(candidates, pageUrl)
            }
        }
    }

    private fun showPicker(cands: List<StoryCandidate>, pageUrl: String) {
        val labels = cands.mapIndexed { i, c -> "영상 ${i + 1} · ${c.title}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("저장할 영상 선택 (최근에 불러온 순)")
            .setSingleChoiceItems(labels, 0) { dialog, which ->
                dialog.dismiss()
                startDownload(cands[which], pageUrl)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun startDownload(cand: StoryCandidate, pageUrl: String) {
        if (busy) return
        busy = true
        saveButton.isEnabled = false
        setStatus("다운로드 준비 중…")
        val username = StoryCollector.extractUsername(pageUrl)
        val appContext = applicationContext
        executor.execute {
            val workDir = File(cacheDir, "instadown_" + System.currentTimeMillis())
            workDir.mkdirs()
            try {
                val videoFile = File(workDir, "video.mp4")
                val audioFile = File(workDir, "audio.mp4")

                updateStatus("영상 다운로드 중…")
                MediaTools.download(cand.videoUrl, videoFile) { done, total ->
                    updateStatus(progressText("영상", done, total))
                }

                var hasAudio = false
                if (!cand.audioUrl.isNullOrEmpty()) {
                    try {
                        updateStatus("오디오 다운로드 중…")
                        MediaTools.download(cand.audioUrl, audioFile) { done, total ->
                            updateStatus(progressText("오디오", done, total))
                        }
                        hasAudio = true
                    } catch (t: Throwable) {
                        Log.w(TAG, "audio download failed", t)
                        hasAudio = false
                    }
                }

                val mergedFile = File(workDir, "merged.mp4")
                var merged = false
                var mergeError = ""
                if (hasAudio) {
                    updateStatus("영상·오디오 합치는 중…")
                    try {
                        MediaTools.merge(videoFile, audioFile, mergedFile)
                        merged = true
                    } catch (t: Throwable) {
                        Log.w(TAG, "merge failed", t)
                        mergeError = t.message ?: t.javaClass.simpleName
                        merged = false
                    }
                }

                val finalFile = if (merged) mergedFile else videoFile
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val safeUser = username.replace(Regex("[^A-Za-z0-9._-]"), "_").take(30).ifEmpty { "story" }
                val fileName = "InstaDown_${safeUser}_${stamp}.mp4"

                updateStatus("갤러리에 저장 중…")
                val savedTo = MediaTools.saveToGallery(appContext, finalFile, fileName)
                val sizeMb = String.format(Locale.US, "%.1f", finalFile.length() / 1048576.0)

                val note = when {
                    merged -> "저장 완료 · ${sizeMb}MB · $savedTo"
                    hasAudio -> "오디오 합치기 실패($mergeError) — 영상만 저장 · ${sizeMb}MB · $savedTo"
                    else -> "저장 완료(오디오 트랙 없음) · ${sizeMb}MB · $savedTo"
                }
                finishJob(note)
                workDir.deleteRecursively()
            } catch (t: Throwable) {
                Log.w(TAG, "download failed", t)
                workDir.deleteRecursively()
                val msg = t.message ?: t.javaClass.simpleName
                finishJob("실패: $msg")
            }
        }
    }

    private fun progressText(label: String, done: Long, total: Long): String {
        val doneMb = String.format(Locale.US, "%.1f", done / 1048576.0)
        if (total > 0) {
            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
            val totalMb = String.format(Locale.US, "%.1f", total / 1048576.0)
            return "$label 다운로드 중… $pct% ($doneMb / $totalMb MB)"
        }
        return "$label 다운로드 중… $doneMb MB"
    }

    private fun setStatus(s: String) {
        runOnUiThread {
            statusText.text = s
        }
        Log.d(TAG, s)
    }

    private fun updateStatus(s: String) {
        runOnUiThread {
            statusText.text = s
        }
    }

    private fun finishJob(msg: String) {
        runOnUiThread {
            busy = false
            saveButton.isEnabled = true
            statusText.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }
}
