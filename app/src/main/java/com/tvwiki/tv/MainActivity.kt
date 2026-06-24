package com.tvwiki.tv

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var statusBar: View
    private lateinit var statusText: TextView

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private var currentDomain = DEFAULT_DOMAIN

    // 전체화면 동영상 처리용
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    companion object {
        private const val PREFS = "tvwiki_prefs"
        private const val KEY_DOMAIN = "domain_number"
        private const val DEFAULT_DOMAIN = 32

        // 사이트 주소 규칙: https://tvwiki<번호>.net/
        private const val HOST_PREFIX = "tvwiki"
        private const val HOST_SUFFIX = ".net"

        // 자동 탐색 범위
        private const val PROBE_UP = 15    // 현재 번호 위로 몇 개까지 검사할지
        private const val PROBE_DOWN = 2   // 현재 번호 아래로 몇 개까지 검사할지
        private const val PROBE_TIMEOUT_MS = 2500
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        root = findViewById(R.id.root)
        webView = findViewById(R.id.webview)
        statusBar = findViewById(R.id.statusBar)
        statusText = findViewById(R.id.statusText)

        currentDomain = prefs.getInt(KEY_DOMAIN, DEFAULT_DOMAIN)

        setupWebView()
        autoConnect()
    }

    private fun urlFor(n: Int) = "https://$HOST_PREFIX$n$HOST_SUFFIX/"

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.setSupportMultipleWindows(false)
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        webView.isFocusable = true
        webView.isFocusableInTouchMode = true

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // 모든 링크를 앱 안에서 열기
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                hideStatus()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    showStatus("연결에 실패했어요.\n리모컨 메뉴 버튼을 눌러 다른 번호를 선택하세요.")
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                webView.visibility = View.GONE
                root.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }

            override fun onHideCustomView() {
                hideCustomView()
            }
        }
    }

    private fun hideCustomView() {
        val cv = customView ?: return
        root.removeView(cv)
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------------
    // 접속 / 자동 탐색
    // ---------------------------------------------------------------------

    private fun autoConnect() {
        showStatus("살아있는 주소를 찾는 중…\n(tvwiki$currentDomain.net 부터 검사)")
        lifecycleScope.launch {
            val live = findLiveDomain(currentDomain)
            val target = live ?: currentDomain
            currentDomain = target
            saveDomain(target)
            if (live == null) {
                showStatus("자동으로 찾지 못했어요.\ntvwiki$target.net 로 접속을 시도합니다.")
            }
            loadDomain(target)
        }
    }

    private suspend fun findLiveDomain(start: Int): Int? = withContext(Dispatchers.IO) {
        val candidates = ArrayList<Int>()
        // 현재 번호 먼저 → 위로 → 아래로 (새 주소는 보통 번호가 올라감)
        candidates.add(start)
        for (i in 1..PROBE_UP) candidates.add(start + i)
        for (i in 1..PROBE_DOWN) {
            val n = start - i
            if (n > 0) candidates.add(n)
        }
        for (n in candidates) {
            if (probe(n)) return@withContext n
        }
        null
    }

    /** 해당 번호의 사이트가 살아있는지 확인. 차단/접속불가면 false. */
    private fun probe(n: Int): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlFor(n))
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = PROBE_TIMEOUT_MS
                readTimeout = PROBE_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android TV)")
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            val finalHost = conn.url?.host ?: ""
            // 차단 페이지로 리다이렉트되면 호스트가 tvwiki 가 아니게 됨 → 제외
            code in 200..399 && finalHost.contains(HOST_PREFIX, ignoreCase = true)
        } catch (e: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun loadDomain(n: Int) {
        showStatus("tvwiki$n.net 접속 중…")
        webView.loadUrl(urlFor(n))
    }

    private fun saveDomain(n: Int) {
        prefs.edit().putInt(KEY_DOMAIN, n).apply()
    }

    // ---------------------------------------------------------------------
    // 주소 선택 메뉴
    // ---------------------------------------------------------------------

    private fun showDomainMenu() {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        labels.add("🔄 자동으로 살아있는 주소 찾기")
        actions.add { autoConnect() }

        val from = maxOf(1, currentDomain - 3)
        val to = currentDomain + 20
        for (n in from..to) {
            val mark = if (n == currentDomain) "   ✓ 현재" else ""
            labels.add("tvwiki$n.net$mark")
            actions.add {
                currentDomain = n
                saveDomain(n)
                loadDomain(n)
            }
        }

        labels.add("⌨ 직접 번호 입력…")
        actions.add { showNumberInput() }

        AlertDialog.Builder(this)
            .setTitle("티비위키 주소 선택")
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun showNumberInput() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "예: 35"
            setText(currentDomain.toString())
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("도메인 번호 입력")
            .setMessage("tvwiki[번호].net 형태로 접속합니다.")
            .setView(input)
            .setPositiveButton("접속") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                if (n != null && n > 0) {
                    currentDomain = n
                    saveDomain(n)
                    loadDomain(n)
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ---------------------------------------------------------------------
    // 리모컨 키 처리
    // ---------------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_GUIDE,
            KeyEvent.KEYCODE_BUTTON_Y -> {
                showDomainMenu()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 1) 전체화면 동영상이면 먼저 닫기
        if (customView != null) {
            hideCustomView()
            return
        }
        // 2) 웹 이전 페이지가 있으면 뒤로
        if (webView.canGoBack()) {
            webView.goBack()
            return
        }
        // 3) 종료 확인
        AlertDialog.Builder(this)
            .setTitle("티비위키 종료")
            .setMessage("앱을 종료할까요?")
            .setPositiveButton("종료") { _, _ -> super.onBackPressed() }
            .setNegativeButton("취소", null)
            .show()
    }

    // ---------------------------------------------------------------------
    // 상태 표시 / 수명주기
    // ---------------------------------------------------------------------

    private fun showStatus(msg: String) {
        runOnUiThread {
            statusText.text = msg
            statusBar.visibility = View.VISIBLE
        }
    }

    private fun hideStatus() {
        runOnUiThread { statusBar.visibility = View.GONE }
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
