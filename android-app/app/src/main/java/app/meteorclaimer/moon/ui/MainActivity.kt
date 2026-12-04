package app.meteorclaimer.moon.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import app.meteorclaimer.moon.R
import app.meteorclaimer.moon.core.NearMoonMath
import app.meteorclaimer.moon.core.SecurityAudit
import app.meteorclaimer.moon.core.ServiceLocator
import app.meteorclaimer.moon.core.WalletAccount
import app.meteorclaimer.moon.engine.ClaimEngine
import app.meteorclaimer.moon.engine.ClaimForegroundService
import app.meteorclaimer.moon.engine.ClaimScheduler
import app.meteorclaimer.moon.engine.HotAutomationJs
import app.meteorclaimer.moon.engine.MeteorAutomationJs
import app.meteorclaimer.moon.engine.WebViewProfileHelper
import app.meteorclaimer.moon.update.AppUpdater
import app.meteorclaimer.moon.update.UpdateHost
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity(), UpdateHost {
    private lateinit var uiWebViewContainer: FrameLayout
    private lateinit var bootSplash: View
    private lateinit var overlayContainer: LinearLayout
    private lateinit var overlayTopBar: LinearLayout
    private lateinit var vbTitle: TextView
    private lateinit var vbSubtitle: TextView
    private lateinit var vbReloadBtn: Button
    private lateinit var vbHarvestBtn: Button
    private lateinit var vbDoneBtn: Button
    private lateinit var vbProgress: ProgressBar
    private lateinit var vaultWebViewContainer: FrameLayout
    private lateinit var lockShieldOverlay: LinearLayout
    private lateinit var lockUnlockBtn: Button
    private lateinit var bridge: AndroidBridge

    private var uiWebView: WebView? = null
    private var vaultWebView: WebView? = null

    private var activeBrowserWalletId: String? = null
    private var activeBrowserProfileGen: Int = 0
    private var enableSessionOnClose: Boolean = false

    /** What the Vault Browser's main button says now: Save 24/7 & Close, or Cancel. */
    private var doneButtonSaves: Boolean = false
    private var passwordDialog: AlertDialog? = null

    /**
     * Eclipse opening a key's Meteor vault in the Vault Browser with the password that it made up for that vault, which the
     * user has never seen. A new one each time the Vault Browser opens.
     */
    private class VaultAutoUnlock(
        /** The user proved who they are before the Vault Browser opened. A phone without a screen lock can't ask that. */
        val userVerified: Boolean,
    ) {
        /** Kept only while the Vault Browser is open, and never logged. */
        var password: String? = null
        var deriving = false
        var clicks = 0
        var misses = 0

        /** What the unlock script said last, which tells whether Eclipse or the user opened the vault. */
        var lastState: String? = null

        /** Why Eclipse stopped trying, in the words of the Vault Browser's subtitle. */
        var stoppedBecause: String? = null
    }

    private var autoUnlock = VaultAutoUnlock(userVerified = false)
    private var staleProfilesDeleted = false
    private var lastTopDp: Float = 0f
    private var lastBottomDp: Float = 0f

    private var backgroundedAtMs: Long = 0L
    private var isVaultLocked: Boolean = false
    private var suppressNextBackgroundLock: Boolean = false
    private var pendingCredSuccess: (() -> Unit)? = null
    private var pendingCredError: ((String) -> Unit)? = null

    private val sessionPollHandler = Handler(Looper.getMainLooper())
    private val sessionPollRunnable = object : Runnable {
        override fun run() {
            if (overlayContainer.visibility == View.VISIBLE && vaultWebView != null) {
                pollVaultSessionOnce()
                sessionPollHandler.postDelayed(this, SESSION_POLL_MS)
            }
        }
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val statePushScheduled = AtomicBoolean(false)
    private val storeListener = { pushStateToUi() }
    private val updateListener: () -> Unit = { pushStateToUi() }

    /** Set when a notification asks for the update sheet; opened once the UI page has loaded. */
    private var pendingOpenUpdateSheet = false
    private var uiPageReady = false

    /** Last "covered by a native overlay" state sent to the page; null until the page has heard it. */
    private var uiCoveredSent: Boolean? = null

    /** Every native label with its sp size, to re-apply when the font or display size changes. */
    private var nativeLabels: List<Pair<TextView, Float>> = emptyList()

    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pushStateToUi()
    }

    private val credentialLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val okCb = pendingCredSuccess
        val errCb = pendingCredError
        pendingCredSuccess = null
        pendingCredError = null
        onIdentityPromptEnded(passed = result.resultCode == Activity.RESULT_OK)
        if (result.resultCode == Activity.RESULT_OK) {
            okCb?.invoke()
        } else {
            errCb?.invoke("Authentication canceled")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // boot_splash draws the identical 160dp disc, so drop the system splash without its fade-out dip.
            splashScreen.setOnExitAnimationListener { view -> view.remove() }
        }
        // Enforce FLAG_SECURE before inflating views; async settings check refines if explicitly disabled
        applyScreenShield(true)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        setContentView(R.layout.activity_main)
        nativeLabels = findViewById<ViewGroup>(R.id.root_container).descendants
            .filterIsInstance<TextView>().map { it to spSizeOf(it) }.toList()

        ServiceLocator.init(applicationContext)
        ClaimForegroundService.ensureChannels(applicationContext) // includes the "App updates" channel

        uiWebViewContainer = findViewById(R.id.ui_webview_container)
        bootSplash = findViewById(R.id.boot_splash)
        overlayContainer = findViewById(R.id.vault_browser_overlay)
        overlayTopBar = findViewById(R.id.vault_browser_topbar)
        vbTitle = findViewById(R.id.vb_title)
        vbSubtitle = findViewById(R.id.vb_subtitle)
        vbReloadBtn = findViewById(R.id.vb_reload_btn)
        vbHarvestBtn = findViewById(R.id.vb_harvest_btn)
        vbDoneBtn = findViewById(R.id.vb_done_btn)
        vbProgress = findViewById(R.id.vb_progress)
        vaultWebViewContainer = findViewById(R.id.vault_webview_container)
        lockShieldOverlay = findViewById(R.id.lock_shield_overlay)
        lockUnlockBtn = findViewById(R.id.lock_unlock_btn)

        bridge = AndroidBridge(this, ::pushStateToUi)
        setupVaultBrowserControls()
        setupLockOverlayControls()
        setupInsets()
        setupBackNavigation()

        ServiceLocator.store.addListener(storeListener)
        AppUpdater.addListener(updateListener)
        handleUpdateIntent(intent)

        // Defer WebView creation until after Frame #1 renders so startup cannot block or timeout
        uiWebViewContainer.post { ensureUiWebView() }

        // Pre-warm RAM caches & hardware checks off main thread so subsequent taps take < 1 ms
        ioScope.launch {
            val settings = ServiceLocator.store.getSettings()
            val wallets = ServiceLocator.store.getWallets()
            ServiceLocator.store.getClaims()
            ServiceLocator.store.getLogs()
            ServiceLocator.crypto.getHardwareLevel()
            SecurityAudit.isApkSignatureValid(applicationContext)
            SecurityAudit.isRootIndicatorPresent()

            val hasAutoWallets = wallets.any { it.autoClaimEnabled }
            val hasSignIns = wallets.any { it.authMode != WalletAccount.AUTH_NONE } // also those where 24/7 is paused

            runOnUiThread {
                applyScreenShield(settings.screenShieldEnabled)
                if (settings.biometricLockEnabled && DeviceAuthHelper.isDeviceSecure(this@MainActivity) && hasSignIns) {
                    showLockOverlay(triggerAuth = true)
                }
            }

            if (settings.watcherEnabled && hasAutoWallets) {
                runCatching {
                    ClaimForegroundService.start(applicationContext, ClaimForegroundService.ACTION_START)
                }
            }
            bridge.resumePendingProvisioningIfNeeded()
        }
    }

    fun applyScreenShield(enabled: Boolean) {
        runOnUiThread {
            if (enabled) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    fun markSystemPromptLaunched() {
        suppressNextBackgroundLock = true
    }

    /**
     * Android mostly draws the biometric prompt over the app without pausing it. Then the next return to the app isn't the one
     * from the prompt and must lock as usual. The same goes for a prompt that ended because the user left the app.
     */
    fun onIdentityPromptEnded(passed: Boolean) {
        if (!passed || lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) suppressNextBackgroundLock = false
    }

    @Suppress("DEPRECATION")
    fun launchConfirmDeviceCredential(
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val intent = km?.createConfirmDeviceCredentialIntent(title, subtitle)
        if (intent == null) {
            onError("Device PIN/pattern is not configured")
            return
        }
        pendingCredSuccess = onSuccess
        pendingCredError = onError
        markSystemPromptLaunched()
        runCatching {
            credentialLauncher.launch(intent)
        }.onFailure {
            pendingCredSuccess = null
            pendingCredError = null
            onIdentityPromptEnded(passed = false)
            onError("Could not launch lock verification")
        }
    }

    private fun setupLockOverlayControls() {
        lockUnlockBtn.setOnClickListener {
            triggerUnlockPrompt()
        }
    }

    private fun showLockOverlay(triggerAuth: Boolean) {
        if (!DeviceAuthHelper.isDeviceSecure(this)) return
        // A dialog has a window of its own, which would stay on top of the lock.
        dismissPasswordDialog()
        isVaultLocked = true
        lockShieldOverlay.visibility = View.VISIBLE
        syncUiCovered()
        if (triggerAuth) {
            triggerUnlockPrompt()
        }
    }

    fun lockVaultManually() {
        runOnUiThread {
            if (!DeviceAuthHelper.isDeviceSecure(this)) {
                notifyUiToast("Set a device PIN or biometric in Android Settings first", isError = true)
                return@runOnUiThread
            }
            showLockOverlay(triggerAuth = true)
        }
    }

    private fun triggerUnlockPrompt() {
        DeviceAuthHelper.authenticate(
            activity = this,
            title = "Unlock Eclipse Vault",
            subtitle = "Verify identity to view vaults and settings",
            onSuccess = {
                isVaultLocked = false
                lockShieldOverlay.visibility = View.GONE
                syncUiCovered()
                pushStateToUi()
            },
            onError = {
                // Keep lock overlay visible until user unlocks cleanly
            },
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureUiWebView() {
        if (isFinishing || isDestroyed || uiWebView != null) return

        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(0xFF05060B.toInt())
            filterTouchesWhenObscured = true
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            // The UI draws its own pull-to-refresh; native glow/stretch would fight it.
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                saveFormData = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                useWideViewPort = true
                loadWithOverviewMode = true
                safeBrowsingEnabled = false
                // Follow Android's font size. Set explicitly so onConfigurationChanged can update it.
                textZoom = textZoomFor(resources.configuration)
                // WebView raises sizes under 8px before it zooms them, which breaks the caps in styles.css.
                minimumFontSize = 1
            }
            addJavascriptInterface(bridge, "AndroidBridge")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                    Log.i("MeteorUI", "[JS:${cm.lineNumber()}] ${cm.message()}")
                    return super.onConsoleMessage(cm)
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url
                    return !(u?.scheme == "https" && u.host == "appassets.local")
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val uri = request.url
                    if (uri.scheme == "https" && uri.host == "appassets.local") {
                        val rawPath = uri.path.orEmpty().removePrefix("/")
                        val cleanRelPath = if (rawPath == "ui" || rawPath == "ui/") {
                            "index.html"
                        } else {
                            rawPath.removePrefix("ui/")
                        }
                        if (cleanRelPath.isEmpty() || cleanRelPath.contains("..") || cleanRelPath.contains("\\")) {
                            return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), "".byteInputStream())
                        }
                        val mime = when {
                            cleanRelPath.endsWith(".html") -> "text/html"
                            cleanRelPath.endsWith(".css") -> "text/css"
                            cleanRelPath.endsWith(".js") -> "application/javascript"
                            cleanRelPath.endsWith(".svg") -> "image/svg+xml"
                            cleanRelPath.endsWith(".woff2") -> "font/woff2"
                            cleanRelPath.endsWith(".woff") -> "font/woff"
                            cleanRelPath.endsWith(".png") -> "image/png"
                            cleanRelPath.endsWith(".txt") -> "text/plain"
                            else -> "application/octet-stream"
                        }
                        return try {
                            WebResourceResponse(mime, "UTF-8", assets.open("ui/$cleanRelPath"))
                        } catch (_: Exception) {
                            WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), "".byteInputStream())
                        }
                    }
                    return null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    Log.i("MeteorUI", "UI ready: $url")
                    uiPageReady = true
                    pushTextZoomToUi()
                    pushInsetsToUi()
                    pushStateToUi()
                    openUpdateSheetIfRequested()
                    syncUiCovered(force = true)
                    deleteStaleProfilesOnce()
                    if (bootSplash.visibility == View.VISIBLE) {
                        bootSplash.animate()
                            .alpha(0f)
                            .setDuration(160)
                            .withEndAction { bootSplash.visibility = View.GONE }
                            .start()
                    }
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    Log.w("MeteorUI", "UI WebView render process gone (didCrash=${detail?.didCrash()}); recovering")
                    destroyUiWebView()
                    uiWebViewContainer.post { ensureUiWebView() }
                    return true
                }
            }
        }

        uiWebView = wv
        uiWebViewContainer.removeAllViews()
        uiWebViewContainer.addView(wv)
        wv.loadUrl("https://appassets.local/ui/index.html")
    }

    private fun destroyUiWebView() {
        val current = uiWebView ?: return
        uiWebView = null
        uiPageReady = false
        uiCoveredSent = null
        uiWebViewContainer.removeView(current)
        runCatching {
            current.stopLoading()
            current.destroy()
        }
    }

    private fun setupVaultBrowserControls() {
        vbReloadBtn.setOnClickListener {
            performHaptic("light")
            // A fresh page gets a fresh try, unless Meteor has refused Eclipse's password already.
            autoUnlock.run {
                if (lastState != "unlock_rejected") {
                    clicks = 0
                    misses = 0
                    stoppedBecause = null
                }
            }
            vaultWebView?.reload()
        }

        vbHarvestBtn.setOnClickListener {
            performHaptic("light")
            val wid = activeBrowserWalletId
            val w = wid?.let { id -> ServiceLocator.store.getWallets().firstOrNull { it.id == id } }
            val script = if (w?.protocol == WalletAccount.PROTOCOL_HOT) {
                HotAutomationJs.buildClickClaimScript()
            } else {
                MeteorAutomationJs.buildClickHarvestScript()
            }
            vaultWebView?.evaluateJavascript(script, null)
        }

        vbDoneBtn.setOnClickListener {
            performHaptic("medium")
            saveSessionAndCloseOverlay(tappedSave = doneButtonSaves)
        }
    }

    /** Waits for the UI page, because working with profiles loads Chromium and that would hold up the app's start. */
    private fun deleteStaleProfilesOnce() {
        if (staleProfilesDeleted) return
        staleProfilesDeleted = true
        ioScope.launch {
            ServiceLocator.store.getWallets() // read from disk here if need be, rather than on the main thread
            runOnUiThread {
                WebViewProfileHelper.deleteStaleProfiles(applicationContext, ServiceLocator.store.getWallets())
            }
        }
    }

    /** Null if the wallet's own profile didn't open, see [WebViewProfileHelper.applyWalletProfile]. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createVaultWebView(wallet: WalletAccount): WebView? {
        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(0xFF070A10.toInt())
            filterTouchesWhenObscured = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                saveFormData = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                useWideViewPort = true
                loadWithOverviewMode = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
        }
        if (!WebViewProfileHelper.applyWalletProfile(wv, wallet)) {
            wv.destroy()
            return null
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

        val protoName = if (wallet.protocol == WalletAccount.PROTOCOL_HOT) "HOT Wallet" else "Meteor"
        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                vbProgress.progress = newProgress
                vbProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString()
                if (!SecurityAudit.isAllowedVaultUrl(wallet.protocol, url)) {
                    vbSubtitle.text = "Blocked link outside $protoName"
                    vbSubtitle.setTextColor(0xFFFB7185.toInt())
                    return true
                }
                return false
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
                if (SecurityAudit.isAllowedVaultUrl(wallet.protocol, error?.url)) {
                    vbSubtitle.text = "Blocked untrusted TLS certificate"
                    vbSubtitle.setTextColor(0xFFFB7185.toInt())
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                pollVaultSessionOnce()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                Log.w("MeteorUI", "Vault Browser render process gone; closing overlay")
                closeVaultBrowserOverlay()
                return true
            }
        }
        return wv
    }

    private fun setupInsets() {
        val root = findViewById<View>(R.id.root_container)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val statusTopPx = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val navBottomPx = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()).bottom
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            lastTopDp = statusTopPx / density
            lastBottomDp = navBottomPx / density

            overlayTopBar.setPadding(
                overlayTopBar.paddingLeft,
                statusTopPx + (10 * density).toInt(),
                overlayTopBar.paddingRight,
                (10 * density).toInt(),
            )
            uiWebView?.post {
                uiWebView?.evaluateJavascript(
                    "window.__setAndroidInsets && window.__setAndroidInsets($lastTopDp, $lastBottomDp);",
                    null,
                )
            }
            insets
        }
    }

    private fun pushInsetsToUi() {
        val wv = uiWebView ?: return
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val rootInsets = ViewCompat.getRootWindowInsets(findViewById(R.id.root_container))
        val topDp = if (rootInsets != null) rootInsets.getInsets(WindowInsetsCompat.Type.statusBars()).top / density else lastTopDp
        val bottomDp = if (rootInsets != null) rootInsets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom / density else lastBottomDp
        wv.evaluateJavascript("window.__setAndroidInsets && window.__setAndroidInsets($topDp, $bottomDp);", null)
    }

    /**
     * Called whenever a native overlay (the lock screen or the wallet sign-in browser) opens or closes.
     * While one covers the page, the page stops its timers and animations. Sends the page only changes
     * unless [force] is set.
     */
    private fun syncUiCovered(force: Boolean = false) {
        val locked = lockShieldOverlay.visibility == View.VISIBLE
        val covered = locked || overlayContainer.visibility == View.VISIBLE
        // Screen readers still read views that are only drawn over, such as the wallets behind the lock.
        hideFromScreenReaders(uiWebViewContainer, covered)
        hideFromScreenReaders(overlayContainer, locked)
        val wv = uiWebView ?: return
        if (!uiPageReady) return
        if (!force && covered == uiCoveredSent) return
        uiCoveredSent = covered
        wv.evaluateJavascript("window.__setUiCovered && window.__setUiCovered($covered);", null)
    }

    private fun hideFromScreenReaders(view: View, hide: Boolean) {
        view.importantForAccessibility =
            if (hide) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    private fun textZoomFor(config: Configuration): Int = (config.fontScale * 100f).roundToInt().coerceIn(50, 300)

    /** The page caps its top bar, dial and dock text by this, since those have no room to grow. */
    private fun pushTextZoomToUi() {
        val wv = uiWebView ?: return
        if (!uiPageReady) return
        wv.evaluateJavascript("window.__setTextZoom && window.__setTextZoom(${wv.settings.textZoom / 100.0});", null)
    }

    private fun spSizeOf(label: TextView): Float {
        val metrics = resources.displayMetrics
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ scales large text less, so dividing by one factor doesn't give the sp back.
            return TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, label.textSize, metrics)
        }
        @Suppress("DEPRECATION")
        return label.textSize / metrics.scaledDensity
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (lockShieldOverlay.visibility == View.VISIBLE) {
                        // The unlock prompt handles its own back press. Back on the lock screen itself
                        // leaves the app, as on any other first screen; Unlock stays one tap away.
                        moveTaskToBack(true)
                        return
                    }
                    if (overlayContainer.visibility == View.VISIBLE) {
                        val vwv = vaultWebView
                        if (vwv != null && vwv.canGoBack()) {
                            vwv.goBack()
                        } else {
                            saveSessionAndCloseOverlay(tappedSave = false)
                        }
                    } else {
                        val wv = uiWebView
                        if (wv != null) {
                            wv.evaluateJavascript("(window.__closeAnyOpenSheet && window.__closeAnyOpenSheet()) ? '1' : '0'") { res ->
                                if (res != "\"1\"") {
                                    isEnabled = false
                                    onBackPressedDispatcher.onBackPressed()
                                    isEnabled = true
                                }
                            }
                        } else {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                }
            },
        )
    }

    private data class VerifiedSessionInfo(
        val loggedIn: Boolean,
        val locked: Boolean,
        /** Meteor keeps this vault without a password and opens it by itself. */
        val noPassword: Boolean,
        val accountId: String?,
        val allAccounts: Set<String>,
    )

    private fun parseSessionResult(raw: String?): VerifiedSessionInfo {
        return try {
            val json = if (raw == null || raw == "null") "{}" else JSONObject("{\"v\":$raw}").getString("v")
            val obj = JSONObject(json)
            val loggedIn = obj.optBoolean("loggedIn", false)
            val locked = obj.optBoolean("locked", false)
            val rawAccount = if (obj.isNull("accountId")) "" else obj.optString("accountId", "").trim().lowercase()
            val accountId = if (rawAccount.isEmpty() || rawAccount == "null") null else rawAccount
            val arr = obj.optJSONArray("allAccounts")
            val set = buildSet {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        if (arr.isNull(i)) continue
                        val s = arr.optString(i, "").trim().lowercase()
                        if (s.isNotEmpty() && s != "null") add(s)
                    }
                }
            }
            VerifiedSessionInfo(
                loggedIn = loggedIn,
                locked = locked,
                noPassword = obj.optBoolean("noPassword", false),
                accountId = accountId,
                allAccounts = set,
            )
        } catch (_: Exception) {
            VerifiedSessionInfo(loggedIn = false, locked = false, noPassword = false, accountId = null, allAccounts = emptySet())
        }
    }

    private fun isSessionMatchingWallet(wallet: WalletAccount, res: VerifiedSessionInfo): Boolean {
        if (!res.loggedIn) return false
        val expected = wallet.accountId.lowercase()
        if (res.accountId == expected) return true
        // Meteor harvests for the account that is selected, so it isn't enough that the vault holds the right one too.
        if (wallet.protocol != WalletAccount.PROTOCOL_HOT) return false
        // HOT Wallet stores encrypted session immediately before account-prefixed cache keys appear
        return expected in res.allAccounts || (res.accountId == null && res.allAccounts.isEmpty())
    }

    private fun verifyScriptFor(wallet: WalletAccount): String =
        if (wallet.protocol == WalletAccount.PROTOCOL_HOT) {
            HotAutomationJs.buildVerifySessionScript()
        } else {
            MeteorAutomationJs.buildVerifySessionScript()
        }

    /**
     * The wallet whose Vault Browser is open. If it was reset or removed since, this closes the browser and returns null:
     * the page would go on using a profile that is being erased, and a sign-in there would be lost.
     */
    private fun walletInBrowserOrClose(): WalletAccount? {
        val wallet = ServiceLocator.store.getWallets().firstOrNull { it.id == activeBrowserWalletId }
        if (wallet != null && wallet.profileGen == activeBrowserProfileGen) return wallet
        closeVaultBrowserOverlay()
        if (wallet != null) notifyUiToast("${wallet.name} was reset in the meantime — open its Vault again", isError = true)
        return null
    }

    private fun pollVaultSessionOnce() {
        val wv = vaultWebView ?: return
        val wid = activeBrowserWalletId ?: return
        val wallet = walletInBrowserOrClose() ?: return
        val expected = wallet.accountId.lowercase()

        wv.evaluateJavascript(verifyScriptFor(wallet)) { raw ->
            if (activeBrowserWalletId != wid || vaultWebView == null) return@evaluateJavascript
            val res = parseSessionResult(raw)
            val matching = isSessionMatchingWallet(wallet, res)
            doneButtonSaves = matching
            when {
                matching -> {
                    vbSubtitle.text = "✓ Signed in · $expected"
                    vbSubtitle.setTextColor(0xFF34D399.toInt())
                    vbHarvestBtn.text = if (wallet.protocol == WalletAccount.PROTOCOL_HOT) "Claim HOT" else "Harvest"
                    vbHarvestBtn.visibility = View.VISIBLE
                    vbDoneBtn.text = "Save 24/7 & Close"
                    vbDoneBtn.setBackgroundResource(R.drawable.bg_pill_pearl)
                    vbDoneBtn.setTextColor(0xFF07090D.toInt())
                }
                else -> {
                    // Eclipse made up the password of a key's vault, so the user can't unlock it, and needn't: Eclipse does.
                    val eclipseUnlocks = res.locked && wallet.protocol == WalletAccount.PROTOCOL_MOON &&
                        wallet.authMode == WalletAccount.AUTH_KEY
                    if (eclipseUnlocks) {
                        showAutoUnlockStatus()
                    } else {
                        vbSubtitle.text = when {
                            res.loggedIn -> "⚠ Signed into ${res.accountId ?: "other"} (need $expected)"
                            res.locked -> "Locked · enter your Meteor password"
                            else -> "Sign in to $expected to enable 24/7"
                        }
                        vbSubtitle.setTextColor((if (res.loggedIn || res.locked) 0xFFFBBF24 else 0xFF8FA2BE).toInt())
                    }
                    vbHarvestBtn.visibility = View.GONE
                    vbDoneBtn.text = "Cancel"
                    vbDoneBtn.setBackgroundResource(R.drawable.bg_pill_glass)
                    vbDoneBtn.setTextColor(0xFFF6F8FC.toInt())
                    if (eclipseUnlocks) tryAutoUnlock(wv, wallet)
                }
            }
        }
    }

    /** What the Vault Browser says while Eclipse opens a key's vault, or why it stopped. */
    private fun showAutoUnlockStatus() {
        val state = autoUnlock
        val typedByUser = state.lastState == "user_typing"
        vbSubtitle.text = state.stoppedBecause
            ?: if (typedByUser) "Locked · clear the field and Eclipse opens it" else "Opening Meteor for you…"
        vbSubtitle.setTextColor((if (state.stoppedBecause != null || typedByUser) 0xFFFBBF24 else 0xFF8FA2BE).toInt())
    }

    private fun stopAutoUnlock(state: VaultAutoUnlock, why: String) {
        state.stoppedBecause = why
        if (autoUnlock === state) showAutoUnlockStatus()
    }

    /**
     * Opens the lock screen of a key's vault with the password that Eclipse made up for it, as the claims do. The Vault Browser
     * shows the whole wallet, so this only happens after the user proved who they are, and only Meteor's own page gets it.
     */
    private fun tryAutoUnlock(wv: WebView, wallet: WalletAccount) {
        val state = autoUnlock
        // Behind Eclipse's own lock, nobody may see the wallet. After a stop, ↻ tries again.
        if (state.stoppedBecause != null || isVaultLocked) return
        if (!state.userVerified) {
            stopAutoUnlock(state, "Locked · set a screen lock, then reopen")
            return
        }
        // The page may have gone elsewhere meanwhile. The script checks that again, in the page itself.
        val page = wv.url?.let(Uri::parse)
        if (page?.scheme != "https" || page.host != "wallet.meteorwallet.app") return
        val password = state.password
        if (password == null) {
            if (!state.deriving) derivePasswordFor(state, wallet)
            return
        }
        val script = MeteorAutomationJs.buildUnlockScript(password, allowClick = state.clicks < MAX_AUTO_UNLOCK_CLICKS)
        wv.evaluateJavascript(script) { raw ->
            if (autoUnlock !== state || vaultWebView !== wv) return@evaluateJavascript
            val result = runCatching { JSONObject(JSONObject("{\"v\":$raw}").getString("v")).getString("state") }.getOrNull()
            when (result) {
                "unlocking", "user_typing", "unlock_clicked" -> {
                    state.lastState = result
                    state.misses = 0
                    if (result == "unlock_clicked") state.clicks++
                    showAutoUnlockStatus()
                }
                "unlock_rejected" -> {
                    state.lastState = result
                    state.password = null
                    stopAutoUnlock(state, "Locked · Meteor refused Eclipse's password")
                    ServiceLocator.store.appendLog(wallet.name, "Meteor refused Eclipse's vault password in the Vault Browser", "warn")
                    notifyUiToast("Meteor rejected Eclipse's vault password — enable 24/7 again with your key", isError = true)
                }
                "click_limit" -> {
                    state.lastState = result
                    stopAutoUnlock(state, "Locked · Meteor didn't open · tap ↻ to retry")
                    ServiceLocator.store.appendLog(wallet.name, "Meteor stayed locked in the Vault Browser after $MAX_AUTO_UNLOCK_CLICKS tries", "warn")
                }
                // Meteor was busy, or its page changed meanwhile. Eclipse stops only if that goes on.
                else -> if (++state.misses >= MAX_AUTO_UNLOCK_MISSES) {
                    stopAutoUnlock(state, "Locked · Meteor didn't open · tap ↻ to retry")
                }
            }
        }
    }

    private fun derivePasswordFor(state: VaultAutoUnlock, wallet: WalletAccount) {
        state.deriving = true
        val context = applicationContext
        ioScope.launch {
            // As wherever Eclipse uses a vault secret: not with a debugger attached, nor in an APK that someone re-signed.
            val password = if (SecurityAudit.isSafeForVaultCrypto(context)) {
                runCatching { ServiceLocator.crypto.deriveWalletPassword(wallet.id) }.getOrNull()
            } else {
                null
            }
            runOnUiThread {
                state.deriving = false
                if (autoUnlock !== state) return@runOnUiThread
                if (password == null) {
                    stopAutoUnlock(state, "Locked · Eclipse couldn't read its password")
                } else {
                    state.password = password
                    pollVaultSessionOnce()
                }
            }
        }
    }

    /**
     * Whether the vault open in the Vault Browser has the password that Eclipse made up, which the user doesn't know and
     * mustn't be asked for. A key gets a fresh profile, so a vault there is Eclipse's, unless Meteor refused Eclipse's
     * password or someone opened it with another one.
     */
    private fun isEclipsesVault(wallet: WalletAccount): Boolean {
        if (wallet.protocol != WalletAccount.PROTOCOL_MOON || wallet.authMode != WalletAccount.AUTH_KEY) return false
        return when (autoUnlock.lastState) {
            "unlocking", "unlock_clicked" -> true
            // Open all along. A sealed key's vault is Eclipse's, but until the import is done, the user may have made one here.
            null -> wallet.keyShredded
            else -> false
        }
    }

    /** [userVerified]: the user has just proved who they are with the phone's screen lock. */
    fun openVaultBrowserOverlay(walletId: String, enableOnSave: Boolean, userVerified: Boolean) {
        closeVaultBrowserOverlay()
        val wallet = ServiceLocator.store.getWallets().firstOrNull { it.id == walletId } ?: return
        val mayHoldVault = WebViewProfileHelper.mayHoldVault(wallet)
        val wv = createVaultWebView(wallet)
        if (wv == null) {
            notifyUiToast("Couldn't open this wallet's private browser profile — restart Eclipse and try again", isError = true)
            return
        }
        activeBrowserWalletId = wallet.id
        activeBrowserProfileGen = wallet.profileGen
        autoUnlock = VaultAutoUnlock(userVerified)
        ServiceLocator.engine.walletInBrowser = wallet.id
        enableSessionOnClose = enableOnSave
        doneButtonSaves = false
        vbTitle.text = "${wallet.name} · ${wallet.tokenSymbol}"
        // A key's vault is Eclipse's to open, so its user has nothing to sign in to.
        vbSubtitle.text = if (wallet.protocol == WalletAccount.PROTOCOL_MOON && wallet.authMode == WalletAccount.AUTH_KEY) {
            "Loading Meteor…"
        } else {
            "Sign in to ${wallet.accountId} to enable 24/7"
        }
        vbSubtitle.setTextColor(0xFF8FA2BE.toInt())
        vbHarvestBtn.text = if (wallet.protocol == WalletAccount.PROTOCOL_HOT) "Claim HOT" else "Harvest"
        vbHarvestBtn.visibility = View.GONE
        vbDoneBtn.text = "Cancel"
        vbDoneBtn.setBackgroundResource(R.drawable.bg_pill_glass)
        vbDoneBtn.setTextColor(0xFFF6F8FC.toInt())
        vbProgress.progress = 0
        vbProgress.visibility = View.VISIBLE

        vaultWebView = wv
        vaultWebViewContainer.removeAllViews()
        vaultWebViewContainer.addView(wv)
        overlayContainer.alpha = 0f
        overlayContainer.translationY = 48f
        overlayContainer.visibility = View.VISIBLE
        overlayContainer.animate().alpha(1f).translationY(0f).setDuration(200).start()
        syncUiCovered()

        val isHot = wallet.protocol == WalletAccount.PROTOCOL_HOT
        // Someone who already has a vault here would be stuck on the import page, even after unlocking it.
        val url = if (enableOnSave && !mayHoldVault) {
            if (isHot) NearMoonMath.HOT_IMPORT_URL else NearMoonMath.METEOR_IMPORT_URL
        } else {
            if (isHot) NearMoonMath.HOT_APP_URL else NearMoonMath.METEOR_HARVEST_URL
        }
        wv.loadUrl(url)
        sessionPollHandler.removeCallbacks(sessionPollRunnable)
        sessionPollHandler.postDelayed(sessionPollRunnable, SESSION_POLL_MS)
    }

    /**
     * Whatever the user did in the browser stays in the wallet's profile. This only decides whether 24/7 can run on it.
     * [tappedSave] is false when they went back instead.
     */
    private fun saveSessionAndCloseOverlay(tappedSave: Boolean) {
        sessionPollHandler.removeCallbacks(sessionPollRunnable)
        val wv = vaultWebView
        val wasEnablingSession = enableSessionOnClose
        if (wv == null) {
            closeVaultBrowserOverlay()
            return
        }
        val wallet = walletInBrowserOrClose() ?: return

        wv.evaluateJavascript(verifyScriptFor(wallet)) { raw ->
            if (vaultWebView !== wv || passwordDialog != null) return@evaluateJavascript // answer to a second tap
            if (isVaultLocked) return@evaluateJavascript // the app was locked meanwhile, and a dialog would cover the lock
            val w = walletInBrowserOrClose() ?: return@evaluateJavascript
            val res = parseSessionResult(raw)
            val store = ServiceLocator.store
            val matching = isSessionMatchingWallet(w, res)
            var toastMsg: String? = null
            var toastErr = false

            when {
                matching && w.protocol == WalletAccount.PROTOCOL_MOON -> {
                    val canUnlock = w.authMode == WalletAccount.AUTH_SESSION && (w.encryptedPassword != null || res.noPassword)
                    val askAgain = tappedSave && ClaimEngine.SAVE_PASSWORD_AGAIN in w.lastOutcome.orEmpty()
                    when {
                        // Eclipse opens this vault with the password it made up, so there's nothing to ask the user. And the
                        // wallet stays as it is: as a sign-in of the user's own, nobody could open this vault any more.
                        isEclipsesVault(w) -> if (tappedSave && !w.autoClaimEnabled) {
                            closeVaultBrowserOverlay()
                            bridge.resumeSealedWallet(w)
                            return@evaluateJavascript
                        }
                        w.autoClaimEnabled && canUnlock && !askAgain -> {}
                        tappedSave && res.noPassword -> {
                            turnOn247(w, encryptedPassword = null, outcome = "Checking your Meteor sign-in…")
                            closeVaultBrowserOverlay()
                            bridge.provisionAndArmWallet(w.id)
                            return@evaluateJavascript
                        }
                        tappedSave -> {
                            askForMeteorPassword()
                            return@evaluateJavascript
                        }
                        w.authMode != WalletAccount.AUTH_SESSION -> toastMsg = keepSignInWithout247(w)
                    }
                }
                matching && (wasEnablingSession || w.authMode == WalletAccount.AUTH_NONE || (tappedSave && !w.autoClaimEnabled)) -> {
                    turnOn247(w, encryptedPassword = null, outcome = "Interactive HOT Wallet session verified")
                    ClaimScheduler.scheduleNextAlarm(applicationContext, store)
                    runCatching { ClaimForegroundService.start(applicationContext, ClaimForegroundService.ACTION_START) }
                    store.appendLog(w.name, "Enabled 24/7 after verifying signed-in HOT Wallet session", "success")
                    toastMsg = "Saved ${w.name} 24/7 session"
                }
                res.loggedIn && !matching -> {
                    val msg = "Signed into ${res.accountId ?: "another account"} instead of ${w.accountId} — 24/7 not enabled"
                    store.appendLog(w.name, msg, "warn")
                    toastMsg = msg
                    toastErr = true
                }
                !res.loggedIn && wasEnablingSession -> {
                    toastMsg = if (res.locked) {
                        // Maybe Eclipse 2.2.0 made up this vault's password and then signed the wallet out.
                        "Meteor is still locked, so 24/7 stays off. If you never set its password, enable 24/7 with your key"
                    } else {
                        "Sign-in not completed — 24/7 remains off"
                    }
                }
            }

            closeVaultBrowserOverlay()
            pushStateToUi()
            toastMsg?.let { msg ->
                notifyUiToast(msg, isError = toastErr)
            }
        }
    }

    /**
     * Meteor locks its vault again after a while, by default whenever its page reloads, and a claim starts with a fresh page.
     * So Eclipse can only harvest around the clock if it has the password that the user has just opened Meteor with.
     */
    private fun askForMeteorPassword() {
        val density = resources.displayMetrics.density
        val message = TextView(this).apply {
            setTextAppearance(android.R.style.TextAppearance_Material_Subhead) // as in a dialog without a view of its own
            setPadding((4 * density).roundToInt(), 0, (4 * density).roundToInt(), 0) // in line with the line under the input
            text = "Meteor locks itself again after a while, often as soon as its page reloads. To harvest for you around the " +
                "clock, Eclipse needs your Meteor password. It's encrypted with this phone's Keystore and only ever typed into " +
                "Meteor."
        }
        val input = EditText(this).apply {
            hint = "Meteor password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            typeface = Typeface.DEFAULT // the input type has set a monospaced one, also for the hint
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).roundToInt(), 0, (20 * density).roundToInt(), 0)
            addView(message)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Keep 24/7 running")
            // Not setMessage: next to a view, the message doesn't scroll, and with large text no room is left for the buttons.
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Turn on 24/7", null) // set below, so that a problem doesn't close the dialog
            .setNegativeButton("Not now") { _, _ ->
                val wallet = walletInBrowserOrClose() ?: return@setNegativeButton
                val msg = keepSignInWithout247(wallet)
                closeVaultBrowserOverlay()
                msg?.let { notifyUiToast(it, isError = false) }
            }
            .setOnCancelListener {
                passwordDialog = null
                sessionPollHandler.removeCallbacks(sessionPollRunnable)
                sessionPollHandler.post(sessionPollRunnable)
            }
            .create()
        passwordDialog = dialog
        // A dialog's window doesn't take these over from the activity.
        dialog.window?.run {
            if (this@MainActivity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
                addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        dialog.show()
        dialog.window?.decorView?.filterTouchesWhenObscured = true

        val turnOn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        turnOn.setOnClickListener {
            saveMeteorPassword(input.text.toString())?.let { problem -> input.error = problem }
        }
        input.setOnEditorActionListener { _, _, _ -> turnOn.performClick() }
        input.requestFocus()
    }

    /** Returns what went wrong, or null once the password is saved and Eclipse is trying it out. */
    private fun saveMeteorPassword(password: String): String? {
        if (password.isEmpty()) return "Enter your Meteor password"
        if (!SecurityAudit.isSafeForVaultCrypto(applicationContext)) {
            return "Android Keystore refused sealing (debugger or tampered APK detected)"
        }
        val wallet = walletInBrowserOrClose() ?: return null
        val crypto = ServiceLocator.crypto
        val encrypted = crypto.encrypt(password, crypto.buildAad(wallet.id, wallet.accountId, wallet.protocol))
            ?: return "Android Keystore encryption failed"

        turnOn247(wallet, encrypted, outcome = "Checking your Meteor password…")
        ServiceLocator.store.appendLog(wallet.name, "Sealed Meteor password with hardware Keystore")
        closeVaultBrowserOverlay()
        bridge.provisionAndArmWallet(wallet.id)
        return null
    }

    /** From now on, 24/7 runs on the sign-in that the user made in the Vault Browser. */
    private fun turnOn247(wallet: WalletAccount, encryptedPassword: String?, outcome: String) {
        val store = ServiceLocator.store
        store.updateWallet(wallet.id) { cur ->
            cur.copy(
                autoClaimEnabled = true,
                authMode = WalletAccount.AUTH_SESSION,
                encryptedSecret = null,
                encryptedPassword = encryptedPassword,
                keyShredded = false,
                lastOutcome = outcome,
            )
        }
        ServiceLocator.engine.stopOutdatedCheck()
        val settings = store.getSettings()
        if (!settings.watcherEnabled) store.saveSettings(settings.copy(watcherEnabled = true))
    }

    /** Returns the message to show for it, or null if there's nothing to change. */
    private fun keepSignInWithout247(wallet: WalletAccount): String? {
        // Maybe this is still the vault that Eclipse sealed a key in, which opens only as long as the wallet counts as sealed.
        if (wallet.authMode == WalletAccount.AUTH_KEY && wallet.keyShredded) return null
        // It was only about saving the password again. 24/7 goes on with the one that is saved.
        if (wallet.autoClaimEnabled && wallet.encryptedPassword != null) return null
        val store = ServiceLocator.store
        store.updateWallet(wallet.id) { cur ->
            cur.copy(
                autoClaimEnabled = false,
                authMode = WalletAccount.AUTH_SESSION,
                encryptedSecret = null,
                keyShredded = false,
                scheduledClaimAtMs = 0L,
                lastOutcome = "Signed in · 24/7 is off",
            )
        }
        ServiceLocator.engine.stopOutdatedCheck()
        ClaimScheduler.scheduleNextAlarm(applicationContext, store)
        return "Signed in, but 24/7 is off until you tap Save 24/7 & Close in Vault".also { store.appendLog(wallet.name, it) }
    }

    private fun dismissPasswordDialog() {
        passwordDialog?.dismiss()
        passwordDialog = null
    }

    private fun closeVaultBrowserOverlay() {
        sessionPollHandler.removeCallbacks(sessionPollRunnable)
        dismissPasswordDialog()
        autoUnlock = VaultAutoUnlock(userVerified = false)
        activeBrowserWalletId = null
        ServiceLocator.engine.walletInBrowser = null
        enableSessionOnClose = false
        overlayContainer.visibility = View.GONE
        syncUiCovered()
        vbProgress.visibility = View.GONE
        val vwv = vaultWebView ?: return
        vaultWebView = null
        vaultWebViewContainer.removeView(vwv)
        runCatching {
            vwv.stopLoading()
            vwv.destroy()
        }
    }

    private fun pushStateToUi() {
        if (!::bridge.isInitialized) return
        if (!statePushScheduled.compareAndSet(false, true)) return
        ioScope.launch {
            delay(16L)
            statePushScheduled.set(false)
            val json = runCatching { bridge.buildStateJson() }.getOrNull() ?: return@launch
            runOnUiThread {
                val wv = uiWebView ?: return@runOnUiThread
                wv.evaluateJavascript("window.__onNativeStateUpdated && window.__onNativeStateUpdated($json);", null)
            }
        }
    }

    fun notifyUiToast(message: String, isError: Boolean) {
        runOnUiThread {
            val wv = uiWebView
            if (wv != null && overlayContainer.visibility != View.VISIBLE) {
                wv.evaluateJavascript(
                    "window.__showNativeToast && window.__showNativeToast(${JSONObject.quote(message)}, $isError);",
                    null,
                )
            } else {
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun scrubClipboardIfSensitive(force: Boolean = false) {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            val shouldScrub = force || (!clipText.isNullOrBlank() && NearMoonMath.isValidSecretCredential(clipText))
            if (shouldScrub) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip()
                }
                cm.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }

    @SuppressLint("BatteryLife")
    fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            markSystemPromptLaunched()
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    },
                )
            }
        }
    }

    fun requestPostNotificationsPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            markSystemPromptLaunched()
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun requestExactAlarmsPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            if (!am.canScheduleExactAlarms()) {
                markSystemPromptLaunched()
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = Uri.parse("package:$packageName")
                        },
                    )
                }
            }
        }
    }

    fun openDeviceSecuritySettings() {
        markSystemPromptLaunched()
        runCatching {
            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        }
    }

    // ───────────── In-app updates (UpdateHost) ─────────────

    override fun launchSystemScreen(intent: Intent) {
        runOnUiThread {
            markSystemPromptLaunched()
            runCatching { startActivity(intent) }.onFailure {
                suppressNextBackgroundLock = false
                notifyUiToast("Couldn't open that screen on this device", isError = true)
            }
        }
    }

    override fun showUpdateToast(message: String, isError: Boolean) = notifyUiToast(message, isError)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUpdateIntent(intent)
    }

    /** A tap on the "update available" notification opens the update sheet. */
    private fun handleUpdateIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(AppUpdater.EXTRA_OPEN_UPDATE, false) != true) return
        intent.removeExtra(AppUpdater.EXTRA_OPEN_UPDATE)
        pendingOpenUpdateSheet = true
        openUpdateSheetIfRequested()
    }

    private fun openUpdateSheetIfRequested() {
        if (!pendingOpenUpdateSheet || !uiPageReady) return
        val wv = uiWebView ?: return
        pendingOpenUpdateSheet = false
        wv.evaluateJavascript("window.__openUpdateSheet && window.__openUpdateSheet();", null)
    }

    fun copyText(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("NEAR Account", text))
    }

    fun readClipboardPlainText(): String {
        return runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                ?.trim()
                ?.take(512)
                .orEmpty()
        }.getOrDefault("")
    }

    fun performHaptic(style: String) {
        val code = when (style) {
            "medium" -> HapticFeedbackConstants.CONTEXT_CLICK
            else -> HapticFeedbackConstants.CLOCK_TICK
        }
        (uiWebView ?: window.decorView).performHapticFeedback(code)
    }

    /**
     * Font size, display size, locale and fold/resize changes are handled here instead of restarting
     * the activity (see configChanges in the manifest), so the page keeps its tab, open sheet and typed
     * input, and a wallet sign-in isn't cut off.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // WebViews and labels take the font scale only once, when they're created.
        val zoom = textZoomFor(newConfig)
        uiWebView?.settings?.textZoom = zoom
        vaultWebView?.settings?.textZoom = zoom
        pushTextZoomToUi()
        nativeLabels.forEach { (label, sp) -> label.textSize = sp }
        // The page gets its insets in dp, which change with the display size.
        ViewCompat.requestApplyInsets(findViewById(R.id.root_container))
    }

    override fun onResume() {
        super.onResume()
        uiWebView?.onResume()
        // onPause stops the sign-in overlay's status poll; restart it if the overlay is still open.
        if (overlayContainer.visibility == View.VISIBLE && vaultWebView != null) {
            sessionPollHandler.removeCallbacks(sessionPollRunnable)
            sessionPollHandler.post(sessionPollRunnable)
        }
        scrubClipboardIfSensitive(force = false)

        if (suppressNextBackgroundLock) {
            suppressNextBackgroundLock = false
        } else if (
            !isVaultLocked &&
            ServiceLocator.store.getSettings().biometricLockEnabled &&
            backgroundedAtMs > 0L &&
            System.currentTimeMillis() - backgroundedAtMs >= LOCK_GRACE_MS &&
            DeviceAuthHelper.isDeviceSecure(this)
        ) {
            showLockOverlay(triggerAuth = true)
        }
        backgroundedAtMs = 0L
        AppUpdater.attachHost(this)
        AppUpdater.onHostResumed(this)
        pushStateToUi()
    }

    override fun onPause() {
        AppUpdater.detachHost(this)
        backgroundedAtMs = System.currentTimeMillis()
        sessionPollHandler.removeCallbacks(sessionPollRunnable)
        uiWebView?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        ioScope.cancel()
        ServiceLocator.store.removeListener(storeListener)
        AppUpdater.removeListener(updateListener)
        AppUpdater.detachHost(this)
        closeVaultBrowserOverlay()
        destroyUiWebView()
        super.onDestroy()
    }

    companion object {
        private const val SESSION_POLL_MS = 1200L
        private const val LOCK_GRACE_MS = 15_000L

        /** Taps on Meteor's Unlock button before Eclipse stops opening a key's vault in the Vault Browser. */
        private const val MAX_AUTO_UNLOCK_CLICKS = 4

        /** Answers in a row that weren't Meteor's lock screen, although the page looked locked. */
        private const val MAX_AUTO_UNLOCK_MISSES = 5
    }
}
