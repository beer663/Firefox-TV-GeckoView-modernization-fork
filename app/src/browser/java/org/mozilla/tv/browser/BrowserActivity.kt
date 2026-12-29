package org.mozilla.tv.browser

import android.app.DownloadManager
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Html
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputConnection
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.focus.browser.BrowserSessionSupport
import org.mozilla.focus.browser.FullscreenPointerGesture
import org.mozilla.focus.browser.cursor.RemoteKeyRouter
import org.mozilla.focus.browser.cursor.TvCursorLayout
import org.mozilla.focus.diagnostics.CodecReport
import org.mozilla.focus.extensions.ExtensionPermissions
import org.mozilla.focus.extensions.ExtensionsActivity
import org.mozilla.focus.library.DownloadsStore
import org.mozilla.focus.library.HistoryStore
import org.mozilla.focus.utils.SmartAddress
import org.mozilla.geckoview.*
import org.mozilla.tv.firefox.BuildConfig
import org.mozilla.tv.firefox.R
import java.io.File
import java.util.Date
import java.util.concurrent.Executors

/** TV interface connected straight to GeckoView; no Firefox engine adapter. */
class BrowserActivity : AppCompatActivity() {
    private lateinit var root: TvCursorLayout
    private lateinit var container: FrameLayout
    private lateinit var toolbar: View
    private lateinit var address: AutoCompleteTextView
    private lateinit var gecko: GeckoView
    private lateinit var progress: ProgressBar
    private lateinit var errorView: TextView
    private lateinit var errorCover: LinearLayout
    private lateinit var history: HistoryStore
    private lateinit var downloads: DownloadsStore

    private val sessions = mutableListOf<GeckoSession>()
    private val session get() = sessions.last()

    private val urls = mutableMapOf<GeckoSession, String>()
    private val committedUrls = mutableMapOf<GeckoSession, String>()
    private val titles = mutableMapOf<GeckoSession, String>()
    private val back = mutableMapOf<GeckoSession, Boolean>()
    private val forward = mutableMapOf<GeckoSession, Boolean>()
    private val media = mutableMapOf<GeckoSession, MediaSession>()
    private val stopped = mutableSetOf<GeckoSession>()
    private val backgroundDiscards = mutableSetOf<GeckoSession>()
    private val savedStates = mutableMapOf<GeckoSession, String>()
    private val savedStateUrls = mutableMapOf<GeckoSession, String>()
    private val navigationRequestedAt = mutableMapOf<GeckoSession, Long>()
    private var pausedForBackground = false
    private var restorePageFocus = false
    private var deferredVisit: Pair<String, String?>? = null
    private var navigationStartedAt = 0L

    private data class PageFailure(val url: String, val message: String)

    private val failures = mutableMapOf<GeckoSession, PageFailure>()
    private val prefs by lazy {
        getSharedPreferences("tv-browser", MODE_PRIVATE)
    }
    private val runtime get() = BrowserApp.getRuntime(this)

    private var panel: View? = null
    private var panelName = "home"
    private var fullscreen = false
    private var pointerInVideo = false
    private var playing = false
    private var resumed = false
    private var loading = false
    private var closed = false
    private var downloadUpdate: Runnable? = null

    private val main = Handler(Looper.getMainLooper())
    private val keys = RemoteKeyRouter<KeyEvent>()
    private val hold = FullscreenPointerGesture()
    private val extensionPermissions = ExtensionPermissions(this)

    // Register the file-picker result before Activity reaches STARTED.
    private val prompts = BrowserSessionSupport(this) { currentUrl() }
    private val permissionDialogs = mutableMapOf<AlertDialog, () -> Unit>()

    override fun onCreate(state: Bundle?) {
        val activityStartedAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "ACTIVITY_CREATE_BEGIN")
        super.onCreate(state)

        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )

        setContentView(R.layout.activity_main)

        root = findViewById(R.id.rootView)
        root.onInputWindowFocusChanged = { focused ->
            keys.reset()
            hold.reset()
            if (!closed && ::gecko.isInitialized) {
                if (!focused && resumed) rememberPageInputFocus()
                else if (focused && resumed) restorePageInputFocus()
            }
        }
        toolbar = findViewById(R.id.tvToolbar)
        container = findViewById(R.id.container)
        address = findViewById(R.id.tvAddressInput)
        address.privateImeOptions = "horizontalAlignment=center"
        address.imeOptions = address.imeOptions or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI

        history = HistoryStore(this)
        downloads = DownloadsStore(this)

        gecko = object : GeckoView(this) {
            override fun onCreateInputConnection(info: EditorInfo): InputConnection? {
                val connection = super.onCreateInputConnection(info) ?: return null
                configureTvKeyboard(info)
                return connection
            }
        }
        container.addView(gecko, FrameLayout.LayoutParams(-1, -1))

        progress = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        )
        progress.max = 100

        container.addView(
            progress,
            FrameLayout.LayoutParams(-1, dp(3), Gravity.TOP)
        )
        progress.visibility = View.GONE

        errorView = label("", 16).apply {
            textSize = 22f
        }

        errorCover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(20), dp(32), dp(20))
            setBackgroundColor(Color.rgb(42, 44, 50))
            addView(errorView)

            val controls = LinearLayout(this@BrowserActivity)
            action(controls, "Retry page") { retry() }
            action(controls, "Home") { showHome() }
            addView(controls)
        }

        container.addView(errorCover, FrameLayout.LayoutParams(-1, -1))
        errorCover.visibility = View.GONE

        val sessionOpenAt = SystemClock.elapsedRealtime()
        sessions.add(makeSession().also { it.open(runtime) })
        gecko.setSession(session)
        Log.i(
            TAG,
            "GECKO_SESSION_OPEN_DISPATCH " +
                "elapsed=${SystemClock.elapsedRealtime() - sessionOpenAt}ms"
        )

        root.scrollPage = { x, y, dx, dy ->
            val origin = IntArray(2)
            val rootOrigin = IntArray(2)

            gecko.getLocationInWindow(origin)
            root.getLocationInWindow(rootOrigin)

            val bounds = Rect(
                origin[0] - rootOrigin[0],
                origin[1] - rootOrigin[1],
                origin[0] - rootOrigin[0] + gecko.width,
                origin[1] - rootOrigin[1] + gecko.height
            )

            if (
                panel == null &&
                errorCover.visibility != View.VISIBLE &&
                !stopped.contains(session) &&
                bounds.contains(x.toInt(), y.toInt())
            ) {
                scrollWebsite(x - bounds.left, y - bounds.top, dx, dy)
            } else {
                false
            }
        }

        findViewById<View>(R.id.tvHomeButton).setOnClickListener {
            showHome()
        }

        findViewById<View>(R.id.tvBookmarkButton).setOnClickListener {
            toggleBookmark()
        }

        findViewById<View>(R.id.tvDownloadsButton).setOnClickListener {
            showDownloads()
        }

        findViewById<View>(R.id.tvHistoryButton).setOnClickListener {
            showHistory()
        }

        findViewById<View>(R.id.tvSettingsButton).setOnClickListener {
            showSettings()
        }

        findViewById<View>(R.id.tvBackButton).setOnClickListener {
            navigateBack()
        }

        findViewById<View>(R.id.tvForwardButton).setOnClickListener {
            showPage()
            if (forward[session] == true) session.goForward()
        }

        findViewById<View>(R.id.tvRefreshButton).setOnClickListener {
            retry()
        }

        findViewById<View>(R.id.tvAddressGoButton).setOnClickListener {
            submitAddress()
        }

        address.setOnEditorActionListener { _, action, event ->
            if (
                action == EditorInfo.IME_ACTION_GO ||
                event?.let {
                    it.action == KeyEvent.ACTION_DOWN &&
                        it.keyCode == KeyEvent.KEYCODE_ENTER
                } == true
            ) {
                submitAddress()
                true
            } else {
                false
            }
        }

        address.setOnClickListener {
            openKeyboard()
        }

        address.setSelectAllOnFocus(true)

        address.setOnFocusChangeListener { _, focused ->
            if (focused) {
                BrowserApp.prepareSearchConnection(this)
                address.post {
                    if (address.hasFocus()) address.selectAll()
                }
            }
        }

        address.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                address.post {
                    if (address.hasFocus()) address.selectAll()
                }
            }
            false
        }

        address.setOnItemClickListener { _, _, _, _ ->
            submitAddress()
        }

        findViewById<View>(R.id.tvToolbarButtonRow).addOnLayoutChangeListener {
                row, left, _, right, _, _, _, _, _ ->
            val available = (row.parent as View).width - dp(24)
            val width = (right - left).coerceAtMost(available)
            val addressRow = findViewById<View>(R.id.tvAddressRow)

            if (width > 0 && addressRow.layoutParams.width != width) {
                addressRow.layoutParams = addressRow.layoutParams.apply {
                    this.width = width
                }
            }
        }

        // A normal browser launch starts on the native bookmarks homepage, unless the
        // browser was left less than 8 seconds ago (closed or backed out of by
        // accident): then the last page is reopened.
        // Explicit VIEW/SEND intents always open the URL they supply.
        if (!handleIntent(intent)) {
            val lastPage = lastLeftUrl

            if (
                state == null &&
                reopenedQuickly() &&
                Uri.parse(lastPage).scheme in listOf("http", "https")
            ) {
                load(lastPage)
            } else {
                showHome()
            }
        }

        updateButtons()
        Log.i(
            TAG,
            "ACTIVITY_CREATE_COMPLETE " +
                "elapsed=${SystemClock.elapsedRealtime() - activityStartedAt}ms"
        )
    }

    private fun makeSession(): GeckoSession {
        val desktop = prefs.getBoolean("desktop", false)

        val s = GeckoSession(
            GeckoSessionSettings.Builder()
                .userAgentMode(
                    if (desktop) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                    else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                )
                .viewportMode(
                    if (desktop) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                    else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                )
                .suspendMediaWhenInactive(true)
                .build()
        )

        s.promptDelegate = prompts

        s.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                s: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                if (
                    request.target ==
                    GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW
                ) {
                    Log.i(TAG, "Blocked website popup")
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }

                val scheme = Uri.parse(request.uri).scheme?.lowercase()

                if (ExtensionsActivity.isXpiUrl(request.uri)) {
                    if (request.hasUserGesture || request.isDirectNavigation) {
                        ExtensionsActivity.openInstaller(
                            this@BrowserActivity,
                            request.uri
                        )
                    }

                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }

                if (
                    scheme in listOf(
                        "http", "https", "about", "data", "blob", "moz-extension"
                    )
                ) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                }

                if (request.hasUserGesture) externalLink(request.uri)

                return GeckoResult.fromValue(AllowOrDeny.DENY)
            }

            override fun onLocationChange(
                s: GeckoSession,
                url: String?,
                permissions: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                if (closed || !sessions.contains(s)) return
                if (failures.containsKey(s) && isErrorDocument(url.orEmpty())) return

                if (committedUrls[s] != url) titles.remove(s)

                committedUrls[s] = url.orEmpty()
                urls[s] = url.orEmpty()

                if (s == session) {
                    updateAddress()
                    updateButtons()
                }
            }

            override fun onCanGoBack(s: GeckoSession, value: Boolean) {
                back[s] = value
                if (s == session) updateButtons()
            }

            override fun onCanGoForward(s: GeckoSession, value: Boolean) {
                forward[s] = value
                if (s == session) updateButtons()
            }

            override fun onLoadError(
                s: GeckoSession,
                uri: String?,
                error: WebRequestError
            ): GeckoResult<String>? {
                if (closed || !sessions.contains(s)) return null

                val requestedAt = navigationRequestedAt.remove(s)
                val requestDelay = requestedAt?.let {
                    " requestToError=${SystemClock.elapsedRealtime() - it}ms"
                }.orEmpty()
                Log.e(
                    TAG,
                    "Load failed category=${error.category} code=${error.code}$requestDelay"
                )

                val message = when (error.code) {
                    WebRequestError.ERROR_SECURITY_BAD_CERT,
                    WebRequestError.ERROR_BAD_HSTS_CERT ->
                        "This website's certificate could not be verified. " +
                            "Check the TV's date and time. " +
                            "If those are correct, the website may need to fix its certificate."

                    WebRequestError.ERROR_SECURITY_SSL ->
                        "A secure connection could not be established with this website."

                    WebRequestError.ERROR_UNKNOWN_HOST ->
                        "The website address could not be found. " +
                            "Check the address and your connection."

                    WebRequestError.ERROR_NET_TIMEOUT ->
                        "The website took too long to respond."

                    WebRequestError.ERROR_OFFLINE ->
                        "The TV has no internet connection."

                    else ->
                        "The page could not load (error ${error.code})."
                }

                failures[s] = PageFailure(
                    uri.orEmpty().ifBlank { urls[s].orEmpty() },
                    message
                )

                if (s == session) showError(message)

                // Never leave an unexplained blank Gecko page.
                val html =
                    "<!doctype html><meta name=viewport content='width=device-width'>" +
                        "<h1>Page could not load</h1><p>${Html.escapeHtml(message)}</p>"

                return GeckoResult.fromValue(
                    "data:text/html;charset=utf-8," + Uri.encode(html)
                )
            }

            override fun onNewSession(
                s: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession>? {
                Log.i(TAG, "Blocked website new-session request")
                return null
            }
        }

        s.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onSessionStateChange(s: GeckoSession, state: GeckoSession.SessionState) {
                if (closed || s != sessions.lastOrNull() || stopped.contains(s) || failures.containsKey(s)) return
                val index = state.currentIndex
                if (index !in 0 until state.size) return
                val url = state[index].uri.orEmpty()
                if (url != urls[s] || Uri.parse(url).scheme !in listOf("http", "https")) return
                val encoded = state.toString()
                if (encoded.length <= 131072) {
                    savedStates[s] = encoded
                    savedStateUrls[s] = url
                    Log.d(TAG, "Retained page state (${encoded.length} chars)")
                } else {
                    savedStates.remove(s)
                    savedStateUrls.remove(s)
                }
            }

            override fun onPageStart(s: GeckoSession, url: String) {
                if (closed || !sessions.contains(s)) return

                if (failures.containsKey(s) && isErrorDocument(url)) {
                    if (s == session) {
                        showError(failures.getValue(s).message)
                    }
                    return
                }

                failures.remove(s)
                urls[s] = url
                if (s == session) {
                    val pageStartedAt = SystemClock.elapsedRealtime()
                    navigationStartedAt = pageStartedAt
                    val requestedAt = navigationRequestedAt[s]
                    if (requestedAt != null) {
                        Log.i(
                            TAG,
                            "NAV_PAGE_START host=${Uri.parse(url).host} " +
                                "requestToPageStart=${pageStartedAt - requestedAt}ms"
                        )
                    } else {
                        Log.i(TAG, "NAV_PAGE_START host=${Uri.parse(url).host}")
                    }
                }

                if (s == session) {
                    setLoading(true)
                    updateAddress()
                }

                Log.i(TAG, "Page start host=${Uri.parse(url).host}")
            }

            override fun onProgressChange(s: GeckoSession, value: Int) {
                if (s == session) progress.progress = value
            }

            override fun onPageStop(s: GeckoSession, success: Boolean) {
                if (closed || !sessions.contains(s)) return

                if (success && !failures.containsKey(s)) {
                    history.record(
                        urls[s].orEmpty(),
                        titles[s].orEmpty()
                    )
                }

                if (s == session) {
                    setLoading(false)
                    failures[s]?.let { showError(it.message) }
                    updateAddress()
                }

                navigationRequestedAt.remove(s)
                Log.i(TAG, "Page stop success=$success")
            }
        }

        s.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onFirstContentfulPaint(s: GeckoSession) {
                if (!closed && s == sessions.lastOrNull() && navigationStartedAt > 0) {
                    val now = SystemClock.elapsedRealtime()
                    val pageStartedElapsed = now - navigationStartedAt
                    val requestedAt = navigationRequestedAt[s]
                    val requestElapsed = requestedAt?.let { now - it }
                    Log.i(
                        TAG,
                        "NAV_FIRST_CONTENTFUL_PAINT " +
                            "pageStartToPaint=${pageStartedElapsed}ms " +
                            (requestElapsed?.let { "requestToPaint=${it}ms" } ?: "")
                    )
                    navigationRequestedAt.remove(s)
                }
            }

            override fun onTitleChange(s: GeckoSession, title: String?) {
                if (closed || !sessions.contains(s)) return
                if (failures.containsKey(s)) return

                titles[s] = title.orEmpty()
                history.updateTitle(urls[s].orEmpty(), title.orEmpty())
            }

            override fun onFullScreen(s: GeckoSession, value: Boolean) {
                if (s == session) setFullscreen(value)
            }

            override fun onCrash(s: GeckoSession) {
                failed(s, "The website process crashed.")
            }

            override fun onKill(s: GeckoSession) {
                failed(
                    s,
                    "Android stopped this website process. " +
                        "The TV may need more available memory."
                )
            }

            override fun onCloseRequest(s: GeckoSession) {
                if (closed || !sessions.contains(s)) return

                if (s == session && sessions.size > 1) {
                    closeChild()
                } else if (
                    s != sessions.lastOrNull() &&
                    sessions.remove(s)
                ) {
                    disposeSession(s)
                    updateButtons()
                }
            }

            override fun onExternalResponse(
                s: GeckoSession,
                response: WebResponse
            ) {
                committedUrls[s]?.let { urls[s] = it }

                if (s == session) {
                    setLoading(false)
                    updateAddress()
                }

                val mime = response.headers.entries
                    .firstOrNull {
                        it.key.equals("content-type", true)
                    }?.value

                if (
                    ExtensionsActivity.isExtensionResponse(response.uri, mime)
                ) {
                    DownloadsStore.closeBody(response)

                    ExtensionsActivity.openInstaller(
                        this@BrowserActivity,
                        response.uri
                    )
                } else {
                    prompts.confirmDownload(response)
                }
            }
        }

        s.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                s: GeckoSession,
                p: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int> {
                val allowed =
                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                val denied =
                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY

                // TV streaming is allowed to start with or without sound.
                if (p.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE ||
                    p.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE) {
                    return GeckoResult.fromValue(allowed)
                }
                if (p.value != GeckoSession.PermissionDelegate.ContentPermission.VALUE_PROMPT) {
                    return GeckoResult.fromValue(p.value)
                }

                val action = when (p.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS ->
                        "play protected video using DRM"

                    GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS ->
                        "use cookies from an embedded site"

                    GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE ->
                        "keep website data on this TV"

                    GeckoSession.PermissionDelegate.PERMISSION_LOCAL_NETWORK_ACCESS,
                    GeckoSession.PermissionDelegate.PERMISSION_LOCAL_DEVICE_ACCESS ->
                        "connect to devices on your local network"

                    else ->
                        return GeckoResult.fromValue(denied)
                }

                val result = GeckoResult<Int>()

                if (closed || isFinishing || isDestroyed) {
                    return GeckoResult.fromValue(denied)
                }

                var answered = false
                lateinit var dialog: AlertDialog

                fun answer(value: Int) {
                    if (!answered) {
                        answered = true
                        permissionDialogs.remove(dialog)
                        result.complete(value)
                    }
                }

                dialog = AlertDialog.Builder(this@BrowserActivity)
                    .setTitle(Uri.parse(p.uri).host ?: "Website")
                    .setMessage("Allow this website to $action?")
                    .setNegativeButton("Block") { _, _ ->
                        answer(denied)
                    }
                    .setPositiveButton("Allow") { _, _ ->
                        answer(allowed)
                    }
                    .setOnCancelListener {
                        answer(denied)
                    }
                    .create()

                permissionDialogs[dialog] = {
                    answer(denied)
                }

                dialog.setOnDismissListener {
                    answer(denied)
                }

                dialog.show()
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()

                return result
            }
        }

        s.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onActivated(s: GeckoSession, m: MediaSession) {
                media[s] = m
            }

            override fun onDeactivated(s: GeckoSession, m: MediaSession) {
                media.remove(s)

                if (s == session) {
                    playing = false
                    updateKeepAwake()
                }
            }

            override fun onPlay(s: GeckoSession, m: MediaSession) {
                if (s == session && resumed && panel == null) {
                    playing = true
                    updateKeepAwake()
                } else {
                    m.pause()
                }
            }

            override fun onPause(s: GeckoSession, m: MediaSession) {
                if (s == session) {
                    playing = false
                    updateKeepAwake()
                }
            }

            override fun onStop(s: GeckoSession, m: MediaSession) {
                onPause(s, m)
            }
        }

        return s
    }

    private fun currentUrl(): String {
        val url = deferredVisit?.first ?: sessions.lastOrNull()?.let {
            failures[it]?.url ?: urls[it]
        }.orEmpty()
        return if (url == "about:blank") "" else url
    }

    private fun isErrorDocument(url: String) =
        url.startsWith("data:text/html") || url.startsWith("about:neterror") ||
            url.startsWith("about:certerror")

    private fun submitAddress() {
        val text = address.text.toString().trim()
        if (text.isNotEmpty()) load(addressOrSearch(text))
    }

    private fun load(url: String) = visit(url, null)

    private fun visit(url: String, restore: String?) {
        releaseBackgroundWindows()
        val original = session
        backgroundDiscards.remove(original)
        if (pausedForBackground) {
            deferredVisit = url to restore
            return
        }
        deferredVisit = null
        if (stopped.contains(session)) replaceStopped()
        if (restore == null) {
            savedStates.remove(session)
            savedStateUrls.remove(session)
        }
        failures.remove(session)
        urls[session] = url
        hideKeyboard()
        showPage()
        setLoading(true)
        address.setText(url, false)
        gecko.requestFocus()
        // For external intents this may be the first navigation, before onResume runs.
        // warmUp() is idempotent and skips preallocation when Android reports low memory.
        BrowserApp.warmUpIfMemoryAllows(this, "navigation")
        navigationRequestedAt[session] = SystemClock.elapsedRealtime()
        Log.i(
            TAG,
            "NAV_REQUEST host=${Uri.parse(url).host} " +
                "restore=${restore != null} sessionOpen=${session.isOpen}"
        )
        if (restore != null) {
            try {
                val state = GeckoSession.SessionState.fromString(restore)
                if (state != null) session.restoreState(state) else session.loadUri(url)
            } catch (_: Exception) { session.loadUri(url) }
        } else session.loadUri(url)
    }

    private fun recoverCurrentPage() {
        val url = currentUrl()
        if (url.isBlank()) { showHome(); return }
        val saved = savedStates[session]?.takeIf { savedStateUrls[session] == url }
        visit(url, saved)
    }

    private fun retry() {
        if (currentUrl().isBlank()) return
        when {
            stopped.contains(session) -> recoverCurrentPage()
            failures.containsKey(session) -> load(currentUrl())
            else -> { showPage(); setLoading(true); session.reload() }
        }
    }

    private fun attachCurrent() {
        gecko.releaseSession()
        gecko.setSession(session)
        updateAddress()
        updateButtons()
    }

    private fun failed(s: GeckoSession, message: String) {
        if (closed || !sessions.contains(s) || stopped.contains(s)) return
        if (!resumed || panel != null) backgroundDiscards.add(s)
        stopped.add(s)
        failures[s] = PageFailure(urls[s].orEmpty(), message)

        Log.e(TAG, message)

        try {
            File(filesDir, "last-content-failure.txt").writeText(
                "${Date()}\n$message\n" +
                    "Host: ${Uri.parse(urls[s].orEmpty()).host}\n" +
                    "Retained windows: ${sessions.size}\n"
            )
        } catch (_: Exception) {
        }

        if (s == session) {
            setFullscreen(false)
            playing = false
            updateKeepAwake()
            showError("$message Use Retry page to reopen it.")
            updateButtons()
        }
    }

    private fun replaceStopped() {
        val old = session
        val url = urls[old].orEmpty()

        gecko.releaseSession()
        sessions.removeAt(sessions.lastIndex)

        if (old.isOpen) old.close()

        forget(old)

        sessions.add(
            makeSession().also {
                it.open(runtime)
                urls[it] = url
            }
        )

        gecko.setSession(session)
    }

    private fun forget(s: GeckoSession) {
        urls.remove(s)
        committedUrls.remove(s)
        titles.remove(s)
        back.remove(s)
        forward.remove(s)
        failures.remove(s)
        media.remove(s)
        stopped.remove(s)
        backgroundDiscards.remove(s)
        savedStates.remove(s)
        savedStateUrls.remove(s)
        navigationRequestedAt.remove(s)
    }

    private fun disposeSession(s: GeckoSession) {
        media[s]?.pause()

        if (s.isOpen) {
            s.setFocused(false)
            s.setActive(false)
            s.close()
        }

        forget(s)
    }

    private fun releaseBackgroundWindows() {
        val current = sessions.lastOrNull() ?: return
        val previous = sessions.filter { it !== current }

        sessions.removeAll(previous.toSet())
        previous.forEach(::disposeSession)

        if (previous.isNotEmpty()) {
            Log.i(TAG, "Released ${previous.size} background window(s)")
        }
    }

    private fun closeChild() {
        setFullscreen(false)
        gecko.releaseSession()

        val child = sessions.removeAt(sessions.lastIndex)
        disposeSession(child)

        gecko.setSession(session)

        showPage()
        updateAddress()
        updateButtons()
    }

    private fun setLoading(value: Boolean) {
        loading = value

        if (value) {
            progress.progress = 0
            errorCover.visibility = View.GONE

            if (panel == null) gecko.visibility = View.VISIBLE
        }

        progress.visibility =
            if (value && panel == null) View.VISIBLE
            else View.GONE
    }

    private fun showError(message: String) {
        setLoading(false)

        playing = false
        updateKeepAwake()

        errorView.text = message
        errorCover.visibility =
            if (panel == null) View.VISIBLE
            else View.GONE

        if (panel == null) gecko.visibility = View.INVISIBLE

        updateAddress()
    }

    private fun updateAddress() {
        if (!address.hasFocus()) {
            address.setText(currentUrl(), false)
        }
    }

    private fun updateButtons() {
        findViewById<View>(R.id.tvBackButton).isEnabled =
            panel != null ||
                back[session] == true ||
                sessions.size > 1

        findViewById<View>(R.id.tvForwardButton).isEnabled =
            !stopped.contains(session) && forward[session] == true

        findViewById<View>(R.id.tvRefreshButton).isEnabled =
            currentUrl().isNotBlank()

        findViewById<Button>(R.id.tvBookmarkButton).text =
            if (bookmarks().any { it.first == currentUrl() }) "Bookmarked"
            else "Bookmark"
    }

    private fun showPage() {
        downloadUpdate?.let(main::removeCallbacks)
        downloadUpdate = null

        panel?.let(container::removeView)
        panel = null
        panelName = "page"

        gecko.visibility = View.VISIBLE

        if (!stopped.contains(session)) {
            session.setPriorityHint(if (resumed) GeckoSession.PRIORITY_HIGH else GeckoSession.PRIORITY_DEFAULT)
            session.setActive(resumed)
            session.setFocused(resumed && hasWindowFocus() && gecko.hasFocus())
        }

        progress.visibility =
            if (loading) View.VISIBLE
            else View.GONE

        errorCover.visibility = View.GONE
        failures[session]?.let { showError(it.message) }
        updateButtons()

        // Remove the marker before recovery. A failure during this attempt requires Retry.
        if (resumed && stopped.contains(session) && backgroundDiscards.remove(session)) {
            recoverCurrentPage()
        }
    }

    private fun showPanel(view: View, name: String) {
        deferredVisit = null
        downloadUpdate?.let(main::removeCallbacks)
        downloadUpdate = null

        if (fullscreen) {
            session.exitFullScreen()
            setFullscreen(false)
        }

        media[session]?.pause()
        playing = false
        updateKeepAwake()

        if (!stopped.contains(session)) {
            session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
            session.setFocused(false)
            session.setActive(false)
        }

        gecko.visibility = View.INVISIBLE
        progress.visibility = View.GONE
        errorCover.visibility = View.GONE

        panel?.let(container::removeView)

        panel = view
        panelName = name

        container.addView(view, FrameLayout.LayoutParams(-1, -1))
        updateButtons()
    }

    private fun bookmarks(): List<Pair<String, String>> {
        val array = try {
            JSONArray(prefs.getString("bookmarks", "[]"))
        } catch (_: Exception) {
            JSONArray()
        }

        return (0 until array.length()).mapNotNull {
            array.optJSONObject(it)?.let { item ->
                item.optString("url").takeIf(String::isNotBlank)?.let { url ->
                    url to item.optString("title", url)
                }
            }
        }
    }

    private fun saveBookmarks(items: List<Pair<String, String>>) {
        val array = JSONArray()

        items.forEach {
            array.put(
                JSONObject()
                    .put("url", it.first)
                    .put("title", it.second)
            )
        }

        prefs.edit().putString("bookmarks", array.toString()).apply()
        updateButtons()
    }

    private fun toggleBookmark() {
        val url = currentUrl()

        if (Uri.parse(url).scheme !in listOf("http", "https")) {
            toast("Open a website first.")
            return
        }

        val all = bookmarks()

        if (all.any { it.first == url }) {
            AlertDialog.Builder(this)
                .setTitle("Remove bookmark?")
                .setPositiveButton("Remove") { _, _ ->
                    saveBookmarks(all.filterNot { it.first == url })

                    if (panelName == "home") showHome()
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            saveBookmarks(
                all + (
                    url to titles[session].orEmpty()
                        .ifBlank { Uri.parse(url).host ?: url }
                    )
            )

            toast("Bookmark saved")
        }
    }

    private fun showHome() {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(28), dp(32), dp(32))
            setBackgroundColor(Color.rgb(228, 226, 221))
        }

        body.addView(
            label(
                getString(R.string.tv_home_title),
                25,
                Color.DKGRAY
            ).apply {
                gravity = Gravity.CENTER
            }
        )

        body.addView(
            label(
                getString(R.string.tv_saved_sites),
                20,
                Color.DKGRAY
            )
        )

        body.addView(
            label(
                "Select a bookmark to open it. Hold OK to edit its name or remove it.",
                14,
                Color.DKGRAY
            )
        )

        val all = bookmarks()

        if (all.isEmpty()) {
            body.addView(
                label(
                    getString(R.string.tv_no_bookmarks),
                    17,
                    Color.DKGRAY
                )
            )
        }

        val columns = (
            (
                resources.displayMetrics.widthPixels /
                    resources.displayMetrics.density - 64
                ) / 180
            ).toInt().coerceIn(2, 6)

        fun cellLayout() = LinearLayout.LayoutParams(0, dp(156), 1f).apply {
            setMargins(dp(6), dp(10), dp(6), dp(6))
        }

        all.chunked(columns).forEach { group ->
            val row = LinearLayout(this).apply {
                isBaselineAligned = false
            }

            group.forEach { (url, title) ->
                val button = Button(this).apply {
                    text = title.ifBlank { Uri.parse(url).host ?: url }
                    isAllCaps = false
                    textSize = 17f
                    setTextColor(Color.rgb(32, 33, 36))
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = 0
                    minimumHeight = 0
                    setSingleLine(false)
                    setHorizontallyScrolling(false)
                    maxLines = 5
                    ellipsize = TextUtils.TruncateAt.END
                    contentDescription = "$text. Hold OK for bookmark options."
                    background = tileBackground()

                    setOnClickListener {
                        load(url)
                    }

                    setOnLongClickListener {
                        showBookmarkOptions(url, title)
                        true
                    }
                }

                row.addView(button, cellLayout())
            }

            repeat(columns - group.size) {
                // Empty cells keep the same margins and height as occupied cells.
                row.addView(View(this), cellLayout())
            }

            body.addView(row)
        }

        val home = ScrollView(this).apply {
            isFillViewport = true
            addView(body)
        }

        showPanel(home, "home")

        val bookmarks = all.map { it.first }

        address.setAdapter(
            ArrayAdapter(
                this,
                android.R.layout.simple_dropdown_item_1line,
                bookmarks
            )
        )

        history.entriesAsync { recent ->
            if (!closed && panel === home) {
                address.setAdapter(
                    ArrayAdapter(
                        this,
                        android.R.layout.simple_dropdown_item_1line,
                        (bookmarks + recent.take(30).map { it.url }).distinct()
                    )
                )
            }
        }

        address.threshold = 1

        // Keep the pointer available until the address field is selected.
        address.clearFocus()
        findViewById<View>(R.id.tvHomeButton).requestFocus()
    }

    private fun showBookmarkOptions(url: String, title: String) {
        AlertDialog.Builder(this)
            .setTitle(title.ifBlank { Uri.parse(url).host ?: url })
            .setItems(arrayOf("Edit name", "Remove bookmark")) { _, which ->
                if (which == 0) {
                    editBookmarkName(url, title)
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Remove this bookmark?")
                        .setMessage(title.ifBlank { url })
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Remove") { _, _ ->
                            saveBookmarks(bookmarks().filterNot { it.first == url })
                            showHome()
                        }
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun editBookmarkName(url: String, title: String) {
        val input = EditText(this).apply {
            privateImeOptions = "horizontalAlignment=center"
            imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(title.ifBlank { Uri.parse(url).host ?: url })
            textSize = 18f
            maxLines = 4
            setSelectAllOnFocus(true)
        }

        val field = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(input, FrameLayout.LayoutParams(-1, -2))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Edit bookmark name")
            .setView(field)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()

                if (name.isBlank()) {
                    input.error = "Enter a bookmark name."
                    input.requestFocus()
                } else {
                    saveBookmarks(
                        bookmarks().map {
                            if (it.first == url) url to name else it
                        }
                    )
                    dialog.dismiss()
                    showHome()
                }
            }

            input.requestFocus()
            input.selectAll()

            dialog.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            )
        }

        dialog.show()
    }

    private fun showHistory() {
        val body = listBody("History")

        action(body, "Clear history") {
            AlertDialog.Builder(this)
                .setTitle("Clear browsing history?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    history.clear()
                    showHistory()
                }
                .show()
        }

        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        rows.addView(label("Loading history…", 18))
        body.addView(rows)

        val screen = ScrollView(this).apply {
            addView(body)
        }

        showPanel(screen, "history")

        history.entriesAsync { items ->
            if (!closed && panel === screen) {
                rows.removeAllViews()

                if (items.isEmpty()) {
                    rows.addView(label("No browsing history yet.", 18))
                }

                items.forEach { item ->
                    val row = LinearLayout(this)

                    action(
                        row,
                        "${item.title.ifBlank { item.url }}\n${item.url}",
                        1f
                    ) {
                        load(item.url)
                    }

                    action(row, "Remove") {
                        history.remove(item.url)
                        showHistory()
                    }

                    rows.addView(row)
                }
            }
        }
    }

    private fun showDownloads() {
        val body = listBody("Downloads")
        val rows = linkedMapOf<Long, Pair<LinearLayout, TextView>>()

        fun update() {
            val entries = downloads.entries()
            val ids = entries.map { it.id }.toSet()

            rows.keys.filterNot { it in ids }.toList().forEach { id ->
                body.removeView(rows.remove(id)?.first)
            }

            entries.forEach { entry ->
                val status = when (entry.status) {
                    DownloadManager.STATUS_SUCCESSFUL -> "Complete"
                    DownloadManager.STATUS_FAILED -> "Failed / interrupted"
                    else -> "Downloading"
                }

                val text = "$status · ${entry.downloaded} bytes" +
                    if (entry.total > 0) " / ${entry.total}" else ""

                val existing = rows[entry.id]

                if (existing != null) {
                    existing.second.text = text
                } else {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                    }

                    row.addView(label(entry.title, 20))

                    val detail = label(text, 15)
                    row.addView(detail)

                    val controls = LinearLayout(this)

                    action(controls, "Open") {
                        val fresh = downloads.entries()
                            .firstOrNull { it.id == entry.id }

                        if (
                            fresh?.status ==
                            DownloadManager.STATUS_SUCCESSFUL
                        ) {
                            downloads.open(fresh)
                        } else {
                            toast("The download is not complete.")
                        }
                    }

                    action(controls, "Cancel / delete") {
                        AlertDialog.Builder(this)
                            .setTitle("Cancel or delete this download?")
                            .setMessage(entry.title)
                            .setNegativeButton("Keep", null)
                            .setPositiveButton("Delete") { _, _ ->
                                downloads.remove(entry.id)
                                update()
                            }
                            .show()
                    }

                    row.addView(controls)
                    body.addView(row)
                    rows[entry.id] = row to detail
                }
            }
        }

        update()

        if (rows.isEmpty()) {
            body.addView(label("No downloads yet.", 18))
        }

        showPanel(
            ScrollView(this).apply { addView(body) },
            "downloads"
        )

        downloadUpdate = object : Runnable {
            override fun run() {
                if (!closed && panelName == "downloads" && resumed) {
                    update()
                    main.postDelayed(this, 1000)
                }
            }
        }.also {
            main.postDelayed(it, 1000)
        }
    }

    private fun showSettings() {
        val settings = layoutInflater.inflate(
            R.layout.fragment_settings,
            container,
            false
        )

        settings.findViewById<View>(R.id.extensionsButton)
            .setOnClickListener {
                startActivity(Intent(this, ExtensionsActivity::class.java))
            }

        settings.findViewById<View>(R.id.playbackDiagnosticsButton)
            .setOnClickListener {
                showDiagnostics()
            }

        val desktop = settings.findViewById<CheckBox>(R.id.telemetryButton)
        desktop.isChecked = prefs.getBoolean("desktop", false)

        desktop.setOnCheckedChangeListener { _, value ->
            prefs.edit().putBoolean("desktop", value).apply()

            sessions.forEach {
                it.settings.userAgentMode =
                    if (value) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                    else GeckoSessionSettings.USER_AGENT_MODE_MOBILE

                it.settings.viewportMode =
                    if (value) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                    else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            }

            if (
                currentUrl().isNotBlank() &&
                !stopped.contains(session)
            ) {
                session.reload()
            }
        }

        settings.findViewById<View>(R.id.telemetryView)
            .setOnClickListener {
                desktop.toggle()
            }

        settings.findViewById<ImageView>(R.id.ic_lock)
            .setImageResource(R.drawable.ic_lock)

        settings.findViewById<View>(R.id.aboutButton)
            .setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.app_name))
                    .setMessage(
                        "Version ${BuildConfig.VERSION_NAME}\nGeckoView 159\n\n" +
                            "TV browser interface with Mozilla GeckoView.\n" +
                            "Source and license notices are included with the project; " +
                            "Firefox TV source is available under Mozilla Public License 2.0."
                    )
                    .setPositiveButton("OK", null)
                    .show()
            }

        settings.findViewById<View>(R.id.privacyNoticeButton)
            .setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Privacy")
                    .setMessage(
                        "Bookmarks, history, downloads, cookies, and saved crash details are stored " +
                            "on this TV. This app does not send its crash details automatically. " +
                            "Websites and installed extensions have their own privacy policies."
                    )
                    .setNeutralButton("GeckoView privacy") { _, _ ->
                        load("https://www.mozilla.org/privacy/firefox/")
                    }
                    .setPositiveButton("OK", null)
                    .show()
            }

        settings.findViewById<View>(R.id.deleteButton)
            .setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Clear cookies and website data?")
                    .setMessage(
                        "This signs you out of websites. " +
                            "Bookmarks, history, and downloaded files are kept."
                    )
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Clear") { _, _ ->
                        runtime.storageController
                            .clearData(StorageController.ClearFlags.ALL)
                            .accept(
                                { toast("Website data cleared.") },
                                { toast("Could not clear website data.") }
                            )
                    }
                    .show()
            }

        showPanel(settings, "settings")
    }

    private fun showDiagnostics() {
        val body = listBody("Playback diagnostics")
        val report = label("Collecting…", 15)
        body.addView(report)

        var text = ""

        action(body, "Copy report") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(
                    ClipData.newPlainText("TV browser diagnostics", text)
                )

            toast("Report copied.")
        }

        action(body, "Back to settings") {
            showSettings()
        }

        showPanel(
            ScrollView(this).apply { addView(body) },
            "diagnostics"
        )

        val retained = sessions.size
        val stoppedCount = stopped.size

        WORKER.execute {
            text = try {
                val memory = ActivityManager.MemoryInfo()
                val manager = getSystemService(ActivityManager::class.java)
                manager.getMemoryInfo(memory)

                val saved = File(filesDir, "last-content-failure.txt")

                "Retained browser windows: $retained / $MAX_WINDOWS\n" +
                    "Stopped windows: $stoppedCount\n" +
                    "Android low-memory flag: ${memory.lowMemory}\n" +
                    "Available RAM: ${memory.availMem / 1048576} MiB\n" +
                    "Total RAM: ${memory.totalMem / 1048576} MiB\n\n" +
                    "Last website-process failure:\n" +
                    (
                        if (saved.isFile) saved.readText().take(2000)
                        else "None recorded.\n"
                        ) +
                    "\n" +
                    BrowserApp.crashReport(applicationContext) +
                    "\n\n" +
                    CodecReport.collect()
            } catch (error: Exception) {
                "Could not collect report: ${error.message}"
            }

            main.post {
                if (!closed) report.text = text
            }
        }
    }

    private fun navigateBack() {
        when {
            fullscreen -> {
                session.exitFullScreen()
                setFullscreen(false)
            }

            panel != null && currentUrl().isNotBlank() -> showPage()
            panel != null && panelName != "home" -> showHome()

            panel != null -> {
                AlertDialog.Builder(this)
                    .setTitle("Exit browser?")
                    .setNegativeButton("Stay", null)
                    .setPositiveButton("Exit") { _, _ -> finish() }
                    .show()
            }

            stopped.contains(session) -> {
                if (sessions.size > 1) closeChild() else showHome()
            }

            back[session] == true -> session.goBack()
            sessions.size > 1 -> closeChild()
            else -> showHome()
        }
    }

    @Deprecated("TV remote back handling")
    override fun onBackPressed() {
        navigateBack()
    }

    private fun setFullscreen(value: Boolean) {
        fullscreen = value
        pointerInVideo = false

        hold.reset()
        root.pausePointer()

        toolbar.visibility = if (value) View.GONE else View.VISIBLE

        window.decorView.systemUiVisibility =
            if (value) {
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            } else {
                View.SYSTEM_UI_FLAG_FULLSCREEN
            }

        updateKeepAwake()

        if (value) gecko.requestFocus()
    }

    private fun updateKeepAwake() {
        if (resumed && panel == null && (fullscreen || playing)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun nativeTvPage(): Boolean {
        val uri = Uri.parse(currentUrl())
        val host = uri.host.orEmpty().lowercase()

        return (
            host == "youtube.com" ||
                host.endsWith(".youtube.com")
            ) && uri.path.orEmpty().startsWith("/tv")
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::root.isInitialized) return super.dispatchKeyEvent(event)

        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            return super.dispatchKeyEvent(event)
        }

        if (
            panel == null &&
            media[session] != null &&
            event.keyCode in listOf(
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_STOP,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                KeyEvent.KEYCODE_MEDIA_REWIND
            )
        ) {
            if (
                event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0
            ) {
                val active = media.getValue(session)

                when (event.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> active.play()
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> active.pause()
                    KeyEvent.KEYCODE_MEDIA_STOP -> active.stop()
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> active.seekForward()
                    KeyEvent.KEYCODE_MEDIA_REWIND -> active.seekBackward()
                    else -> if (playing) active.pause() else active.play()
                }
            }

            return true
        }

        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (fullscreen) {
                    session.exitFullScreen()
                    setFullscreen(false)
                }

                openKeyboard()
            }

            return true
        }

        val select = event.keyCode in listOf(
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER
        )

        // TV keyboards may float without reporting IME insets.
        // Focused address editing must reach the native field first.
        val keyboard =
            address.hasFocus() ||
                root.keyboardVisible() ||
                event.device?.keyboardType ==
                    android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
                currentFocus?.onCheckIsTextEditor() == true

        if (select && (event.action == KeyEvent.ACTION_UP || event.repeatCount == 0)) {
            val route = when {
                keyboard -> "keyboard"
                fullscreen -> "fullscreen"
                panel == null && nativeTvPage() -> "TV page"
                else -> "cursor"
            }
            Log.i(
                TAG,
                "REMOTE_OK action=${event.action} route=$route " +
                    "focus=${currentFocus?.javaClass?.simpleName}"
            )
        }

        if (fullscreen && !keyboard && select) {
            val action =
                if (event.action == KeyEvent.ACTION_DOWN) {
                    hold.down(event.eventTime, 700)
                } else {
                    hold.up(event.eventTime, 700, event.isCanceled)
                }

            when (action) {
                FullscreenPointerGesture.Action.TOGGLE -> {
                    pointerInVideo = !pointerInVideo
                    root.pausePointer()

                    toast(
                        if (pointerInVideo) "Video pointer on"
                        else "Video remote controls on"
                    )
                }

                FullscreenPointerGesture.Action.CLICK -> {
                    if (pointerInVideo) {
                        root.dispatchSelectClick()
                    } else {
                        val down = KeyEvent(
                            event.downTime,
                            event.eventTime,
                            KeyEvent.ACTION_DOWN,
                            event.keyCode,
                            0
                        )

                        val up = KeyEvent.changeAction(
                            down,
                            KeyEvent.ACTION_UP
                        )

                        gecko.dispatchKeyEvent(down)
                        gecko.dispatchKeyEvent(up)
                    }
                }

                else -> Unit
            }

            return true
        }

        return keys.dispatch(
            event,
            event.action,
            event.keyCode,
            event.repeatCount,
            keyboard,
            panel == null && (
                nativeTvPage() ||
                    fullscreen && !pointerInVideo
                ),
            !fullscreen || pointerInVideo,
            { root.handleRemoteKey(it) },
            {
                if (panel == null && !stopped.contains(session)) {
                    gecko.dispatchKeyEvent(it)
                } else {
                    false
                }
            },
            { super.dispatchKeyEvent(it) },
            { root.pausePointer() }
        )
    }

    private fun openKeyboard() {
        address.requestFocus()
        address.selectAll()

        val original = address.text.toString()

        address.post {
            getSystemService(InputMethodManager::class.java)
                .showSoftInput(
                    address,
                    InputMethodManager.SHOW_IMPLICIT
                )

            if (
                address.hasFocus() &&
                address.text.toString() == original
            ) {
                address.selectAll()
            }

            address.postDelayed({
                // Do not select over replacement text already being typed.
                if (
                    address.hasFocus() &&
                    address.text.toString() == original
                ) {
                    address.selectAll()
                }
            }, 180)
        }
    }

    private fun configureTvKeyboard(info: EditorInfo) {
        val options = info.privateImeOptions.orEmpty()
            .split(',', ';')
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("horizontalAlignment=") }
        info.privateImeOptions = (options + "horizontalAlignment=center").joinToString(",")
        info.imeOptions = info.imeOptions or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI

        // TV keyboards support the native text/email/password variants most reliably.
        // Preserve the input class, flags, action, and password protection.
        if ((info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT) {
            val variation = when (info.inputType and InputType.TYPE_MASK_VARIATION) {
                InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT -> InputType.TYPE_TEXT_VARIATION_NORMAL
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> InputType.TYPE_TEXT_VARIATION_PASSWORD
                else -> info.inputType and InputType.TYPE_MASK_VARIATION
            }
            info.inputType = (info.inputType and InputType.TYPE_MASK_VARIATION.inv()) or variation
        }
    }

    private fun scrollWebsite(x: Float, y: Float, dx: Int, dy: Int): Boolean {
        if (gecko.width < 3 || gecko.height < 3) return false
        val inset = minOf(dp(96).toFloat(), gecko.height / 3f)
        val factor = session.panZoomController.scrollFactor.coerceAtLeast(1f)
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x.coerceIn(1f, gecko.width - 1f)
            // Fixed site headers/navigation can cover the very edge of the page.
            this.y = y.coerceIn(inset, gecko.height - inset)
            setAxisValue(MotionEvent.AXIS_HSCROLL, -dx.toFloat() / factor)
            setAxisValue(MotionEvent.AXIS_VSCROLL, -dy.toFloat() / factor)
        }
        val pointer = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val now = SystemClock.uptimeMillis()
        val wheel = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL, 1,
            arrayOf(pointer), arrayOf(coords), 0, 0,
            1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        )
        return try {
            // Gecko hit-tests wheel input, including nested panels and iframes.
            gecko.onGenericMotionEvent(wheel)
        } finally {
            wheel.recycle()
        }
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(address.windowToken, 0)

        address.clearFocus()
    }

    private fun externalLink(url: String) {
        AlertDialog.Builder(this)
            .setTitle("Open another app?")
            .setMessage(Uri.parse(url).scheme ?: "External link")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Open") { _, _ ->
                try {
                    val intent =
                        if (url.startsWith("intent:")) {
                            Intent.parseUri(
                                url,
                                Intent.URI_INTENT_SCHEME
                            )
                        } else {
                            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        }

                    intent.component = null
                    intent.selector = null
                    intent.addCategory(Intent.CATEGORY_BROWSABLE)

                    startActivity(intent)
                } catch (_: Exception) {
                    toast("No installed app can open this link.")
                }
            }
            .show()
    }

    private fun handleIntent(intent: Intent?): Boolean {
        val text = when (intent?.action) {
            Intent.ACTION_VIEW -> {
                intent.dataString?.takeIf {
                    Uri.parse(it).scheme in listOf("http", "https")
                }
            }

            Intent.ACTION_SEND -> {
                intent.getStringExtra(Intent.EXTRA_TEXT)
                    ?.let(::addressOrSearch)
            }

            else -> null
        }

        if (text.isNullOrBlank()) return false

        load(text)
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        // The activity uses singleTask. When the user relaunches Firefox TV
        // from the launcher, Android can deliver MAIN here instead of creating
        // a new Activity. Return to the bookmarks homepage in that case.
        if (!handleIntent(intent) && intent.action == Intent.ACTION_MAIN) {
            // Reopened within 8 seconds of leaving: stay on the last page.
            if (!reopenedQuickly()) showHome()
        }
    }

    override fun onResume() {
        super.onResume()

        resumed = true
        pausedForBackground = false
        // Only prewarm from the native home screen. When a page is already open,
        // do not allocate an extra content process just because the app resumed.
        if (deferredVisit == null && currentUrl().isBlank()) {
            BrowserApp.warmUpIfMemoryAllows(this, "activity-resume-home")
        }
        resetRemoteControls()
        extensionPermissions.attach()
        val deferred = deferredVisit
        deferredVisit = null
        if (deferred != null) visit(deferred.first, deferred.second)
        else if (::gecko.isInitialized && panel == null) showPage()

        if (panelName == "downloads") showDownloads()

        restorePageInputFocus()
        updateKeepAwake()
    }

    private fun resetRemoteControls() {
        keys.reset()
        hold.reset()
        if (::root.isInitialized) root.resetRemoteInput()
    }

    private fun rememberPageInputFocus() {
        restorePageFocus = panel == null && ::gecko.isInitialized && gecko.hasFocus()
    }

    private fun restorePageInputFocus() {
        root.post {
            if (closed || !resumed || !hasWindowFocus()) return@post
            if (panel != null || sessions.isEmpty() || stopped.contains(session)) {
                restorePageFocus = false
                return@post
            }

            val requestPageFocus = restorePageFocus
            restorePageFocus = false

            // Preserve native address editing, dialogs, and an open TV keyboard.
            if (requestPageFocus &&
                !address.hasFocus() &&
                (currentFocus == null || gecko.hasFocus()) &&
                !root.keyboardVisible() &&
                permissionDialogs.isEmpty()
            ) {
                gecko.requestFocus()
            }

            session.setFocused(gecko.hasFocus())
            Log.i(
                TAG,
                "INPUT_RESUME page=true geckoFocus=${gecko.hasFocus()} " +
                    "keyboard=${root.keyboardVisible()}"
            )
        }
    }

    override fun onPause() {
        rememberPageInputFocus()
        resumed = false
        pausedForBackground = true
        extensionPermissions.detach()

        resetRemoteControls()

        downloadUpdate?.let(main::removeCallbacks)

        media[session]?.pause()
        playing = false

        if (!stopped.contains(session)) {
            session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
            session.setFocused(false)
            session.setActive(false)
        }

        updateKeepAwake()
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            lastLeftAt = SystemClock.elapsedRealtime()
            lastLeftUrl = if (sessions.isNotEmpty()) currentUrl() else ""
        }

        super.onStop()
    }

    private fun reopenedQuickly(): Boolean {
        val left = lastLeftAt

        return left != 0L &&
            SystemClock.elapsedRealtime() - left < RETURN_HOME_AFTER_MS
    }

    override fun onSaveInstanceState(out: Bundle) {
        if (panel == null && currentUrl().isNotBlank()) {
            out.putString("page", currentUrl())
        }

        super.onSaveInstanceState(out)
    }

    /** Only browser panels are discarded here; external file pickers keep their session. */
    private fun releaseHiddenPage() {
        if (panel == null || sessions.isEmpty() || stopped.contains(session)) return
        if (permissionDialogs.isNotEmpty()) return

        try {
            // Closing a session must never interrupt a running download.
            if (
                downloads.entries().any {
                    it.status in listOf(
                        DownloadManager.STATUS_RUNNING,
                        DownloadManager.STATUS_PENDING,
                        DownloadManager.STATUS_PAUSED
                    )
                }
            ) {
                return
            }

            val current = session
            stopped.add(current)
            backgroundDiscards.add(current)
            current.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
            current.setFocused(false)
            current.setActive(false)
            gecko.releaseSession()

            if (current.isOpen) current.close()

            loading = false

            Log.i(
                TAG,
                "Released hidden page after memory warning; restore deferred until visible"
            )
        } catch (error: Exception) {
            Log.w(TAG, "Hidden page could not be released", error)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        val memory = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        Log.i(
            TAG,
            "MEMORY_TRIM level=$level lowMemory=${memory.lowMemory} " +
                "available=${memory.availMem / 1048576}MiB"
        )

        if (
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            releaseBackgroundWindows()
            releaseHiddenPage()

            if (::root.isInitialized && sessions.isNotEmpty()) {
                updateButtons()
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "MEMORY_LOW callback received")
        releaseBackgroundWindows()
        releaseHiddenPage()

        if (::root.isInitialized && sessions.isNotEmpty()) {
            updateButtons()
        }
    }

    override fun onDestroy() {
        closed = true
        resetRemoteControls()
        if (::root.isInitialized) root.onInputWindowFocusChanged = null
        deferredVisit = null
        main.removeCallbacksAndMessages(null)
        prompts.close()

        permissionDialogs.toMap().forEach { (dialog, cancel) ->
            cancel()
            dialog.dismiss()
        }

        if (::gecko.isInitialized) gecko.releaseSession()

        sessions.forEach {
            if (it.isOpen) it.close()
        }

        sessions.clear()
        super.onDestroy()
    }

    private fun dp(value: Int) =
        (value * resources.displayMetrics.density).toInt()

    private fun addressOrSearch(text: String) =
        if (SmartAddress.isAddress(text)) {
            SmartAddress.normalize(text)
        } else {
            "https://www.google.com/search?q=${Uri.encode(text)}"
        }

    private fun label(
        value: String,
        size: Int,
        color: Int = Color.WHITE
    ) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun listBody(title: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(16), dp(24), dp(24))
        setBackgroundColor(Color.rgb(42, 44, 50))
        addView(label(title, 30))
    }

    private fun action(
        parent: LinearLayout,
        title: String,
        weight: Float = 0f,
        run: () -> Unit
    ) {
        parent.addView(
            Button(this).apply {
                text = title
                isAllCaps = false
                textSize = 17f
                setOnClickListener { run() }
            },
            LinearLayout.LayoutParams(
                if (weight > 0) 0 else -2,
                -2,
                weight
            )
        )
    }

    private fun tileBackground(): StateListDrawable {
        fun shape(color: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(8).toFloat()
        }

        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                shape(Color.rgb(180, 210, 240))
            )
            addState(
                intArrayOf(android.R.attr.state_focused),
                shape(Color.rgb(180, 210, 240))
            )
            addState(intArrayOf(), shape(Color.WHITE))
        }
    }

    private fun toast(text: String) =
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val TAG = "TVBrowser"

        // Website popups and extra windows are always blocked.
        private const val MAX_WINDOWS = 1

        private val WORKER = Executors.newSingleThreadExecutor()

        // If the browser is reopened within this time after it was left (closed or
        // backed out of by accident), it returns to the last page instead of showing
        // the bookmarks homepage.
        private const val RETURN_HOME_AFTER_MS = 8000L

        // Kept in the companion so they survive the activity being closed and
        // recreated while the app process is still alive.
        @Volatile private var lastLeftAt = 0L
        @Volatile private var lastLeftUrl = ""
    }
}
