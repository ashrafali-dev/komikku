package eu.kanade.tachiyomi.ui.reader.translator

import android.annotation.SuppressLint
import android.content.Context
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.setUserAgent
import tachiyomi.core.common.util.system.logcat

/**
 * Owns the chatbot WebView(s) for the reader pane.
 *
 * Lifecycle rules (the whole point of this class):
 * - The main WebView is created once per ReaderActivity and is NEVER destroyed
 *   or reloaded when the pane changes size (Closed/Half/Full only re-measure
 *   the container), when the menu toggles, or when the reader page changes.
 *   A chatbot reply keeps generating while the pane is closed, which is what
 *   makes Ahead possible.
 * - Only popup windows (Google login etc.) come and go, on a stack above the
 *   main view, mirroring Komikku's existing WebViewScreenContent window stack
 *   but with onCloseWindow handled (the existing screen only closes popups
 *   from its own UI) and without destroying the main view on renderer death.
 * - [destroy] is called exactly once, from ReaderActivity.onDestroy.
 *
 * Google-login recipe, aligned with Komikku's existing WebView code:
 * - User agent: [WebViewUtil.getInferredUserAgent] — the installed WebView's
 *   own UA with "; wv" and "Version/x" stripped, i.e. what Chrome on Android
 *   sends — applied through [setUserAgent], which also rewrites the
 *   Sec-CH-UA client hints so they do not contradict the UA. (Komikku's
 *   NetworkPreferences default UA is the same shape; the inferred one is
 *   preferred here because its Chrome version always matches the WebView.)
 * - [setDefaultSettings]: JavaScript, DOM storage, multiple windows, and
 *   third-party cookies accepted for this view.
 * - Added here: JS may open windows automatically, popups get the identical
 *   settings + UA + third-party cookies, cookies are flushed after each page
 *   load so a login survives process death.
 * This is the standard recipe; whether Google accepts the sign-in for a given
 * account/flow can only be confirmed on the phone.
 */
class ChatWebViewHolder(
    private val context: Context,
    private val onRendererGone: () -> Unit = {},
    private val onPopupChanged: (hasPopup: Boolean) -> Unit = {},
) {
    /** The single view handed to Compose AndroidView; children swap inside. */
    val container: FrameLayout = FrameLayout(context)

    private val windowStack = ArrayDeque<WebView>()

    val mainWebView: WebView get() = windowStack.first()
    val currentWebView: WebView get() = windowStack.last()
    val hasPopup: Boolean get() = windowStack.size > 1

    init {
        val main = createWebView()
        windowStack.addLast(main)
        container.addView(main, matchParent())
    }

    fun load(url: String) {
        if (mainWebView.url != url) {
            mainWebView.loadUrl(url)
        }
    }

    /** Back inside the pane: close a popup first, else WebView history. */
    fun goBack(): Boolean {
        if (hasPopup) {
            closeTopPopup()
            return true
        }
        if (mainWebView.canGoBack()) {
            mainWebView.goBack()
            return true
        }
        return false
    }

    fun closeTopPopup() {
        if (!hasPopup) return
        val popup = windowStack.removeLast()
        container.removeView(popup)
        popup.destroy()
        onPopupChanged(hasPopup)
    }

    fun destroy() {
        while (windowStack.isNotEmpty()) {
            val view = windowStack.removeLast()
            container.removeView(view)
            view.destroy()
        }
        CookieManager.getInstance().flush()
    }

    private fun matchParent() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        return WebView(context).apply {
            // Komikku defaults: JS, DOM storage, multiple windows, zoom,
            // third-party cookies for this view.
            setDefaultSettings()
            with(settings) {
                // Login popups (window.open) must not be blocked.
                javaScriptCanOpenWindowsAutomatically = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                // Chat sites are https; do not let mixed content break them.
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            // Chrome-shaped UA without "; wv", plus matching client hints.
            setUserAgent(WebViewUtil.getInferredUserAgent(context))
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    // Keep http(s) inside the pane, including accounts.google.com
                    // redirects during login. Block intent:// and other schemes
                    // instead of bouncing the user out of the reader.
                    return !(url.startsWith("http://") || url.startsWith("https://"))
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    // Persist login cookies immediately, not at process exit.
                    CookieManager.getInstance().flush()
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    logcat {
                        "Translator WebView renderer gone: crashed=${detail.didCrash()}, " +
                            "url=${view.url}"
                    }
                    // Do not take the reader down with the renderer (the
                    // existing WebView screen closes itself here). Drop the
                    // dead view; the controller recreates/loads and the queue
                    // reports a Receive failure for the in-flight page.
                    if (view === mainWebView && !hasPopup) {
                        onRendererGone()
                    } else {
                        windowStack.remove(view)
                        container.removeView(view)
                        view.destroy()
                        onPopupChanged(hasPopup)
                    }
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message,
                ): Boolean {
                    // Google login opens its popup from a tap; non-gesture
                    // popups are ads/tracking and are refused, same as
                    // Komikku's existing WebView screen.
                    if (!isUserGesture) return false
                    val popup = createWebView()
                    val transport = resultMsg.obj as WebView.WebViewTransport
                    transport.webView = popup
                    resultMsg.sendToTarget()
                    windowStack.addLast(popup)
                    container.addView(popup, matchParent())
                    onPopupChanged(hasPopup)
                    return true
                }

                override fun onCloseWindow(window: WebView) {
                    // Login popups close themselves via window.close() after
                    // success; without this the dead popup would cover the chat.
                    if (window !== mainWebView) {
                        windowStack.remove(window)
                        container.removeView(window)
                        window.destroy()
                        onPopupChanged(hasPopup)
                    }
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    // No camera/mic/location for chatbot pages.
                    request.deny()
                }
            }
        }
    }
}
