package com.antigravity.multitube

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Custom WebView that:
 * 1. Assigns an isolated WebView profile via androidx.webkit Multi-Profile API when supported.
 * 2. Keeps reporting VISIBLE to Chromium when background keep-alive is enabled so playback
 *    does not pause automatically when switching apps or locking the screen.
 * 3. Requests parent ScrollView not to steal touch gestures so inner scrolling & chat work smoothly.
 * 4. Enforces honest per-instance muting via capture-phase media listeners and MutationObserver
 *    so muted slots do not leak sound on dynamic player resets.
 * 5. Handles renderer OOM/crashes gracefully via onRenderProcessGone and logs local errors to AppDiagnostics.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class KeepAliveWebView(
    context: Context,
    val profileName: String,
    @Volatile var keepAliveEnabled: Boolean,
    @Volatile var isInstanceMuted: Boolean,
    private val onUrlChanged: (String) -> Unit,
    private val onLoadingChanged: (Boolean) -> Unit,
    private val onHistoryChanged: (Boolean) -> Unit,
    private val onRendererGone: (Boolean) -> Unit
) : WebView(context) {

    val isProfileIsolated: Boolean

    init {
        isProfileIsolated = tryApplyProfile(profileName)
        configureSettings()
        configureClients()
    }

    private fun tryApplyProfile(name: String): Boolean {
        return try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                WebViewCompat.setProfile(this, name)
                val profile = ProfileStore.getInstance().getOrCreateProfile(name)
                profile.cookieManager.setAcceptCookie(true)
                profile.cookieManager.setAcceptThirdPartyCookies(this, true)
                true
            } else {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                false
            }
        } catch (e: Exception) {
            AppDiagnostics.log(profileName, "Profile init failed: ${e.message}")
            false
        }
    }

    private fun configureSettings() {
        setBackgroundColor(0xFF0F1117.toInt())
        isVerticalScrollBarEnabled = true
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_ALWAYS
        isFocusable = true
        isFocusableInTouchMode = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowContentAccess = true
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
    }

    private fun configureClients() {
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return true
                return scheme != "http" && scheme != "https"
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                onLoadingChanged(true)
                if (!url.isNullOrBlank()) {
                    onUrlChanged(url)
                }
                onHistoryChanged(view?.canGoBack() == true)
                injectPlaybackHelper()
                applyMuteState(isInstanceMuted)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                onLoadingChanged(false)
                if (!url.isNullOrBlank()) {
                    onUrlChanged(url)
                }
                onHistoryChanged(view?.canGoBack() == true)
                injectPlaybackHelper()
                applyMuteState(isInstanceMuted)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank()) {
                    onUrlChanged(url)
                }
                onHistoryChanged(view?.canGoBack() == true)
                applyMuteState(isInstanceMuted)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString() ?: "Unknown error"
                    AppDiagnostics.log(profileName, "Load error: $desc")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: android.webkit.WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: 0
                    if (code >= 400) {
                        AppDiagnostics.log(profileName, "HTTP $code: ${request.url}")
                    }
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    detail?.didCrash() == true
                } else {
                    false
                }
                AppDiagnostics.log(
                    profileName,
                    if (didCrash) "Renderer crashed" else "Renderer killed (low memory)"
                )
                onRendererGone(didCrash)
                return true
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap? {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val msg = consoleMessage.message()?.take(180) ?: ""
                    if (msg.isNotBlank()) {
                        AppDiagnostics.log(profileName, "JS error: $msg")
                    }
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepAliveEnabled && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        if (keepAliveEnabled && visibility != View.VISIBLE) {
            super.onVisibilityChanged(changedView, View.VISIBLE)
        } else {
            super.onVisibilityChanged(changedView, visibility)
        }
    }

    fun applyKeepAliveState(enabled: Boolean) {
        keepAliveEnabled = enabled
        injectPlaybackHelper()
        evaluateJavascript(
            "window.__mtKeepAlive = ${if (enabled) "true" else "false"};",
            null
        )
    }

    fun applyMuteState(muted: Boolean) {
        isInstanceMuted = muted
        val js = """
            (function() {
                window.__mtMuted = ${if (muted) "true" else "false"};
                var list = document.querySelectorAll('video, audio');
                for (var i = 0; i < list.length; i++) {
                    try {
                        list[i].muted = window.__mtMuted;
                        list[i].volume = window.__mtMuted ? 0 : 1;
                    } catch (e) {}
                }
            })();
        """.trimIndent()
        evaluateJavascript(js, null)
    }

    fun pauseMedia() {
        evaluateJavascript(
            """
            (function() {
                var list = document.querySelectorAll('video, audio');
                for (var i = 0; i < list.length; i++) {
                    try { list[i].pause(); } catch (e) {}
                }
            })();
            """.trimIndent(),
            null
        )
    }

    fun playMedia() {
        evaluateJavascript(
            """
            (function() {
                var list = document.querySelectorAll('video, audio');
                for (var i = 0; i < list.length; i++) {
                    try {
                        if (window.__mtMuted) {
                            list[i].muted = true;
                            list[i].volume = 0;
                        }
                        var p = list[i].play();
                        if (p && p.catch) p.catch(function(){});
                    } catch (e) {}
                }
            })();
            """.trimIndent(),
            null
        )
    }

    fun loadSafeUrl(rawUrl: String) {
        val normalized = normalizeUrl(rawUrl)
        loadUrl(normalized)
    }

    private fun injectPlaybackHelper() {
        val mutedFlag = if (isInstanceMuted) "true" else "false"
        val keepAliveFlag = if (keepAliveEnabled) "true" else "false"
        val js = """
            (function() {
                window.__mtMuted = $mutedFlag;
                window.__mtKeepAlive = $keepAliveFlag;

                if (!window.__mtHelperInstalled) {
                    window.__mtHelperInstalled = true;

                    // Keep visibilityState visible while background keep-alive is enabled
                    try {
                        Object.defineProperty(document, 'hidden', {
                            configurable: true,
                            get: function() { return false; }
                        });
                        Object.defineProperty(document, 'visibilityState', {
                            configurable: true,
                            get: function() { return 'visible'; }
                        });
                    } catch (e) {}

                    var stopVisEvent = function(e) {
                        if (window.__mtKeepAlive) {
                            e.stopImmediatePropagation();
                        }
                    };
                    document.addEventListener('visibilitychange', stopVisEvent, true);
                    window.addEventListener('pagehide', stopVisEvent, true);

                    // Strictly enforce per-instance mute state on every media element
                    window.__mtEnforceOne = function(el) {
                        if (!el || (el.tagName !== 'VIDEO' && el.tagName !== 'AUDIO')) return;
                        try {
                            if (window.__mtMuted) {
                                if (!el.muted) el.muted = true;
                                if (el.volume !== 0) el.volume = 0;
                            }
                        } catch (e) {}
                    };
                    window.__mtEnforceAll = function() {
                        var list = document.querySelectorAll('video, audio');
                        for (var i = 0; i < list.length; i++) {
                            window.__mtEnforceOne(list[i]);
                        }
                    };

                    ['play', 'playing', 'loadedmetadata', 'volumechange'].forEach(function(evt) {
                        document.addEventListener(evt, function(e) {
                            if (window.__mtMuted) window.__mtEnforceOne(e.target);
                        }, true);
                    });
                }

                if (window.__mtEnforceAll) {
                    window.__mtEnforceAll();
                }

                // Only mark observer installed once documentElement exists
                if (!window.__mtObserverInstalled && document.documentElement) {
                    window.__mtObserverInstalled = true;
                    var obs = new MutationObserver(function() {
                        if (window.__mtMuted && window.__mtEnforceAll) {
                            window.__mtEnforceAll();
                        }
                    });
                    obs.observe(document.documentElement, {
                        childList: true,
                        subtree: true,
                        attributes: true,
                        attributeFilter: ['muted']
                    });
                }
            })();
        """.trimIndent()
        evaluateJavascript(js, null)
    }

    companion object {
        fun normalizeUrl(input: String): String {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return InstanceConfig.DEFAULT_YOUTUBE_URL
            val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
            val uri = Uri.parse(withScheme)
            if (uri.host.isNullOrBlank()) return InstanceConfig.DEFAULT_YOUTUBE_URL
            return if (withScheme.startsWith("http://", ignoreCase = true)) {
                uri.buildUpon().scheme("https").build().toString()
            } else {
                withScheme
            }
        }
    }
}
