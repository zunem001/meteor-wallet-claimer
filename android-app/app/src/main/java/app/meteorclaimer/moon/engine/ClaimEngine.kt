package app.meteorclaimer.moon.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.MainThread
import app.meteorclaimer.moon.core.AppSettings
import app.meteorclaimer.moon.core.AppStore
import app.meteorclaimer.moon.core.ClaimRecord
import app.meteorclaimer.moon.core.HotScreenParser
import app.meteorclaimer.moon.core.Jitter
import app.meteorclaimer.moon.core.MoonScreenParser
import app.meteorclaimer.moon.core.NearMoonMath
import app.meteorclaimer.moon.core.NearRpcClient
import app.meteorclaimer.moon.core.ParsedHotScreen
import app.meteorclaimer.moon.core.ParsedMoonScreen
import app.meteorclaimer.moon.core.SecurityAudit
import app.meteorclaimer.moon.core.VaultCrypto
import app.meteorclaimer.moon.core.VaultStatus
import app.meteorclaimer.moon.core.WalletAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.math.roundToLong

data class EngineCheckOutcome(
    val status: String, // "claimed" | "skipped_cooling" | "failed" | "blocked" | "needs_login" | "stopped"
    val claimedMoon: Double? = null,
    val message: String,
    val browserUsed: Boolean = false,
)

class ClaimEngine(
    private val appContext: Context,
    private val store: AppStore,
    private val crypto: VaultCrypto,
    private val rpc: NearRpcClient,
) {
    private val claimMutex = Mutex()

    /** True while a wallet check or claim holds the engine. In-app updates wait for it to finish. */
    fun isClaimInProgress(): Boolean = claimMutex.isLocked

    private class RunningCheck(val job: Job) {
        /** The wallet with the sign-in that the check works with. Null until the check has read it. */
        @Volatile
        var wallet: WalletAccount? = null
    }

    private class RunningPage(val view: WebView, val wallet: WalletAccount)

    @Volatile
    private var runningCheck: RunningCheck? = null

    /** The page of the check that is running, if any. Main thread only. */
    private var runningPage: RunningPage? = null

    /** Android closed [runningPage], usually to free memory. Scripts on it will never answer again. */
    @Volatile
    private var runningPageGone = false

    /** What [runningPage] was last told to load didn't come, mostly because the phone is offline. */
    @Volatile
    private var runningPageFailed = false

    private val mainHandler = Handler(Looper.getMainLooper())

    /** What [drawPage] draws on. Nobody ever sees it. */
    private val pixel by lazy { Canvas(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)) }

    /**
     * Draws [runningPage] a few times a second, because it is in no window that would do it. In one, Android would slow the
     * page down when the app is hidden, and for good when it is closed. But a page that nobody draws never ends its
     * animations, and the dialogs of Meteor and HOT wait for that before they go away.
     */
    private val drawPage = object : Runnable {
        override fun run() {
            val page = runningPage?.takeUnless { runningPageGone } ?: return
            runCatching { page.view.draw(pixel) }
                .onSuccess { mainHandler.postDelayed(this, PAGE_DRAW_MS) }
                .onFailure { Log.w("EclipseEngine", "Couldn't draw the wallet page", it) }
        }
    }

    /** The wallet whose Vault Browser is open, if any. */
    @Volatile
    var walletInBrowser: String? = null

    /** For RPC calls that a check stops waiting for: a blocking call can't be interrupted, only left to end by itself. */
    private val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class JsStepResult(
        val state: String,
        val url: String,
        val detectedAccountId: String?,
        val screenText: String,
        val detail: String,
    )

    suspend fun runDueWallets(
        forceAll: Boolean = false,
        onClaimSuccess: ((WalletAccount, Double?, Double?) -> Unit)? = null,
        onManualAttentionNeeded: ((WalletAccount, String) -> Unit)? = null,
    ): Int {
        val wallets = store.getWallets().filter { it.autoClaimEnabled }
        if (wallets.isEmpty()) return 0

        var claimsDone = 0
        var prevUsedBrowser = false

        for (w in wallets) {
            val fresh = store.getWallets().firstOrNull { it.id == w.id } ?: continue
            if (!fresh.autoClaimEnabled) continue
            if (!forceAll && fresh.scheduledClaimAtMs > 0L && System.currentTimeMillis() < fresh.scheduledClaimAtMs) {
                continue
            }
            if (prevUsedBrowser) {
                val gap = Jitter.staggerGapMs()
                store.appendLog("Scheduler", "Staggering next wallet by ${gap / 1000}s")
                delay(gap)
            }
            val outcome = runWalletCheck(
                walletId = fresh.id,
                force = forceAll,
                onClaimSuccess = onClaimSuccess,
                onManualAttentionNeeded = onManualAttentionNeeded,
            )
            prevUsedBrowser = outcome.browserUsed
            if (outcome.status == "claimed") claimsDone += 1
        }
        return claimsDone
    }

    suspend fun runWalletCheck(
        walletId: String,
        force: Boolean = false,
        provisionOnly: Boolean = false,
        onClaimSuccess: ((WalletAccount, Double?, Double?) -> Unit)? = null,
        onManualAttentionNeeded: ((WalletAccount, String) -> Unit)? = null,
    ): EngineCheckOutcome = claimMutex.withLock {
        val wallet = store.getWallets().firstOrNull { it.id == walletId }
            ?: return@withLock EngineCheckOutcome("failed", message = "Wallet not found")
        val checkLimitMs = if (wallet.protocol == WalletAccount.PROTOCOL_HOT) HOT_CHECK_LIMIT_MS else MOON_CHECK_LIMIT_MS
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MeteorClaimer:ClaimRun")
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire(checkLimitMs + 15_000L)

        try {
            val outcome = withTimeout(checkLimitMs) {
                // A job of its own, so that stopOutdatedCheck can end the check without ending whoever asked for it.
                val check = async(start = CoroutineStart.LAZY) {
                    checkWallet(walletId, force, provisionOnly, onClaimSuccess, onManualAttentionNeeded)
                }
                runningCheck = RunningCheck(check)
                check.await()
            }
            putOffIfStillDue(walletId)
            outcome
        } catch (ex: TimeoutCancellationException) {
            // Every step has its own, shorter limit, so this mostly means that Android paused the app half way.
            val msg = "Check took too long and was stopped — will retry by itself"
            store.updateWallet(wallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(10), lastOutcome = msg) }
            store.appendLog(wallet.name, msg, "warn")
            EngineCheckOutcome("failed", message = msg, browserUsed = true)
        } catch (ex: CancellationException) {
            currentCoroutineContext().ensureActive() // throws on if it wasn't only the check that was cancelled
            EngineCheckOutcome("stopped", message = "Check stopped")
        } catch (ex: Exception) {
            val safe = NearMoonMath.redactSecrets(ex.message ?: "Unknown WebView error")
            val retryAt = Jitter.retryAtWithJitter(10)
            store.updateWallet(wallet.id) { it.copy(scheduledClaimAtMs = retryAt, lastOutcome = "Error: ${safe.take(70)}") }
            store.appendLog(wallet.name, "Check error: ${safe.take(100)}", "error")
            EngineCheckOutcome("failed", message = safe, browserUsed = true)
        } finally {
            runningCheck = null
            // Also when the check was cancelled: a page that stays open keeps running and keeps its profile in use.
            withContext(NonCancellable + Dispatchers.Main) { closeRunningPage() }
            if (wakeLock.isHeld) {
                try {
                    wakeLock.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    /** A wallet that is due again as soon as its check ends would be checked every few seconds, over and over. */
    private fun putOffIfStillDue(walletId: String) {
        val wallet = store.getWallets().firstOrNull { it.id == walletId } ?: return
        if (!wallet.autoClaimEnabled || wallet.scheduledClaimAtMs > System.currentTimeMillis()) return
        store.updateWallet(walletId) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(10)) }
    }

    /**
     * Ends the running check if its wallet was removed or given another sign-in since the check began, because it would go
     * on with the old one. Call this after such a change. A check that began after the change goes on.
     */
    @MainThread
    fun stopOutdatedCheck() {
        val check = runningCheck ?: return
        val started = check.wallet ?: return
        val current = store.getWallets().firstOrNull { it.id == started.id }
        if (current != null && isSameSignIn(current, started)) return
        check.job.cancel()
        closeRunningPage()
    }

    @MainThread
    private fun closeRunningPage() {
        val page = runningPage ?: return
        runningPage = null
        mainHandler.removeCallbacks(drawPage)
        try {
            with(page.view) {
                stopLoading()
                loadUrl("about:blank")
                clearHistory()
                onPause()
                destroy()
            }
        } catch (_: Exception) {
        }
        // The wallet was removed or started over meanwhile. The page may have saved something since.
        val wallets = store.getWallets()
        if (wallets.firstOrNull { it.id == page.wallet.id }?.profileGen != page.wallet.profileGen) {
            WebViewProfileHelper.eraseOldProfiles(appContext, page.wallet, wallets)
        }
    }

    private suspend fun checkWallet(
        walletId: String,
        force: Boolean,
        provisionOnly: Boolean,
        onClaimSuccess: ((WalletAccount, Double?, Double?) -> Unit)?,
        onManualAttentionNeeded: ((WalletAccount, String) -> Unit)?,
    ): EngineCheckOutcome {
        val wallet = store.getWallets().firstOrNull { it.id == walletId }
            ?: return EngineCheckOutcome("failed", message = "Wallet not found")
        if (!isStillWanted(wallet, force, provisionOnly, System.currentTimeMillis())) {
            // What happened meanwhile has already been saved in the wallet, so leave that alone.
            return EngineCheckOutcome("stopped", message = "No check needed any more")
        }
        runningCheck?.wallet = wallet
        val settings = store.getSettings()

        // Stage 1: Zero-WebView on-chain NEAR RPC pre-check
        val beforeRpc = chainStatus(wallet, settings, CHAIN_PRECHECK_LIMIT_MS)
        if (beforeRpc == null) {
            store.appendLog(wallet.name, "NEAR nodes didn't answer; continuing to WebView", "warn")
        } else {
            rpc.saveStatus(store, wallet, settings, beforeRpc)
            if (!provisionOnly && !force && !isImportPending(wallet) && beforeRpc.initialized && !beforeRpc.isReady) {
                val scheduled = Jitter.nextClaimWithJitter(
                    baseReadyAtMs = beforeRpc.nextClaimAtMs,
                    minSec = settings.jitterMinSec,
                    maxSec = settings.jitterMaxSec,
                    capacityMs = beforeRpc.capacityMs,
                    quietHoursEnabled = settings.quietHoursEnabled,
                    quietStartHour = settings.quietStartHour,
                    quietEndHour = settings.quietEndHour,
                )
                val offsetMin = ((scheduled - beforeRpc.nextClaimAtMs) / 60_000.0).roundToLong()
                store.updateWallet(wallet.id) {
                    it.copy(scheduledClaimAtMs = scheduled, lastOutcome = "Vault ${beforeRpc.fillPercent.toInt()}% (+${offsetMin}m jitter)")
                }
                store.appendLog(wallet.name, "Vault ${beforeRpc.fillPercent}% full — skipped WebView (+${offsetMin}m jitter)")
                return EngineCheckOutcome("skipped_cooling", message = "Vault filling (${beforeRpc.fillPercent}%)")
            }
        }

        if (wallet.authMode == WalletAccount.AUTH_NONE) {
            val msg = "Enable 24/7 with an encrypted key or Vault Browser login first"
            pauseWallet(wallet, msg)
            return EngineCheckOutcome("needs_login", message = msg)
        }

        if (!SecurityAudit.isSafeForVaultCrypto(appContext)) {
            val msg = "Security block: debugger or untrusted APK signature detected"
            store.appendLog("Security", msg, "error")
            return EngineCheckOutcome("blocked", message = msg)
        }

        val aad = crypto.buildAad(wallet.id, wallet.accountId, wallet.protocol)
        val decryptedSecret = if (isImportPending(wallet)) {
            crypto.decrypt(wallet.encryptedSecret, aad)
                ?.let { NearMoonMath.normalizeSecretCredential(it, wallet.protocol) }
                ?.ifEmpty { null }
        } else {
            null
        }
        val password = when {
            wallet.encryptedPassword != null -> crypto.decrypt(wallet.encryptedPassword, aad)
            wallet.authMode == WalletAccount.AUTH_KEY -> crypto.deriveWalletPassword(wallet.id)
            else -> null
        }

        if (isImportPending(wallet) && decryptedSecret.isNullOrBlank()) {
            val msg = "Saved vault key could not be unlocked; re-enable 24/7"
            store.updateWallet(wallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(60), lastOutcome = msg) }
            store.appendLog(wallet.name, msg, "error")
            return EngineCheckOutcome("needs_login", message = msg)
        }
        if (wallet.encryptedPassword != null && password == null) {
            // The Keystore may just be busy, so the password stays saved and 24/7 stays on.
            val msg = "Could not read your Meteor password — retrying soon. If this stays, $SAVE_PASSWORD_AGAIN"
            changeIfSameSignIn(wallet) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(10), lastOutcome = msg) }
            store.appendLog(wallet.name, msg, "error")
            return EngineCheckOutcome("failed", message = msg)
        }

        if (!force && !provisionOnly) {
            delay(Jitter.naturalRandomMs(1800L, 6500L))
        }

        val protoLabel = if (wallet.protocol == WalletAccount.PROTOCOL_HOT) "HOT Wallet" else "Harvest Moon"
        store.appendLog(
            wallet.name,
            when {
                !provisionOnly -> "Starting on-device $protoLabel check..."
                isImportPending(wallet) -> "Sealing key into isolated on-device $protoLabel profile..."
                wallet.authMode == WalletAccount.AUTH_KEY -> "Checking the sealed $protoLabel vault on-device..."
                else -> "Checking the Meteor sign-in on-device..."
            },
        )

        val wv = createHeadlessWebView(wallet)
        return if (wallet.protocol == WalletAccount.PROTOCOL_HOT) {
            executeHotBrowserFlow(
                wv = wv,
                wallet = wallet,
                settings = settings,
                beforeRpc = beforeRpc,
                secret = decryptedSecret,
                force = force,
                provisionOnly = provisionOnly,
                onClaimSuccess = onClaimSuccess,
                onManualAttentionNeeded = onManualAttentionNeeded,
            )
        } else {
            executeBrowserFlow(
                wv = wv,
                wallet = wallet,
                settings = settings,
                beforeRpc = beforeRpc,
                password = password,
                secret = decryptedSecret,
                provisionOnly = provisionOnly,
                onClaimSuccess = onClaimSuccess,
                onManualAttentionNeeded = onManualAttentionNeeded,
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun createHeadlessWebView(wallet: WalletAccount): WebView = withContext(Dispatchers.Main) {
        val protocol = wallet.protocol
        val widthPx = 412
        val heightPx = 860

        WebView(appContext).apply {
            runningPage = RunningPage(this, wallet)
            runningPageGone = false
            runningPageFailed = false
            check(WebViewProfileHelper.applyWalletProfile(this, wallet)) { "couldn't open this wallet's own browser profile" }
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
                useWideViewPort = false
                loadWithOverviewMode = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                    if (cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val safeMsg = NearMoonMath.redactSecrets(cm.message()).take(160)
                        Log.w("EclipseEngine", "[$protocol:${cm.lineNumber()}] $safeMsg")
                    }
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return !SecurityAudit.isAllowedVaultUrl(protocol, request?.url?.toString())
                }

                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    handler?.cancel()
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true && view === runningPage?.view) runningPageFailed = true
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    Log.w("EclipseEngine", "Headless WebView render process gone (didCrash=${detail?.didCrash()})")
                    if (view === runningPage?.view) runningPageGone = true
                    return true
                }
            }
            measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, widthPx, heightPx)
            dispatchWindowVisibilityChanged(View.VISIBLE)
            onResume()
            resumeTimers()
            mainHandler.post(drawPage)
        }
    }

    private suspend fun loadPage(wv: WebView, url: String) = withContext(Dispatchers.Main) {
        runningPageFailed = false
        wv.loadUrl(url)
    }

    /**
     * Whether Chromium's own error page stands where the wallet page should be. It also still shows for a moment while the
     * wallet page loads again, and that doesn't count.
     */
    private fun isPageMissing(step: JsStepResult): Boolean =
        runningPageFailed && (step.url.isEmpty() || step.url.startsWith(ERROR_PAGE_SCHEME))

    private fun noConnection(wallet: WalletAccount, vaultName: String): EngineCheckOutcome {
        val msg = "No connection to $vaultName — will retry by itself"
        store.updateWallet(wallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(10), lastOutcome = msg) }
        store.appendLog(wallet.name, msg, "warn")
        return EngineCheckOutcome("failed", message = msg, browserUsed = true)
    }

    /** Runs a page script. A page that doesn't answer in time counts as still loading, instead of holding up the check. */
    private suspend fun evalJs(wv: WebView, script: String): String = withContext(Dispatchers.Main) {
        check(!runningPageGone) { "Android closed the wallet page, probably to free memory" }
        withTimeoutOrNull(PAGE_ANSWER_LIMIT_MS) {
            suspendCancellableCoroutine { cont ->
                wv.evaluateJavascript(script) { raw ->
                    val unquoted = try {
                        if (raw == null || raw == "null") "{}" else JSONObject("{\"v\":$raw}").getString("v")
                    } catch (_: Exception) {
                        raw ?: "{}"
                    }
                    if (cont.isActive) cont.resume(unquoted)
                }
            }
        } ?: "{}"
    }

    /** The wallet's on-chain state, or null if no node answers in time: slow nodes must not use up the time for a claim. */
    private suspend fun chainStatus(
        wallet: WalletAccount,
        settings: AppSettings,
        limitMs: Long = CHAIN_ANSWER_LIMIT_MS,
    ): VaultStatus? {
        if (wallet.accountId.isBlank()) return null
        val call = rpcScope.async {
            runCatching { rpc.fetchVaultStatus(wallet.accountId, wallet.protocol, settings.rpcUrl) }.getOrNull()
        }
        val status = withTimeoutOrNull(limitMs) { call.await() }
        if (status == null) call.cancel()
        return status
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (isNull(key)) return null
        val v = optString(key, "").trim()
        return if (v.isEmpty() || v.equals("null", ignoreCase = true)) null else v
    }

    private suspend fun stepDom(
        wv: WebView,
        password: String?,
        secret: String?,
        accountId: String,
        allowImport: Boolean,
    ): JsStepResult {
        val currentUrl = withContext(Dispatchers.Main) { wv.url }
        val urlAllowed = SecurityAudit.isAllowedMeteorUrl(currentUrl)
        val parsedUri = currentUrl?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val onImportPath = urlAllowed && parsedUri?.path?.startsWith("/add_wallet") == true
        val safePassword = if (urlAllowed) password else null
        val safeSecret = if (urlAllowed && allowImport && onImportPath) secret else null

        val isSeed = NearMoonMath.isSeedPhrase(safeSecret)
        val script = MeteorAutomationJs.buildStepScript(
            password = safePassword,
            secret = safeSecret,
            accountId = accountId,
            isSeedPhrase = isSeed,
            allowImport = allowImport && urlAllowed,
        )
        val raw = evalJs(wv, script)
        return try {
            val o = JSONObject(raw)
            JsStepResult(
                state = o.optString("state", "loading"),
                url = o.optString("url", ""),
                detectedAccountId = o.optCleanString("detectedAccountId"),
                screenText = o.optString("screenText", ""),
                detail = o.optString("detail", ""),
            )
        } catch (_: Exception) {
            JsStepResult("loading", "", null, "", "")
        }
    }

    private suspend fun stepHotDom(
        wv: WebView,
        secret: String?,
        accountId: String,
        allowImport: Boolean,
        expectInitialized: Boolean = false,
        expectReady: Boolean = false,
    ): JsStepResult {
        val currentUrl = withContext(Dispatchers.Main) { wv.url }
        val urlAllowed = SecurityAudit.isAllowedHotUrl(currentUrl)
        val parsedUri = currentUrl?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val onImportPath = urlAllowed && parsedUri?.path?.startsWith("/auth") == true
        val safeSecret = if (urlAllowed && allowImport && onImportPath) secret else null

        val script = HotAutomationJs.buildStepScript(
            secret = safeSecret,
            accountId = accountId,
            allowImport = allowImport && urlAllowed,
            expectInitialized = expectInitialized,
            expectReady = expectReady,
        )
        val raw = evalJs(wv, script)
        return try {
            val o = JSONObject(raw)
            JsStepResult(
                state = o.optString("state", "loading"),
                url = o.optString("url", ""),
                detectedAccountId = o.optCleanString("detectedAccountId"),
                screenText = o.optString("screenText", ""),
                detail = o.optString("detail", ""),
            )
        } catch (_: Exception) {
            JsStepResult("loading", "", null, "", "")
        }
    }

    private suspend fun executeHotBrowserFlow(
        wv: WebView,
        wallet: WalletAccount,
        settings: AppSettings,
        beforeRpc: VaultStatus?,
        secret: String?,
        force: Boolean,
        provisionOnly: Boolean,
        onClaimSuccess: ((WalletAccount, Double?, Double?) -> Unit)?,
        onManualAttentionNeeded: ((WalletAccount, String) -> Unit)?,
    ): EngineCheckOutcome {
        val allowImport = isImportPending(wallet) && !secret.isNullOrBlank()
        loadPage(wv, if (allowImport) NearMoonMath.HOT_IMPORT_KEY_URL else NearMoonMath.HOT_APP_URL)

        var currentWallet = wallet
        var setupReloads = 0
        var failedLoads = 0
        var beforeScreen: ParsedHotScreen? = null
        var readyStep: JsStepResult? = null
        var lastState = "loading"
        var lastLoggedState = ""
        var onHomeSinceMs = 0L
        var lastHotNavAtMs = 0L
        var needsSetupSinceMs = 0L
        var claimingSinceMs = 0L

        val expectInitialized = beforeRpc?.initialized == true
        val expectReady = beforeRpc?.isReady == true

        val fastStates = setOf(
            "loading", "wallet_booting", "import_loading", "clicked_import_existing", "secret_filled",
            "terms_accepted", "accepted_terms_modal", "find_clicked", "secret_wait", "switching_mpc_tab",
            "account_picked", "pick_account_wait", "import_finishing", "on_wallet_home",
            "wallet_loading_hot", "checked_news", "clicked_continue_hot",
        )
        val hotReadyStates = setOf(
            "wallet_loading_hot", "checked_news",
            "claim_ready", "claim_ready_partial", "claim_cooling", "claiming_wait",
        )
        val walletStates = hotReadyStates + "on_wallet_home"
        val silentStates = setOf("needs_setup", "blocked_origin")

        val navDeadline = System.currentTimeMillis() + 125_000L
        while (System.currentTimeMillis() < navDeadline) {
            delay(if (lastState in fastStates) Jitter.naturalRandomMs(750L, 1200L) else Jitter.naturalRandomMs(1250L, 2100L))
            val step = stepHotDom(
                wv = wv,
                secret = secret,
                accountId = currentWallet.accountId,
                allowImport = allowImport,
                expectInitialized = expectInitialized,
                expectReady = expectReady,
            )
            lastState = step.state

            if (step.state != "on_wallet_home") {
                onHomeSinceMs = 0L
            } else if (onHomeSinceMs == 0L) {
                onHomeSinceMs = System.currentTimeMillis()
            }

            if (step.state != lastLoggedState && step.state !in silentStates && step.detail.isNotBlank()) {
                lastLoggedState = step.state
                store.appendLog(currentWallet.name, step.detail)
                if (provisionOnly) {
                    store.updateWallet(currentWallet.id) { it.copy(lastOutcome = step.detail.take(80)) }
                }
            }

            if (isPageMissing(step)) {
                if (failedLoads == MAX_RELOADS) return noConnection(currentWallet, "HOT")
                failedLoads += 1
                delay(Jitter.naturalRandomMs(6_000L, 8_000L))
                loadPage(wv, if (isImportPending(currentWallet)) NearMoonMath.HOT_IMPORT_KEY_URL else NearMoonMath.HOT_APP_URL)
                continue
            }

            if (step.state == "blocked_origin") {
                val url = step.url
                if (url.isEmpty() || url == "about:blank" || url.startsWith(ERROR_PAGE_SCHEME)) continue
                if (!SecurityAudit.isAllowedHotUrl(url)) {
                    val msg = "Blocked unexpected redirect off tgapp.herewallet.app"
                    store.appendLog(currentWallet.name, msg, "error")
                    return EngineCheckOutcome("blocked", message = msg, browserUsed = true)
                }
                continue
            }

            if (step.state == "import_failed" || step.state == "import_wrong_account") {
                val msg = step.detail.ifBlank { "Could not import wallet into HOT Wallet" }
                resetAfterFailedImport(currentWallet, msg)
                return needsLogin(currentWallet, msg, "error", onManualAttentionNeeded)
            }

            if (step.state == "needs_setup") {
                // HOT can show this for a moment while it starts, so it only counts when it stays, also after a reload.
                if (needsSetupSinceMs == 0L) needsSetupSinceMs = System.currentTimeMillis()
                if (System.currentTimeMillis() - needsSetupSinceMs < SETUP_SCREEN_CONFIRM_MS) continue
                if (setupReloads < (if (allowImport) 2 else 1)) {
                    setupReloads += 1
                    needsSetupSinceMs = 0L
                    if (allowImport) store.appendLog(currentWallet.name, "Importing HOT wallet into isolated on-device WebView...")
                    loadPage(wv, if (allowImport) NearMoonMath.HOT_IMPORT_KEY_URL else NearMoonMath.HOT_APP_URL)
                    delay(1200L)
                    continue
                }
                return handleSignedOut(currentWallet, "HOT", onManualAttentionNeeded)
            }
            needsSetupSinceMs = 0L

            if (step.state in walletStates) {
                val detected = step.detectedAccountId
                if (detected != null && !detected.equals(currentWallet.accountId, ignoreCase = true)) {
                    val msg = handleWrongAccount(currentWallet, detected)
                    return needsLogin(currentWallet, msg, "error", onManualAttentionNeeded)
                }

                val sessionCommitted = step.state in hotReadyStates ||
                    (step.state == "on_wallet_home" && onHomeSinceMs > 0L && System.currentTimeMillis() - onHomeSinceMs > 3000L)
                if (sessionCommitted) {
                    if (isImportPending(currentWallet)) {
                        delay(800L)
                        withContext(Dispatchers.Main) { WebViewProfileHelper.saveCookies(wv) }
                        currentWallet = shredKeyIfImported(currentWallet)
                    }

                    if (provisionOnly && beforeRpc?.isReady != true) {
                        val baseReady = beforeRpc?.takeIf { it.initialized && it.nextClaimAtMs > System.currentTimeMillis() }?.nextClaimAtMs
                            ?: Jitter.retryAtWithJitter(15)
                        val nextAt = Jitter.nextClaimWithJitter(
                            baseReadyAtMs = baseReady,
                            minSec = settings.jitterMinSec,
                            maxSec = settings.jitterMaxSec,
                            capacityMs = beforeRpc?.capacityMs,
                            quietHoursEnabled = settings.quietHoursEnabled,
                            quietStartHour = settings.quietStartHour,
                            quietEndHour = settings.quietEndHour,
                        )
                        changeIfSameSignIn(currentWallet) {
                            it.copy(scheduledClaimAtMs = nextAt, lastOutcome = "HOT key verified & shredded · 24/7 armed")
                        }
                        return EngineCheckOutcome("skipped_cooling", message = "HOT key verified & shredded · 24/7 armed", browserUsed = true)
                    }
                }
            }

            if (step.state == "on_wallet_home") {
                val nowNav = System.currentTimeMillis()
                if (onHomeSinceMs > 0L && nowNav - onHomeSinceMs > 28_000L && nowNav - lastHotNavAtMs > 28_000L) {
                    lastHotNavAtMs = nowNav
                    loadPage(wv, NearMoonMath.HOT_APP_URL)
                }
                delay(900L)
                continue
            }

            if (step.state == "wallet_booting" || step.state == "accepted_terms_modal" || step.state == "checked_news" || step.state == "wallet_loading_hot" || step.state == "import_loading") {
                continue
            }

            if (step.state == "claiming_wait") {
                // An earlier claim is still settling on NEAR, and HOT takes no new one until it has.
                if (claimingSinceMs == 0L) claimingSinceMs = System.currentTimeMillis()
                if (System.currentTimeMillis() - claimingSinceMs < HOT_EARLIER_CLAIM_WAIT_MS) continue
                return recheckHotClaimSoon(currentWallet, "An earlier HOT claim is still queued on NEAR — checking again in a few minutes")
            }

            if (step.state == "claim_ready" || (step.state == "claim_ready_partial" && (force || beforeRpc?.isReady == true))) {
                beforeScreen = HotScreenParser.parseHotScreen(step.screenText)
                readyStep = step
                break
            }

            if (step.state == "claim_cooling" || step.state == "claim_ready_partial") {
                val screen = HotScreenParser.parseHotScreen(step.screenText)
                val baseReady = beforeRpc?.takeIf { it.initialized && it.nextClaimAtMs > System.currentTimeMillis() }?.nextClaimAtMs
                    ?: screen.minutesToFill?.let { System.currentTimeMillis() + it * 60_000L }
                    ?: Jitter.retryAtWithJitter(15)
                val nextAt = Jitter.nextClaimWithJitter(
                    baseReadyAtMs = baseReady,
                    minSec = settings.jitterMinSec,
                    maxSec = settings.jitterMaxSec,
                    capacityMs = beforeRpc?.capacityMs,
                    quietHoursEnabled = settings.quietHoursEnabled,
                    quietStartHour = settings.quietStartHour,
                    quietEndHour = settings.quietEndHour,
                )
                store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = nextAt, lastOutcome = "HOT storage filling") }
                store.appendLog(currentWallet.name, "HOT storage still filling; scheduled next jittered check")
                return EngineCheckOutcome("skipped_cooling", message = "HOT storage filling", browserUsed = true)
            }
        }

        if (readyStep == null) {
            val msg = "Timed out loading HOT Storage ($lastState)"
            store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(10), lastOutcome = msg) }
            store.appendLog(currentWallet.name, msg, "warn")
            return EngineCheckOutcome("failed", message = msg, browserUsed = true)
        }

        // Human pause before tapping Claim HOT
        delay(Jitter.naturalRandomMs(1400L, 4100L))
        val clickJson = evalJs(wv, HotAutomationJs.buildClickClaimScript())
        val clickResult = try { JSONObject(clickJson) } catch (_: Exception) { null }
        val clicked = clickResult?.optBoolean("clicked", false) == true
        val clickedLabel = clickResult?.optCleanString("label")
        if (!clicked) {
            val msg = "Could not click Claim HOT button"
            store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(10), lastOutcome = msg) }
            store.appendLog(currentWallet.name, "$msg — no \"Claim HOT\" or \"Continue with HOT\" button matched", "warn")
            return EngineCheckOutcome("failed", message = msg, browserUsed = true)
        }

        store.appendLog(currentWallet.name, "Claim HOT tapped${clickedLabel?.let { " (\"$it\")" } ?: ""} — handling fee modal & on-chain settlement...")

        // Settle NeedGas ("Continue with HOT"), queue wait, and game.hot.tg RPC advancement
        var afterRpc: VaultStatus? = null
        var lastScreenText = ""
        val settleDeadline = System.currentTimeMillis() + HOT_SETTLE_MS
        while (System.currentTimeMillis() < settleDeadline) {
            delay(Jitter.naturalRandomMs(2100L, 4000L))
            val step = stepHotDom(wv, secret = null, accountId = currentWallet.accountId, allowImport = false)
            if (step.screenText.isNotBlank()) lastScreenText = step.screenText
            if (step.state == "clicked_continue_hot") {
                store.appendLog(currentWallet.name, "Confirmed HOT gas fee popup (Continue with HOT)")
                continue
            }

            afterRpc = chainStatus(currentWallet, settings) ?: afterRpc
            if (beforeRpc?.initialized == true && afterRpc?.initialized == true && afterRpc.lastHarvestedAtMs > beforeRpc.lastHarvestedAtMs) {
                break
            }

            val curParsed = HotScreenParser.parseHotScreen(lastScreenText)
            if (curParsed.readable && !curParsed.queued && !curParsed.filled && curParsed.minutesToFill != null) {
                val prevMins = beforeScreen?.minutesToFill
                if (beforeScreen?.filled == true || (prevMins != null && curParsed.minutesToFill >= prevMins + 5)) {
                    break
                }
            }
        }

        if (afterRpc == null || (beforeRpc != null && afterRpc.lastHarvestedAtMs == beforeRpc.lastHarvestedAtMs)) {
            afterRpc = chainStatus(currentWallet, settings) ?: afterRpc
        }

        val afterScreen = HotScreenParser.parseHotScreen(lastScreenText)
        var verdict = HotScreenParser.judgeClaim(beforeScreen, afterScreen, beforeRpc, afterRpc)

        if (verdict.state == "failed" && afterScreen.filled) {
            // HOT credits a claim on its own servers first and settles it on NEAR afterwards (see
            // HotScreenParser.judgeClaim), so a screen read too early can still show the old, full storage.
            // Wait and read once more; only a second still-full reading makes this run a failure.
            store.appendLog(currentWallet.name, "HOT storage still full — waiting 25s and reading once more before calling the claim failed")
            delay(HOT_FAILED_RECHECK_MS)
            var recheckStep = stepHotDom(wv, secret = null, accountId = currentWallet.accountId, allowImport = false)
            if (recheckStep.state == "clicked_continue_hot") {
                store.appendLog(currentWallet.name, "Confirmed HOT gas fee popup (Continue with HOT)")
                delay(Jitter.naturalRandomMs(2100L, 4000L))
                recheckStep = stepHotDom(wv, secret = null, accountId = currentWallet.accountId, allowImport = false)
            }
            if (recheckStep.screenText.isNotBlank()) lastScreenText = recheckStep.screenText
            afterRpc = chainStatus(currentWallet, settings) ?: afterRpc
            verdict = HotScreenParser.judgeClaim(beforeScreen, HotScreenParser.parseHotScreen(lastScreenText), beforeRpc, afterRpc)
        }

        val capMs = afterRpc?.capacityMs ?: beforeRpc?.capacityMs

        return when (verdict.state) {
            "verified" -> {
                val baseReady = verdict.nextClaimAtMs ?: System.currentTimeMillis() + (capMs ?: 7_200_000L)
                val nextAt = Jitter.nextClaimWithJitter(
                    baseReadyAtMs = baseReady,
                    minSec = settings.jitterMinSec,
                    maxSec = settings.jitterMaxSec,
                    capacityMs = capMs,
                    quietHoursEnabled = settings.quietHoursEnabled,
                    quietStartHour = settings.quietStartHour,
                    quietEndHour = settings.quietEndHour,
                )
                val gainStr = verdict.claimed?.let { "+${String.format("%.4f", it)} HOT" } ?: "Claimed HOT"
                val latestWallet = store.updateWallet(currentWallet.id) { cur ->
                    cur.copy(
                        initialized = true,
                        lastBalanceMoon = afterRpc?.balanceMoon ?: verdict.balance ?: cur.lastBalanceMoon,
                        // Never a guess: the chain's time may turn out to be later, and then the next sync would count it again.
                        lastHarvestedAtMs = afterRpc?.lastHarvestedAtMs ?: cur.lastHarvestedAtMs,
                        // The chain can still show the previous cycle here, see HotScreenParser.judgeClaim.
                        lastNextClaimAtMs = afterRpc?.nextClaimAtMs?.takeIf { it > System.currentTimeMillis() } ?: baseReady,
                        lastCapacityMs = afterRpc?.capacityMs ?: cur.lastCapacityMs,
                        scheduledClaimAtMs = nextAt,
                        lastCheckedAtMs = System.currentTimeMillis(),
                        lastOutcome = "$gainStr verified (${verdict.how})",
                    )
                } ?: currentWallet
                if (isNewClaim(wallet.protocol, beforeRpc?.lastHarvestedAtMs ?: wallet.lastHarvestedAtMs, afterRpc)) {
                    store.recordClaim(
                        ClaimRecord(
                            id = UUID.randomUUID().toString(),
                            walletId = currentWallet.id,
                            accountId = currentWallet.accountId,
                            walletName = currentWallet.name,
                            protocol = WalletAccount.PROTOCOL_HOT,
                            claimedMoon = verdict.claimed,
                            balanceMoon = verdict.balance ?: afterRpc?.balanceMoon,
                            harvestedAtMs = afterRpc?.lastHarvestedAtMs?.takeIf { it > 0L } ?: System.currentTimeMillis(),
                            how = verdict.how ?: "webview",
                        ),
                    )
                }
                store.appendLog(currentWallet.name, "HOT claim verified: $gainStr (${verdict.how})", "success")
                onClaimSuccess?.invoke(latestWallet, verdict.claimed, verdict.balance ?: afterRpc?.balanceMoon)
                EngineCheckOutcome("claimed", verdict.claimed, gainStr, browserUsed = true)
            }

            "failed" -> {
                val retryAt = Jitter.retryAtWithJitter(10)
                val reason = verdict.reason ?: "HOT storage state unchanged"
                store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = retryAt, lastOutcome = reason) }
                store.appendLog(currentWallet.name, "HOT claim failed: $reason${clickedLabel?.let { " (tapped: $it)" } ?: ""}", "warn")
                EngineCheckOutcome("failed", message = reason, browserUsed = true)
            }

            "pending" -> recheckHotClaimSoon(currentWallet, "HOT claim queued on NEAR — checking again in a few minutes")

            else -> recheckHotClaimSoon(
                currentWallet,
                "HOT claim not confirmed yet — retrying in a few minutes",
                detail = verdict.reason,
            )
        }
    }

    /**
     * The claim went to HOT, but its result isn't in yet. That is no failure: HOT settles on NEAR by itself, and the next
     * check records the claim from the chain.
     */
    private fun recheckHotClaimSoon(wallet: WalletAccount, message: String, detail: String? = null): EngineCheckOutcome {
        store.updateWallet(wallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(6), lastOutcome = message) }
        store.appendLog(wallet.name, if (detail == null) message else "$message ($detail)", "info")
        return EngineCheckOutcome("skipped_cooling", message = message, browserUsed = true)
    }

    /**
     * Gives up on importing a key. The user still has that key, so nothing is lost by starting over in a new profile. The
     * old one is erased once its page is closed (see [runWalletCheck]).
     *
     * A vault that the user may have made in this profile by hand stays, until they enable 24/7 with a key or wipe it. They
     * can have done that in Eclipse 2.2.0, which imported keys into the first profile, or in the Vault Browser just now.
     */
    private fun resetAfterFailedImport(wallet: WalletAccount, reason: String) {
        changeIfSameSignIn(wallet) { cur ->
            val keepProfile = cur.profileGen == 0 || cur.id == walletInBrowser
            cur.copy(
                autoClaimEnabled = false,
                authMode = WalletAccount.AUTH_NONE,
                encryptedSecret = null,
                encryptedPassword = null,
                keyShredded = false,
                profileGen = if (keepProfile) cur.profileGen else cur.profileGen + 1,
                scheduledClaimAtMs = 0L,
                lastOutcome = reason,
            )
        }
    }

    /**
     * Switches 24/7 off but keeps the wallet's sign-in. The trouble may be temporary, and the vault in that profile may be
     * the only copy of a key that the user has.
     */
    private fun pauseWallet(wallet: WalletAccount, reason: String, change: (WalletAccount) -> WalletAccount = { it }) {
        changeIfSameSignIn(wallet) { cur ->
            change(cur).copy(autoClaimEnabled = false, scheduledClaimAtMs = 0L, lastOutcome = reason)
        }
    }

    /** A check only speaks for the sign-in that it started with. If the user has saved a new one since, leave that alone. */
    private fun changeIfSameSignIn(wallet: WalletAccount, change: (WalletAccount) -> WalletAccount) {
        store.updateWallet(wallet.id) { cur -> if (isSameSignIn(cur, wallet)) change(cur) else cur }
        ClaimScheduler.scheduleNextAlarm(appContext, store)
    }

    /** A new key always comes with a new generation. So the same key counts as the same sign-in, sealed or not. */
    private fun isSameSignIn(a: WalletAccount, b: WalletAccount): Boolean =
        a.profileGen == b.profileGen && a.authMode == b.authMode && a.encryptedPassword == b.encryptedPassword

    private fun isImportPending(wallet: WalletAccount): Boolean =
        wallet.authMode == WalletAccount.AUTH_KEY && !wallet.keyShredded

    /**
     * The wallet's profile seems to hold no vault (any more). The sign-in stays saved, in case that was wrong: then Enable
     * 24/7 picks up where it was.
     */
    private fun handleSignedOut(
        wallet: WalletAccount,
        vaultName: String,
        onManualAttentionNeeded: ((WalletAccount, String) -> Unit)?,
    ): EngineCheckOutcome {
        val msg = when {
            isImportPending(wallet) -> "Could not import your key into $vaultName — enable 24/7 with it once more"
            wallet.authMode == WalletAccount.AUTH_KEY ->
                "$vaultName is not signed in — tap Enable 24/7, with your key if this comes back"
            else -> "$vaultName is not signed in — tap Enable 24/7"
        }
        if (isImportPending(wallet)) resetAfterFailedImport(wallet, msg) else pauseWallet(wallet, msg)
        return needsLogin(wallet, msg, "warn", onManualAttentionNeeded)
    }

    private fun handleWrongAccount(wallet: WalletAccount, detected: String): String {
        val found = shortId(detected)
        val expected = shortId(wallet.accountId)
        if (isImportPending(wallet)) {
            return "Key belongs to $found, expected $expected".also { resetAfterFailedImport(wallet, it) }
        }
        // Only someone who signed in themselves knows the vault's password and can open it to switch.
        val fix = if (wallet.authMode == WalletAccount.AUTH_SESSION) "switch accounts in Vault" else "enable 24/7 again with your key"
        return "Vault belongs to $found, expected $expected — $fix".also { pauseWallet(wallet, it) }
    }

    private fun handleRejectedPassword(wallet: WalletAccount): String = when {
        isImportPending(wallet) -> {
            val msg = if (WebViewProfileHelper.isMultiProfileSupported()) {
                "Could not open an older Meteor vault — enable 24/7 with your key once more to start fresh"
            } else {
                "Another wallet's vault blocked this one — update Android System WebView, then enable 24/7 again"
            }
            msg.also { resetAfterFailedImport(wallet, it) }
        }
        wallet.authMode == WalletAccount.AUTH_SESSION ->
            "Meteor rejected the saved password — open Vault and save it again".also { msg ->
                pauseWallet(wallet, msg) { it.copy(encryptedPassword = null) }
            }
        else ->
            "Meteor rejected Eclipse's vault password — enable 24/7 again with your key".also { pauseWallet(wallet, it) }
    }

    private fun shortId(accountId: String): String =
        if (accountId.length <= 24) accountId else "${accountId.take(8)}…${accountId.takeLast(6)}"

    private fun needsLogin(
        wallet: WalletAccount,
        message: String,
        level: String,
        onManualAttentionNeeded: ((WalletAccount, String) -> Unit)?,
    ): EngineCheckOutcome {
        store.appendLog(wallet.name, message, level)
        onManualAttentionNeeded?.invoke(wallet, message)
        return EngineCheckOutcome("needs_login", message = message, browserUsed = true)
    }

    private fun shredKeyIfImported(wallet: WalletAccount): WalletAccount {
        var shredded = false
        val updated = store.updateWallet(wallet.id) { cur ->
            // With another sign-in, the saved key is a newer one, which is yet to be imported.
            shredded = isSameSignIn(cur, wallet) && isImportPending(cur)
            if (!shredded) return@updateWallet cur
            cur.copy(
                encryptedSecret = null,
                keyShredded = true,
                lastOutcome = "Key sealed & raw ciphertext shredded",
            )
        }
        if (!shredded || updated == null) return wallet
        store.appendLog(updated.name, "Key imported into isolated vault & raw key ciphertext shredded", "success")
        return updated
    }

    private suspend fun executeBrowserFlow(
        wv: WebView,
        wallet: WalletAccount,
        settings: AppSettings,
        beforeRpc: VaultStatus?,
        password: String?,
        secret: String?,
        provisionOnly: Boolean,
        onClaimSuccess: ((WalletAccount, Double?, Double?) -> Unit)?,
        onManualAttentionNeeded: ((WalletAccount, String) -> Unit)?,
    ): EngineCheckOutcome {
        val allowImport = isImportPending(wallet) && !secret.isNullOrBlank()
        loadPage(wv, if (allowImport) NearMoonMath.METEOR_IMPORT_URL else NearMoonMath.METEOR_HARVEST_URL)

        var currentWallet = wallet
        var setupReloads = 0
        var failedLoads = 0
        var beforeScreen: ParsedMoonScreen? = null
        var readyStep: JsStepResult? = null
        var lastState = "loading"
        var lastLoggedState = ""
        var onHomeSinceMs = 0L
        var lastHarvestNavAtMs = 0L
        var needsSetupSinceMs = 0L
        var lockedSinceMs = 0L

        val fastStates = setOf(
            "loading", "import_loading", "clicked_import_existing", "password_filled",
            "password_submitted", "method_selecting", "method_chosen", "secret_filled",
            "find_clicked", "secret_wait", "account_picked", "pick_account_wait",
            "import_finishing", "on_wallet_home", "wallet_loading_moon",
        )
        // What Meteor only draws once the vault is open. The other wallet states also show for a moment while it is locked.
        val openVaultStates = setOf("harvest_ready", "harvest_cooling", "needs_init")
        val walletStates = openVaultStates + setOf("on_wallet_home", "wallet_loading_moon")
        val silentStates = setOf("needs_setup", "blocked_origin", "unlock_needed_no_password")

        val navDeadline = System.currentTimeMillis() + 105_000L
        while (System.currentTimeMillis() < navDeadline) {
            delay(if (lastState in fastStates) Jitter.naturalRandomMs(750L, 1150L) else Jitter.naturalRandomMs(1200L, 2100L))
            val step = stepDom(wv, password, secret, currentWallet.accountId, allowImport)
            lastState = step.state

            if (step.state != "on_wallet_home") {
                onHomeSinceMs = 0L
            } else if (onHomeSinceMs == 0L) {
                onHomeSinceMs = System.currentTimeMillis()
            }

            if (step.state != lastLoggedState && step.state !in silentStates && step.detail.isNotBlank()) {
                lastLoggedState = step.state
                store.appendLog(currentWallet.name, step.detail)
                if (provisionOnly) {
                    store.updateWallet(currentWallet.id) { it.copy(lastOutcome = step.detail.take(80)) }
                }
            }

            if (isPageMissing(step)) {
                if (failedLoads == MAX_RELOADS) return noConnection(currentWallet, "Meteor")
                failedLoads += 1
                delay(Jitter.naturalRandomMs(6_000L, 8_000L))
                loadPage(wv, if (isImportPending(currentWallet)) NearMoonMath.METEOR_IMPORT_URL else NearMoonMath.METEOR_HARVEST_URL)
                continue
            }

            if (step.state == "blocked_origin") {
                val url = step.url
                if (url.isEmpty() || url == "about:blank" || url.startsWith(ERROR_PAGE_SCHEME)) continue
                if (!SecurityAudit.isAllowedMeteorUrl(url)) {
                    val msg = "Blocked unexpected redirect off wallet.meteorwallet.app"
                    store.appendLog(currentWallet.name, msg, "error")
                    return EngineCheckOutcome("blocked", message = msg, browserUsed = true)
                }
                continue
            }

            if (step.state == "blocked_waf") {
                val msg = "Meteor blocked this network IP; open Vault Browser or switch Wi-Fi/mobile data"
                store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(20), lastOutcome = msg) }
                store.appendLog(currentWallet.name, msg, "warn")
                onManualAttentionNeeded?.invoke(currentWallet, msg)
                return EngineCheckOutcome("blocked", message = msg, browserUsed = true)
            }

            if (step.state == "import_failed" || step.state == "import_wrong_account") {
                val msg = step.detail.ifBlank { "Could not import wallet into Meteor" }
                resetAfterFailedImport(currentWallet, msg)
                return needsLogin(currentWallet, msg, "error", onManualAttentionNeeded)
            }

            if (step.state == "unlock_rejected") {
                return needsLogin(currentWallet, handleRejectedPassword(currentWallet), "error", onManualAttentionNeeded)
            }

            if (step.state == "unlock_needed_no_password") {
                // A vault without a password opens by itself a moment later, so it only counts as locked if it stays that way.
                if (lockedSinceMs == 0L) lockedSinceMs = System.currentTimeMillis()
                if (System.currentTimeMillis() - lockedSinceMs < LOCKED_CONFIRM_MS) continue
                val msg = "Meteor is locked — open Vault and save your Meteor password to run 24/7"
                pauseWallet(currentWallet, msg)
                return needsLogin(currentWallet, msg, "warn", onManualAttentionNeeded)
            }
            lockedSinceMs = 0L

            if (step.state == "needs_setup") {
                // Meteor can show this for a moment while it starts, so it only counts when it stays, also after a reload.
                if (needsSetupSinceMs == 0L) needsSetupSinceMs = System.currentTimeMillis()
                if (System.currentTimeMillis() - needsSetupSinceMs < SETUP_SCREEN_CONFIRM_MS) continue
                if (setupReloads < (if (allowImport) 2 else 1)) {
                    setupReloads += 1
                    needsSetupSinceMs = 0L
                    if (allowImport) store.appendLog(currentWallet.name, "Importing wallet into isolated on-device WebView...")
                    loadPage(wv, if (allowImport) NearMoonMath.METEOR_IMPORT_URL else NearMoonMath.METEOR_HARVEST_URL)
                    delay(1200L)
                    continue
                }
                return handleSignedOut(currentWallet, "Meteor", onManualAttentionNeeded)
            }
            needsSetupSinceMs = 0L

            // Account-mismatch defense + import-once key shredding whenever on a /wallet route
            if (step.state in walletStates) {
                val detected = step.detectedAccountId
                if (detected != null && !detected.equals(currentWallet.accountId, ignoreCase = true)) {
                    val msg = handleWrongAccount(currentWallet, detected)
                    return needsLogin(currentWallet, msg, "error", onManualAttentionNeeded)
                }

                if (detected != null && (isImportPending(currentWallet) || step.state in openVaultStates)) {
                    if (isImportPending(currentWallet)) {
                        delay(700L)
                        withContext(Dispatchers.Main) { WebViewProfileHelper.saveCookies(wv) }
                        currentWallet = shredKeyIfImported(currentWallet)
                    }

                    if (provisionOnly && beforeRpc?.isReady != true) {
                        val baseReady = beforeRpc?.takeIf { it.initialized && it.nextClaimAtMs > System.currentTimeMillis() }?.nextClaimAtMs
                            ?: Jitter.retryAtWithJitter(15)
                        val nextAt = Jitter.nextClaimWithJitter(
                            baseReadyAtMs = baseReady,
                            minSec = settings.jitterMinSec,
                            maxSec = settings.jitterMaxSec,
                            capacityMs = beforeRpc?.capacityMs,
                            quietHoursEnabled = settings.quietHoursEnabled,
                            quietStartHour = settings.quietStartHour,
                            quietEndHour = settings.quietEndHour,
                        )
                        val armed = if (currentWallet.authMode == WalletAccount.AUTH_KEY) {
                            "Key verified & shredded · 24/7 armed"
                        } else {
                            "Meteor sign-in verified · 24/7 armed"
                        }
                        changeIfSameSignIn(currentWallet) { it.copy(scheduledClaimAtMs = nextAt, lastOutcome = armed) }
                        return EngineCheckOutcome("skipped_cooling", message = armed, browserUsed = true)
                    }
                }
            }

            if (step.state == "on_wallet_home") {
                val nowNav = System.currentTimeMillis()
                if (onHomeSinceMs > 0L && nowNav - onHomeSinceMs > 22_000L && nowNav - lastHarvestNavAtMs > 22_000L) {
                    lastHarvestNavAtMs = nowNav
                    loadPage(wv, NearMoonMath.METEOR_HARVEST_URL)
                }
                delay(900L)
                continue
            }

            if (step.state == "import_loading" || step.state == "wallet_loading_moon") {
                continue
            }

            if (step.state == "needs_init") {
                val msg = "Harvest Moon not initialized for this wallet yet"
                store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(60), lastOutcome = msg) }
                store.appendLog(currentWallet.name, msg, "warn")
                return EngineCheckOutcome("failed", message = msg, browserUsed = true)
            }

            if (step.state == "harvest_ready") {
                beforeScreen = MoonScreenParser.parseMoonScreen(step.screenText)
                readyStep = step
                break
            }

            if (step.state == "harvest_cooling") {
                val screen = MoonScreenParser.parseMoonScreen(step.screenText)
                val baseReady = beforeRpc?.takeIf { it.initialized && it.nextClaimAtMs > System.currentTimeMillis() }?.nextClaimAtMs
                    ?: screen.nextHarvestSeconds?.let { System.currentTimeMillis() + it * 1000L }
                    ?: Jitter.retryAtWithJitter(15)
                val nextAt = Jitter.nextClaimWithJitter(
                    baseReadyAtMs = baseReady,
                    minSec = settings.jitterMinSec,
                    maxSec = settings.jitterMaxSec,
                    capacityMs = beforeRpc?.capacityMs,
                    quietHoursEnabled = settings.quietHoursEnabled,
                    quietStartHour = settings.quietStartHour,
                    quietEndHour = settings.quietEndHour,
                )
                store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = nextAt, lastOutcome = "Vault still cooling") }
                store.appendLog(currentWallet.name, "Harvest button cooling; scheduled next jittered check")
                return EngineCheckOutcome("skipped_cooling", message = "Vault cooling", browserUsed = true)
            }
        }

        if (readyStep == null) {
            val msg = when {
                lastState != "unlock_submitted" -> "Timed out loading Harvest Moon ($lastState)"
                // Meteor never said that the password is wrong, so this may pass by itself.
                wallet.authMode == WalletAccount.AUTH_SESSION ->
                    "Timed out unlocking Meteor — if this comes back, $SAVE_PASSWORD_AGAIN"
                else -> "Timed out unlocking Meteor — if this comes back, enable 24/7 again with your key"
            }
            store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(10), lastOutcome = msg) }
            store.appendLog(currentWallet.name, msg, "warn")
            return EngineCheckOutcome("failed", message = msg, browserUsed = true)
        }

        // Human pause before tapping Harvest
        delay(Jitter.naturalRandomMs(1400L, 4100L))
        val clickJson = evalJs(wv, MeteorAutomationJs.buildClickHarvestScript())
        val clicked = try { JSONObject(clickJson).optBoolean("clicked", false) } catch (_: Exception) { false }
        if (!clicked) {
            val msg = "Could not click Harvest button"
            store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = Jitter.retryAtWithJitter(10), lastOutcome = msg) }
            store.appendLog(currentWallet.name, msg, "warn")
            return EngineCheckOutcome("failed", message = msg, browserUsed = true)
        }

        store.appendLog(currentWallet.name, "Harvest tapped — settling reward modal & on-chain state...")

        // Settle modals + verify on-chain RPC timestamp advancement
        var afterRpc: VaultStatus? = null
        var lastScreenText = ""
        val settleDeadline = System.currentTimeMillis() + 45_000L
        while (System.currentTimeMillis() < settleDeadline) {
            delay(Jitter.naturalRandomMs(1900L, 3800L))
            val step = stepDom(wv, password, secret, currentWallet.accountId, allowImport = false)
            if (step.screenText.isNotBlank()) lastScreenText = step.screenText

            afterRpc = chainStatus(currentWallet, settings) ?: afterRpc
            if (beforeRpc?.initialized == true && afterRpc?.initialized == true && afterRpc.lastHarvestedAtMs > beforeRpc.lastHarvestedAtMs) {
                delay(1200L)
                stepDom(wv, password, secret, currentWallet.accountId, allowImport = false)
                break
            }

            val curParsed = MoonScreenParser.parseMoonScreen(lastScreenText)
            if (curParsed.modalState == null && curParsed.nextHarvestSeconds != null) {
                break
            }
        }

        if (afterRpc == null || (beforeRpc != null && afterRpc.lastHarvestedAtMs == beforeRpc.lastHarvestedAtMs)) {
            afterRpc = chainStatus(currentWallet, settings) ?: afterRpc
        }

        val afterScreen = MoonScreenParser.parseMoonScreen(lastScreenText)
        val verdict = MoonScreenParser.judgeClaim(beforeScreen, afterScreen, beforeRpc, afterRpc)
        val capMs = afterRpc?.capacityMs ?: beforeRpc?.capacityMs

        return when (verdict.state) {
            "verified" -> {
                val baseReady = verdict.nextClaimAtMs ?: System.currentTimeMillis() + (capMs ?: 7_200_000L)
                val nextAt = Jitter.nextClaimWithJitter(
                    baseReadyAtMs = baseReady,
                    minSec = settings.jitterMinSec,
                    maxSec = settings.jitterMaxSec,
                    capacityMs = capMs,
                    quietHoursEnabled = settings.quietHoursEnabled,
                    quietStartHour = settings.quietStartHour,
                    quietEndHour = settings.quietEndHour,
                )
                val gainStr = verdict.claimed?.let { "+${String.format("%.4f", it)} MOON" } ?: "Claimed"
                val latestWallet = store.updateWallet(currentWallet.id) { cur ->
                    cur.copy(
                        initialized = true,
                        lastBalanceMoon = afterRpc?.balanceMoon ?: verdict.balance ?: cur.lastBalanceMoon,
                        lastHarvestedAtMs = afterRpc?.lastHarvestedAtMs ?: System.currentTimeMillis(),
                        lastNextClaimAtMs = afterRpc?.nextClaimAtMs?.takeIf { it > System.currentTimeMillis() } ?: baseReady,
                        lastCapacityMs = afterRpc?.capacityMs ?: cur.lastCapacityMs,
                        scheduledClaimAtMs = nextAt,
                        lastCheckedAtMs = System.currentTimeMillis(),
                        lastOutcome = "$gainStr verified (${verdict.how})",
                    )
                } ?: currentWallet
                if (isNewClaim(wallet.protocol, beforeRpc?.lastHarvestedAtMs ?: wallet.lastHarvestedAtMs, afterRpc)) {
                    store.recordClaim(
                        ClaimRecord(
                            id = UUID.randomUUID().toString(),
                            walletId = currentWallet.id,
                            accountId = currentWallet.accountId,
                            walletName = currentWallet.name,
                            claimedMoon = verdict.claimed,
                            balanceMoon = verdict.balance ?: afterRpc?.balanceMoon,
                            harvestedAtMs = afterRpc?.lastHarvestedAtMs?.takeIf { it > 0L } ?: System.currentTimeMillis(),
                            how = verdict.how ?: "webview",
                        ),
                    )
                }
                store.appendLog(currentWallet.name, "Harvest verified: $gainStr (${verdict.how})", "success")
                onClaimSuccess?.invoke(latestWallet, verdict.claimed, verdict.balance ?: afterRpc?.balanceMoon)
                EngineCheckOutcome("claimed", verdict.claimed, gainStr, browserUsed = true)
            }

            "failed" -> {
                val retryAt = Jitter.retryAtWithJitter(10)
                val reason = verdict.reason ?: "Harvest state unchanged"
                store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = retryAt, lastOutcome = reason) }
                store.appendLog(currentWallet.name, "Claim failed: $reason", "warn")
                EngineCheckOutcome("failed", message = reason, browserUsed = true)
            }

            else -> {
                val nextAt = Jitter.retryAtWithJitter(15)
                val reason = verdict.reason ?: "Unverified screen state"
                store.updateWallet(currentWallet.id) { it.copy(scheduledClaimAtMs = nextAt, lastOutcome = reason) }
                store.appendLog(currentWallet.name, "Claim uncertain: $reason", "info")
                EngineCheckOutcome("failed", message = reason, browserUsed = true)
            }
        }
    }

    companion object {
        /** Ends each message that asks for this, and tells the Vault Browser to ask for the password although one is saved. */
        const val SAVE_PASSWORD_AGAIN = "save your password again in Vault"

        /**
         * Whether a check still makes sense when its turn comes. It may have waited for another check of the same wallet, or
         * 24/7 was switched off meanwhile. Only the background loop checks a wallet because it is due.
         */
        internal fun isStillWanted(wallet: WalletAccount, force: Boolean, provisionOnly: Boolean, nowMs: Long): Boolean = when {
            force -> wallet.autoClaimEnabled || wallet.authMode != WalletAccount.AUTH_NONE
            provisionOnly -> wallet.autoClaimEnabled
            else -> wallet.autoClaimEnabled && wallet.scheduledClaimAtMs <= nowMs
        }

        /**
         * Whether to record a claim that the screen has confirmed. Not if NEAR doesn't show it yet: then the next sync records
         * it ([NearRpcClient.saveStatus]), and it would count twice. That sync doesn't record a wallet's very first claim.
         */
        internal fun isNewClaim(protocol: String, previousHarvestMs: Long, after: VaultStatus?): Boolean = when {
            previousHarvestMs <= 0L -> true
            after == null -> protocol == WalletAccount.PROTOCOL_MOON // HOT shows a claim before it is on NEAR
            else -> after.lastHarvestedAtMs > previousHarvestMs
        }

        // Limits for a whole check. They are longer than all its steps together, so they only end one that got stuck.
        private const val MOON_CHECK_LIMIT_MS = 285_000L
        private const val HOT_CHECK_LIMIT_MS = 375_000L

        /** How long one check can hold the engine at most, see [isClaimInProgress]. */
        const val LONGEST_CHECK_MS = HOT_CHECK_LIMIT_MS + 15_000L

        private const val PAGE_DRAW_MS = 200L
        private const val PAGE_ANSWER_LIMIT_MS = 10_000L
        private const val CHAIN_PRECHECK_LIMIT_MS = 30_000L
        private const val CHAIN_ANSWER_LIMIT_MS = 9_000L
        private const val SETUP_SCREEN_CONFIRM_MS = 4_000L
        private const val LOCKED_CONFIRM_MS = 6_000L

        /** A phone that has just woken up may need a moment until it's online. */
        private const val MAX_RELOADS = 2
        private const val ERROR_PAGE_SCHEME = "chrome-error:"

        /** HOT settles a claim on NEAR after crediting it, which takes a while when the chain is busy. */
        private const val HOT_SETTLE_MS = 120_000L

        /** One more look before a still-full screen counts as a failed claim: the credit can land after the settle wait. */
        private const val HOT_FAILED_RECHECK_MS = 25_000L
        private const val HOT_EARLIER_CLAIM_WAIT_MS = 45_000L
    }
}
