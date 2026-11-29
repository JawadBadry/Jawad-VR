package com.hyperxr.browser

import android.app.Activity
import android.app.DownloadManager
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.hyperxr.diagnostics.Diagnostics
import com.hyperxr.webapps.SafeWebClient
import com.hyperxr.webapps.WebAppConfig
import com.hyperxr.windows.SpatialWindow
import com.hyperxr.windows.VirtualScreen
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoDisplay
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PromptDelegate
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.ScreenLength
import org.mozilla.geckoview.WebResponse
import java.util.concurrent.CopyOnWriteArrayList

/** A question from a page (alert, confirm, <select>, prompt) answered in XR. */
class BrowserPrompt(
    val kind: Kind,
    val title: String,
    val message: String,
    val options: List<String> = emptyList(),
    val selected: Int = -1,
    val defaultText: String = "",
    private val answer: (index: Int, text: String?) -> Unit,
) {
    enum class Kind { ALERT, CONFIRM, CHOICE, TEXT }
    @Volatile var done = false; private set
    /** index -1 = dismissed. */
    fun respond(index: Int, text: String? = null) { if (done) return; done = true; answer(index, text) }
}

/**
 * Jawad VR Browser: Unified spatial browser supporting GeckoView (Mozilla Wolvic engine) with
 * automatic fallback to hardware-accelerated WebView on a VirtualDisplay.
 * In both modes, full browser controls (URL bar, tabs, bookmarks, touch, keyboard) remain active.
 */
class BrowserWindow(
    private val activity: Activity,
    private val host: ViewGroup,
    private val runtime: GeckoRuntime?,
    startUrl: String,
    desktop: Boolean,
    val store: BrowserStore,
) : SpatialWindow("Navegador", VirtualScreen(GeckoEngine.WIDTH, GeckoEngine.HEIGHT), 1.25f) {

    inner class Tab(val session: GeckoSession?, var desktop: Boolean) {
        @Volatile var url = ""
        @Volatile var title = ""
        @Volatile var canBack = false
        @Volatile var canForward = false
        @Volatile var progress = 100
        @Volatile var secure = false
        var webView: WebView? = null
    }

    val tabs = CopyOnWriteArrayList<Tab>()
    @Volatile var active: Tab? = null; private set
    @Volatile var fullscreen = false; private set
    /** Something shown in the browser bar changed (url, title, progress, tabs). */
    @Volatile var changed = true
    var onPrompt: ((BrowserPrompt) -> Unit)? = null
    var onFullscreen: ((Boolean) -> Unit)? = null

    private var display: GeckoDisplay? = null
    private var surface: Surface? = null
    private var inputConnection: InputConnection? = null
    private val inputView = View(activity).apply { isFocusable = true; isFocusableInTouchMode = true; alpha = 0f }

    // Fallback WebView presentation fields
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null

    init {
        status = "Carregando…"
        activity.runOnUiThread {
            host.addView(inputView, ViewGroup.LayoutParams(1, 1))
            newTab(startUrl, desktop)
        }
        screen.onSurface = { s -> activity.runOnUiThread { surface = s; attachDisplay() } }
    }

    // ---------------------------------------------------------------- tabs
    private fun settingsFor(desktop: Boolean) = GeckoSessionSettings.Builder()
        .userAgentMode(if (desktop) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP else GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
        .viewportMode(if (desktop) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP else GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
        .suspendMediaWhenInactive(true)
        .useTrackingProtection(true)
        .build()

    /** UI thread. */
    fun newTab(url: String, desktop: Boolean = active?.desktop ?: false): Tab {
        val tab = if (runtime != null) {
            val session = GeckoSession(settingsFor(desktop))
            val t = Tab(session, desktop)
            setupGecko(t)
            session.open(runtime)
            t.url = url
            session.loadUri(url)
            t
        } else {
            val t = Tab(null, desktop)
            setupWebView(t, url, desktop)
            t
        }
        tabs += tab
        switchTo(tab)
        return tab
    }

    /** UI thread. */
    fun switchTo(tab: Tab) {
        val old = active
        if (old === tab) return
        if (old != null) {
            if (old.session != null) {
                display?.let { d -> d.surfaceDestroyed(); old.session.releaseDisplay(d) }
                display = null
                old.session.setFocused(false)
                old.session.setActive(false)
            }
        }
        active = tab
        inputConnection = null
        if (tab.session != null) {
            tab.session.textInput.setView(inputView)
            tab.session.setActive(true)
            tab.session.setFocused(true)
        } else if (tab.webView != null) {
            presentation?.setContentView(tab.webView!!)
            tab.webView?.requestFocus()
        }
        attachDisplay()
        changed = true
    }

    /** UI thread. */
    fun closeTab(tab: Tab) {
        val i = tabs.indexOf(tab)
        if (i < 0) return
        if (active === tab) {
            if (tab.session != null) {
                display?.let { d -> d.surfaceDestroyed(); tab.session.releaseDisplay(d) }
                display = null
            }
            active = null
        }
        tabs.remove(tab)
        tab.session?.close()
        tab.webView?.destroy()
        if (tabs.isEmpty()) newTab(HOME) else if (active == null) switchTo(tabs[(i - 1).coerceAtLeast(0)])
        changed = true
    }

    fun setDesktop(on: Boolean) = activity.runOnUiThread {
        val t = active ?: return@runOnUiThread
        if (t.desktop == on) return@runOnUiThread
        val url = t.url
        val nt = newTab(url, on)
        tabs.remove(nt); tabs.add(tabs.indexOf(t).coerceAtLeast(0), nt)
        closeTab(t)
        switchTo(nt)
    }

    private fun attachDisplay() {
        val t = active ?: return
        val s = surface ?: return
        if (t.session != null) {
            if (display != null) return
            display = t.session.acquireDisplay().also {
                it.surfaceChanged(GeckoDisplay.SurfaceInfo.Builder(s).size(screen.widthPx, screen.heightPx).build())
            }
        } else {
            // VirtualDisplay + Presentation fallback for WebView
            if (virtualDisplay == null) {
                val dm = activity.getSystemService(DisplayManager::class.java)
                val dpi = 240
                virtualDisplay = dm.createVirtualDisplay(
                    "jawad-vr-web-${System.identityHashCode(this)}",
                    screen.widthPx, screen.heightPx, dpi, s,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                )
                val vd = virtualDisplay ?: return
                presentation = object : Presentation(activity, vd.display) {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        t.webView?.let { setContentView(it) }
                    }
                }.also {
                    try { it.show() } catch (th: Throwable) { status = "Falha: ${th.message}" }
                }
            } else if (presentation != null && t.webView != null) {
                presentation?.setContentView(t.webView!!)
            }
        }
    }

    // ---------------------------------------------------------------- WebView fallback setup
    private fun setupWebView(tab: Tab, url: String, desktop: Boolean) {
        val wv = WebView(activity)
        WebAppConfig.configure(wv, desktop)
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, u: String?, favicon: android.graphics.Bitmap?) {
                tab.progress = 15; tab.url = u ?: ""; changed = true
                if (tab === active) status = "Carregando ${UrlInput.display(tab.url)}…"
            }
            override fun onPageFinished(view: WebView?, u: String?) {
                tab.progress = 100; tab.url = u ?: tab.url; tab.title = view?.title ?: tab.title
                tab.canBack = view?.canGoBack() ?: false; tab.canForward = view?.canGoForward() ?: false
                tab.secure = tab.url.startsWith("https")
                changed = true
                if (tab === active) status = null
                store.visit(tab.title, tab.url)
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                tab.progress = newProgress; changed = true
            }
            override fun onReceivedTitle(view: WebView?, title: String?) {
                tab.title = title ?: ""; changed = true
                store.updateTitle(tab.url, tab.title)
            }
        }
        wv.isFocusableInTouchMode = true
        tab.webView = wv
        val targetUrl = if (url == HOME) UrlInput.HOME_WEBVIEW else url
        tab.url = targetUrl
        wv.loadUrl(targetUrl)
    }

    // ---------------------------------------------------------------- Gecko setup
    private fun setupGecko(tab: Tab) {
        val s = tab.session ?: return
        s.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(session: GeckoSession, url: String?, perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>, hasUserGesture: Boolean) {
                tab.url = url ?: ""; changed = true
            }
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) { tab.canBack = canGoBack; changed = true }
            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) { tab.canForward = canGoForward; changed = true }
            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession> {
                val nt = newTab(uri, tab.desktop)
                return if (nt.session != null) GeckoResult.fromValue(nt.session) else GeckoResult.fromValue(null)
            }
        }
        s.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                tab.progress = 5; changed = true
                if (tab === active) status = "Carregando ${UrlInput.display(url)}…"
            }
            override fun onProgressChange(session: GeckoSession, progress: Int) { tab.progress = progress; changed = true }
            override fun onPageStop(session: GeckoSession, success: Boolean) {
                tab.progress = 100; changed = true
                if (tab === active) status = null
                if (success) store.visit(tab.title, tab.url)
            }
            override fun onSecurityChange(session: GeckoSession, info: GeckoSession.ProgressDelegate.SecurityInformation) {
                tab.secure = info.isSecure; changed = true
            }
        }
        s.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                tab.title = title ?: ""; changed = true
                store.updateTitle(tab.url, tab.title)
            }
            override fun onContextMenu(session: GeckoSession, screenX: Int, screenY: Int, element: GeckoSession.ContentDelegate.ContextElement) {
                val link = element.linkUri ?: return
                if (!link.startsWith("http")) return
                suppressUntilUp = true
                val now = android.os.SystemClock.uptimeMillis()
                val ev = fingerEvent(now, now, MotionEvent.ACTION_CANCEL, screenX.toFloat(), screenY.toFloat())
                session.panZoomController.onTouchEvent(ev)
                ev.recycle()
                onLinkDrag?.invoke(link, lastPointerId)
            }
            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                fullscreen = fullScreen; changed = true
                onFullscreen?.invoke(fullScreen)
            }
            override fun onCloseRequest(session: GeckoSession) { closeTab(tab) }
            override fun onCrash(session: GeckoSession) = recover(tab)
            override fun onKill(session: GeckoSession) = recover(tab)
            override fun onExternalResponse(session: GeckoSession, response: WebResponse) = download(response)
        }
        s.textInput.setDelegate(object : GeckoSession.TextInputDelegate {
            override fun showSoftInput(session: GeckoSession) { inputConnection = null; onKeyboardRequest?.invoke() }
            override fun restartInput(session: GeckoSession, reason: Int) { inputConnection = null }
        })
        s.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(session: GeckoSession, perm: GeckoSession.PermissionDelegate.ContentPermission): GeckoResult<Int> {
                val allow = perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE
                return GeckoResult.fromValue(if (allow) GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW else GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
            }
        }
        s.promptDelegate = prompts
    }

    private fun recover(tab: Tab) {
        status = "A página travou; reabrindo"
        Diagnostics.log("Gecko content process lost on ${tab.url}")
        val url = tab.url
        val wasActive = tab === active
        val nt = newTab(url.ifBlank { HOME }, tab.desktop)
        tabs.remove(nt); tabs.add(tabs.indexOf(tab).coerceAtLeast(0), nt)
        closeTab(tab)
        if (wasActive) switchTo(nt)
    }

    private val prompts = object : PromptDelegate {
        private fun <T> ask(build: ((Int, String?) -> Unit) -> BrowserPrompt?, result: GeckoResult<PromptDelegate.PromptResponse>, toResponse: (Int, String?) -> PromptDelegate.PromptResponse): GeckoResult<PromptDelegate.PromptResponse> {
            val p = build { i, t -> activity.runOnUiThread { result.complete(toResponse(i, t)) } }
            val cb = onPrompt
            if (p == null || cb == null) return GeckoResult.fromValue(toResponse(-1, null))
            cb(p)
            return result
        }

        override fun onAlertPrompt(session: GeckoSession, prompt: PromptDelegate.AlertPrompt): GeckoResult<PromptDelegate.PromptResponse> =
            ask<Unit>({ a -> BrowserPrompt(BrowserPrompt.Kind.ALERT, prompt.title ?: "Mensagem da página", prompt.message ?: "", listOf("OK"), answer = a) },
                GeckoResult()) { _, _ -> prompt.dismiss() }

        override fun onButtonPrompt(session: GeckoSession, prompt: PromptDelegate.ButtonPrompt): GeckoResult<PromptDelegate.PromptResponse> =
            ask<Unit>({ a -> BrowserPrompt(BrowserPrompt.Kind.CONFIRM, prompt.title ?: "Confirmar", prompt.message ?: "", listOf("OK", "Cancelar"), answer = a) },
                GeckoResult()) { i, _ ->
                when (i) {
                    0 -> prompt.confirm(PromptDelegate.ButtonPrompt.Type.POSITIVE)
                    1 -> prompt.confirm(PromptDelegate.ButtonPrompt.Type.NEGATIVE)
                    else -> prompt.dismiss()
                }
            }

        override fun onTextPrompt(session: GeckoSession, prompt: PromptDelegate.TextPrompt): GeckoResult<PromptDelegate.PromptResponse> =
            ask<Unit>({ a -> BrowserPrompt(BrowserPrompt.Kind.TEXT, prompt.title ?: "Entrada", prompt.message ?: "", listOf("OK", "Cancelar"), defaultText = prompt.defaultValue ?: "", answer = a) },
                GeckoResult()) { i, t -> if (i == 0) prompt.confirm(t ?: "") else prompt.dismiss() }

        override fun onChoicePrompt(session: GeckoSession, prompt: PromptDelegate.ChoicePrompt): GeckoResult<PromptDelegate.PromptResponse> {
            val flat = ArrayList<PromptDelegate.ChoicePrompt.Choice>()
            fun add(cs: Array<PromptDelegate.ChoicePrompt.Choice>?) { cs?.forEach { c -> if (c.items != null) add(c.items) else if (!c.separator && !c.disabled) flat += c } }
            add(prompt.choices)
            val sel = flat.indexOfFirst { it.selected }
            return ask<Unit>({ a -> BrowserPrompt(BrowserPrompt.Kind.CHOICE, prompt.title ?: "Escolha", prompt.message ?: "", flat.map { it.label }, sel, answer = a) },
                GeckoResult()) { i, _ -> if (i in flat.indices) prompt.confirm(flat[i]) else prompt.dismiss() }
        }

        override fun onPopupPrompt(session: GeckoSession, prompt: PromptDelegate.PopupPrompt): GeckoResult<PromptDelegate.PromptResponse> =
            GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW))
    }

    private fun download(response: WebResponse) {
        val url = response.uri
        try { response.body?.close() } catch (_: Throwable) {}
        if (!url.startsWith("http")) { status = "Download não suportado: $url"; return }
        try {
            val name = URLUtil.guessFileName(url, response.headers["Content-Disposition"], response.headers["Content-Type"])
            val req = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            (activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            status = "Baixando $name para Downloads"
        } catch (t: Throwable) {
            status = "Falha no download: ${t.message}"
        }
    }

    // ---------------------------------------------------------------- SpatialWindow
    override fun injectTouch(action: Int, x: Float, y: Float, downTimeMs: Long, eventTimeMs: Long) {
        activity.runOnUiThread {
            val t = active ?: return@runOnUiThread
            if (t.session != null) {
                val ev = fingerEvent(downTimeMs, eventTimeMs, action, x, y)
                t.session.panZoomController.onTouchEvent(ev)
                ev.recycle()
            } else if (presentation != null) {
                val ev = MotionEvent.obtain(downTimeMs, eventTimeMs, action, x, y, 0)
                ev.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                presentation?.window?.decorView?.dispatchTouchEvent(ev)
                ev.recycle()
            }
        }
    }

    private fun connection(): InputConnection? {
        inputConnection?.let { return it }
        val s = active?.session ?: return null
        val info = EditorInfo()
        return s.textInput.onCreateInputConnection(info).also { inputConnection = it }
    }

    override fun typeText(text: String) {
        activity.runOnUiThread {
            val t = active ?: return@runOnUiThread
            if (t.session != null) {
                val ic = connection()
                if (ic == null) { status = "Toque num campo de texto da página primeiro"; return@runOnUiThread }
                ic.commitText(text, 1)
            } else {
                t.webView?.evaluateJavascript(
                    "(function(t){var e=document.activeElement;if(!e)return;" +
                        "if(!document.execCommand('insertText',false,t)){if('value' in e){e.value+=t;e.dispatchEvent(new Event('input',{bubbles:true}));}}})(" +
                        JSONObject.quote(text) + ")", null
                )
            }
        }
    }

    override fun sendKey(keyCode: Int) {
        activity.runOnUiThread {
            val t = active ?: return@runOnUiThread
            val now = android.os.SystemClock.uptimeMillis()
            if (t.session != null) {
                t.session.textInput.onKeyDown(keyCode, KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
                t.session.textInput.onKeyUp(keyCode, KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
            } else {
                t.webView?.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
                t.webView?.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
            }
        }
    }

    override fun scroll(deltaPx: Float) {
        activity.runOnUiThread {
            val t = active ?: return@runOnUiThread
            if (t.session != null) {
                t.session.panZoomController.scrollBy(ScreenLength.zero(), ScreenLength.fromPixels(deltaPx.toDouble()))
            } else {
                t.webView?.evaluateJavascript(
                    "(function(dy){var e=document.elementFromPoint(innerWidth/2,innerHeight/2);" +
                        "while(e&&e!==document.body){var o=getComputedStyle(e).overflowY;" +
                        "if((o==='auto'||o==='scroll')&&e.scrollHeight>e.clientHeight){e.scrollBy(0,dy);return;}e=e.parentElement;}" +
                        "window.scrollBy(0,dy);})(" + deltaPx / (t.webView?.resources?.displayMetrics?.density ?: 1f) + ")", null
                )
            }
        }
    }

    fun goBack() = activity.runOnUiThread {
        val t = active ?: return@runOnUiThread
        if (fullscreen && t.session != null) t.session.exitFullScreen()
        else if (t.session != null && t.canBack) t.session.goBack()
        else if (t.webView != null && t.webView!!.canGoBack()) t.webView!!.goBack()
    }
    fun goForward() = activity.runOnUiThread {
        val t = active ?: return@runOnUiThread
        if (t.session != null) t.session.goForward()
        else if (t.webView != null && t.webView!!.canGoForward()) t.webView!!.goForward()
    }
    fun stop() = activity.runOnUiThread {
        val t = active ?: return@runOnUiThread
        if (t.session != null) t.session.stop() else t.webView?.stopLoading()
    }
    override fun back() = goBack()
    override fun openUrl(url: String) {
        activity.runOnUiThread {
            val t = active
            if (t != null) {
                t.url = url
                if (t.session != null) t.session.loadUri(url)
                else t.webView?.loadUrl(if (url == HOME) UrlInput.HOME_WEBVIEW else url)
            } else newTab(url)
        }
    }
    fun openInNewTab(url: String) = activity.runOnUiThread { newTab(url) }
    fun select(tab: Tab) = activity.runOnUiThread { switchTo(tab) }
    fun close(tab: Tab) = activity.runOnUiThread { closeTab(tab) }
    override val supportsReload: Boolean get() = true
    override fun reload() {
        activity.runOnUiThread {
            val t = active ?: return@runOnUiThread
            if (t.session != null) t.session.reload() else t.webView?.reload()
        }
    }

    override fun openExternally() {
        val url = active?.url ?: return
        activity.runOnUiThread { runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    override fun close() {
        visible = false
        activity.runOnUiThread {
            val t = active
            if (t != null && t.session != null) display?.let { d -> d.surfaceDestroyed(); t.session.releaseDisplay(d) }
            display = null
            presentation?.dismiss()
            virtualDisplay?.release()
            presentation = null; virtualDisplay = null
            tabs.forEach {
                it.session?.close()
                it.webView?.destroy()
            }
            tabs.clear()
            active = null
            host.removeView(inputView)
        }
    }

    companion object { const val HOME = com.hyperxr.browser.UrlInput.HOME }
}
