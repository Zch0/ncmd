package com.ncmd.downloader.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ncmd.downloader.R
import com.ncmd.downloader.databinding.ActivityLoginWebBinding
import com.ncmd.downloader.databinding.ItemSettingsTextBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 网页登录页（唯一的登录方式：Cookie）。
 *
 * 实现要点：
 * 1. WebView 使用桌面 UA 打开 music.163.com 登录页，支持扫码/手机号登录；
 * 2. 页面 RESUMED 期间每 800ms 读取一次 [CookieManager] 中 music.163.com 的 Cookie，
 *    发现非空的 `MUSIC_U` 即视为登录成功；
 * 3. 组装完整 Cookie 串（`name=value; ...`，包含 MUSIC_U / __csrf / MUSIC_A 等），
 *    通过 `setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie))` 返回；
 * 4. 也可以点击底部“手动输入 Cookie”直接提交，行为与自动获取一致。
 */
class LoginWebActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginWebBinding
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginWebBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!handled) {
                    // 用户未完成登录就返回：提示未获取到 Cookie（与需求中的 8 秒提示一致）
                    toast(getString(R.string.ui_login_failed))
                }
                finish()
            }
        })

        setupWebView()
        setupButtons()
        startCookiePolling()
        showSlowHintIfNeeded()

        binding.webview.loadUrl(LOGIN_URL)
    }

    // ---------------------------------------------------------------- WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.webview
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = false
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = DESKTOP_USER_AGENT
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        webView.webViewClient = object : WebViewClient() {
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                val target = url ?: return false
                if (target.startsWith("http://") || target.startsWith("https://")) return false
                // 非 http(s) 链接（如 tel: / mailto:）交给系统处理
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                    true
                } catch (_: ActivityNotFoundException) {
                    false
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                binding.progressWeb.visibility = View.GONE
                if (!handled) binding.tvCookieStatus.text = getString(R.string.ui_login_waiting)
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progressWeb.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
                binding.progressWeb.setProgressCompat(newProgress, true)
            }
        }
    }

    // ---------------------------------------------------------------- Cookie 轮询

    private fun startCookiePolling() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    if (!handled) {
                        val cookie = readMusicCookie()
                        if (cookie != null) {
                            deliverCookie(cookie)
                            return@repeatOnLifecycle
                        }
                    }
                    delay(COOKIE_POLL_INTERVAL_MS)
                }
            }
        }
    }

    /** 读取 music.163.com 域名下全部 Cookie，并校验 MUSIC_U 非空。 */
    private fun readMusicCookie(): String? {
        val raw = runCatching { CookieManager.getInstance().getCookie(COOKIE_URL) }.getOrNull()
            ?: return null
        val parts = raw.split(";").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val musicU = parts
            .firstOrNull { it.startsWith("MUSIC_U=") }
            ?.substringAfter("MUSIC_U=", "")
            ?.trim()
        if (musicU.isNullOrEmpty()) return null
        // 组装完整 Cookie 串：name=value; name=value; ...
        return parts.joinToString("; ")
    }

    private fun deliverCookie(cookie: String) {
        if (handled) return
        handled = true
        toast(getString(R.string.ui_login_detected))
        setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie))
        finish()
    }

    /** 进入页面 8 秒仍未检测到 Cookie 时，给用户一个更明确的提示。 */
    private fun showSlowHintIfNeeded() {
        lifecycleScope.launch {
            delay(AUTO_DETECT_TIMEOUT_MS)
            if (!handled && !isFinishing && !isDestroyed) {
                binding.tvCookieStatus.text = getString(R.string.ui_login_slow_hint)
            }
        }
    }

    // ---------------------------------------------------------------- 按钮

    private fun setupButtons() {
        binding.btnManual.setOnClickListener { showManualCookieDialog() }
        binding.btnRefresh.setOnClickListener {
            binding.progressWeb.visibility = View.VISIBLE
            binding.webview.reload()
        }
    }

    private fun showManualCookieDialog() {
        val dialogBinding = ItemSettingsTextBinding.inflate(layoutInflater)
        dialogBinding.tvTitle.visibility = View.GONE
        dialogBinding.tilInput.hint = getString(R.string.ui_login_cookie_hint)
        dialogBinding.tvHelper.visibility = View.VISIBLE
        dialogBinding.tvHelper.text = getString(R.string.ui_login_manual_message)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ui_login_manual_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.ui_action_confirm) { _, _ ->
                val input = dialogBinding.etInput.text?.toString()?.trim().orEmpty()
                if (input.isBlank()) {
                    toast(getString(R.string.ui_login_cookie_empty))
                } else {
                    deliverCookie(input)
                }
            }
            .setNegativeButton(R.string.ui_action_cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- 生命周期

    override fun onDestroy() {
        try {
            binding.webview.stopLoading()
            val parent = binding.webview.parent as? android.view.ViewGroup
            parent?.removeView(binding.webview)
            binding.webview.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** 必须为 "cookie"：MainActivity 通过该 key 读取 Cookie。 */
        const val EXTRA_COOKIE = "cookie"

        private const val LOGIN_URL = "https://music.163.com/#/login"
        private const val COOKIE_URL = "https://music.163.com"
        private const val COOKIE_POLL_INTERVAL_MS = 800L
        private const val AUTO_DETECT_TIMEOUT_MS = 8000L

        /** 桌面 UA：让网页版登录页提供扫码/手机号登录，而不是强制跳转 App。 */
        private const val DESKTOP_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
