package app.meteorclaimer.moon.ui

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import app.meteorclaimer.moon.core.NearMoonMath
import app.meteorclaimer.moon.core.SecurityAudit
import app.meteorclaimer.moon.core.ServiceLocator
import app.meteorclaimer.moon.core.WalletAccount
import app.meteorclaimer.moon.engine.ClaimForegroundService
import app.meteorclaimer.moon.engine.ClaimScheduler
import app.meteorclaimer.moon.engine.EngineCheckOutcome
import app.meteorclaimer.moon.engine.WebViewProfileHelper
import app.meteorclaimer.moon.update.AppUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AndroidBridge(
    private val activity: MainActivity,
    private val pushStateCallback: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeClaimWalletIds = ConcurrentHashMap.newKeySet<String>()

    fun buildStateJson(): String {
        val ctx = activity.applicationContext
        val store = ServiceLocator.store
        val wallets = store.getWallets()
        val claims = store.getClaims()
        val settings = store.getSettings()
        val logs = store.getLogs()

        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val batteryUnrestricted = pm.isIgnoringBatteryOptimizations(ctx.packageName)
        val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val exactAlarmsAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }

        val walletsArr = JSONArray()
        for (w in wallets) {
            walletsArr.put(
                JSONObject().apply {
                    put("id", w.id)
                    put("name", w.name)
                    put("accountId", w.accountId)
                    put("protocol", w.protocol)
                    put("autoClaimEnabled", w.autoClaimEnabled)
                    put("authMode", w.authMode)
                    put("profileGen", w.profileGen)
                    put("hasSecret", !w.encryptedSecret.isNullOrEmpty())
                    put("keyShredded", w.keyShredded)
                    put("claiming", activeClaimWalletIds.contains(w.id))
                    put("initialized", w.initialized)
                    put("lastBalanceMoon", w.lastBalanceMoon)
                    put("lastRatePerHour", w.lastRatePerHour)
                    put("lastVaultLevel", w.lastVaultLevel)
                    put("lastLabLevel", w.lastLabLevel)
                    put("lastCapacityMs", w.lastCapacityMs)
                    put("lastHarvestedAtMs", w.lastHarvestedAtMs)
                    put("lastNextClaimAtMs", w.lastNextClaimAtMs)
                    put("scheduledClaimAtMs", w.scheduledClaimAtMs)
                    put("lastCheckedAtMs", w.lastCheckedAtMs)
                    put("lastOutcome", w.lastOutcome ?: "")
                },
            )
        }

        val claimsArr = JSONArray()
        for (c in claims) {
            claimsArr.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("walletId", c.walletId)
                    put("accountId", c.accountId)
                    put("walletName", c.walletName)
                    put("protocol", c.protocol)
                    put("claimedMoon", c.claimedMoon ?: JSONObject.NULL)
                    put("balanceMoon", c.balanceMoon ?: JSONObject.NULL)
                    put("harvestedAtMs", c.harvestedAtMs)
                    put("how", c.how)
                },
            )
        }

        val logsArr = JSONArray()
        for (l in logs) {
            logsArr.put(
                JSONObject().apply {
                    put("atMs", l.atMs)
                    put("source", l.source)
                    put("level", l.level)
                    put("message", l.message)
                },
            )
        }

        return JSONObject().apply {
            put("nowMs", System.currentTimeMillis())
            put("wallets", walletsArr)
            put("claims", claimsArr)
            put("logs", logsArr)
            put(
                "settings",
                JSONObject().apply {
                    put("rpcUrl", settings.rpcUrl)
                    put("watcherEnabled", settings.watcherEnabled)
                    put("jitterMinSec", settings.jitterMinSec)
                    put("jitterMaxSec", settings.jitterMaxSec)
                    put("quietHoursEnabled", settings.quietHoursEnabled)
                    put("quietStartHour", settings.quietStartHour)
                    put("quietEndHour", settings.quietEndHour)
                    put("screenShieldEnabled", settings.screenShieldEnabled)
                    put("biometricLockEnabled", settings.biometricLockEnabled)
                },
            )
            put(
                "systemHealth",
                JSONObject().apply {
                    put("watcherRunning", ClaimForegroundService.isRunning.get())
                    put("batteryUnrestricted", batteryUnrestricted)
                    put("notificationsGranted", notificationsGranted)
                    put("exactAlarmsAllowed", exactAlarmsAllowed)
                    put("multiProfileSupported", WebViewProfileHelper.isMultiProfileSupported())
                    put("sdkInt", Build.VERSION.SDK_INT)
                },
            )
            put(
                "security",
                JSONObject().apply {
                    put("keystoreLevel", ServiceLocator.crypto.getHardwareLevel())
                    put("apkSignatureValid", SecurityAudit.isApkSignatureValid(ctx))
                    put("certSha256Short", SecurityAudit.formatShortFingerprint(SecurityAudit.getApkCertSha256(ctx)))
                    put("debuggerAttached", SecurityAudit.isDebuggerAttached())
                    put("rootDetected", SecurityAudit.isRootIndicatorPresent())
                    put("deviceSecure", DeviceAuthHelper.isDeviceSecure(ctx))
                    put("userCasBlocked", true)
                    put("autofillShield", true)
                    put("shreddedVaultCount", wallets.count { it.autoClaimEnabled && it.keyShredded })
                },
            )
            put("update", AppUpdater.stateJson(ctx))
        }.toString()
    }

    @JavascriptInterface
    fun getState(): String = buildStateJson()

    @JavascriptInterface
    fun syncAllNow(): String {
        scope.launch {
            val store = ServiceLocator.store
            val settings = store.getSettings()
            val wallets = store.getWallets()
            wallets.map { w ->
                async {
                    runCatching { ServiceLocator.rpc.syncWallet(store, w, settings) }
                }
            }.awaitAll()
            pushStateCallback()
        }
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun addWallet(rawJson: String): String {
        return try {
            val input = JSONObject(rawJson)
            val accountId = NearMoonMath.normalizeNearAccountId(input.optString("accountId"))
            if (!NearMoonMath.isValidNearAccountId(accountId)) {
                return errorJson("Enter a valid NEAR ID (e.g. name.near, name.tg, or 64-char hex).")
            }
            val protocol = if (input.optString("protocol") == WalletAccount.PROTOCOL_HOT) {
                WalletAccount.PROTOCOL_HOT
            } else {
                WalletAccount.PROTOCOL_MOON
            }
            val label = input.optString("name", "").trim().ifEmpty { accountId }.take(48)
            val store = ServiceLocator.store
            val current = store.getWallets()
            if (current.any { it.accountId == accountId && it.protocol == protocol }) {
                return errorJson("This NEAR account is already added in ${if (protocol == WalletAccount.PROTOCOL_HOT) "HOT Wallet" else "Harvest Moon"}.")
            }
            if (current.size >= MAX_WALLETS) {
                return errorJson("Up to $MAX_WALLETS wallets can be added on one phone.")
            }

            val wallet = WalletAccount(
                id = UUID.randomUUID().toString(),
                name = label,
                accountId = accountId,
                protocol = protocol,
            )
            store.changeWallets { it + wallet }
            store.appendLog(label, "Added ${wallet.tokenSymbol} wallet ($accountId)")

            scope.launch {
                runCatching { ServiceLocator.rpc.syncWallet(store, wallet, store.getSettings()) }
                pushStateCallback()
            }
            JSONObject().put("ok", true).put("walletId", wallet.id).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to add wallet")
        }
    }

    @JavascriptInterface
    fun renameWallet(rawJson: String): String {
        return try {
            val input = JSONObject(rawJson)
            val id = input.getString("id")
            val nextName = input.optString("name", "").trim().take(48)
            if (nextName.isEmpty()) return errorJson("Wallet label cannot be empty.")
            val updated = ServiceLocator.store.updateWallet(id) { it.copy(name = nextName) }
                ?: return errorJson("Wallet not found.")
            ServiceLocator.store.appendLog(updated.name, "Renamed label")
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to rename wallet")
        }
    }

    @JavascriptInterface
    fun removeWallet(rawJson: String): String {
        return try {
            val id = JSONObject(rawJson).getString("id")
            val store = ServiceLocator.store
            val target = store.getWallets().firstOrNull { it.id == id }
                ?: return errorJson("Wallet not found.")
            store.changeWallets { wallets -> wallets.filterNot { it.id == id } }

            eraseOldSignIn(target)
            scope.launch {
                ClaimScheduler.scheduleNextAlarm(activity.applicationContext, store)
                store.appendLog(target.name, "Removed wallet and wiped local session/key")
            }
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to remove wallet")
        }
    }

    @JavascriptInterface
    fun enableAutoClaimKey(rawJson: String): String {
        return try {
            val input = JSONObject(rawJson)
            val id = input.getString("id")
            val secret = input.optString("secret", "").trim()
            if (!NearMoonMath.isValidSecretCredential(secret)) {
                return errorJson("Enter a valid NEAR private key (ed25519:...) or 12/24 recovery words.")
            }

            if (!SecurityAudit.isSafeForVaultCrypto(activity.applicationContext)) {
                return errorJson("Android Keystore refused sealing (debugger or tampered APK detected).")
            }

            val store = ServiceLocator.store
            val wallet = store.getWallets().firstOrNull { it.id == id }
                ?: return errorJson("Wallet not found.")
            val aad = ServiceLocator.crypto.buildAad(wallet.id, wallet.accountId, wallet.protocol)
            val encrypted = ServiceLocator.crypto.encrypt(secret, aad)
                ?: return errorJson("Android Keystore encryption failed.")

            store.updateWallet(id) { cur ->
                cur.copy(
                    autoClaimEnabled = true,
                    authMode = WalletAccount.AUTH_KEY,
                    encryptedSecret = encrypted,
                    encryptedPassword = null,
                    keyShredded = false,
                    // If this wallet's profile already held a vault, Meteor would ask for that vault's password first.
                    profileGen = cur.profileGen + 1,
                    lastOutcome = "Importing & shredding key into isolated vault…",
                )
            }
            eraseOldSignIn(wallet)
            turnOnWatcher()
            activity.runOnUiThread {
                activity.scrubClipboardIfSensitive(force = true)
            }
            store.appendLog(wallet.name, "Sealed key with hardware Keystore · clipboard scrubbed")

            provisionAndArmWallet(id)
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to enable 24/7")
        }
    }

    @JavascriptInterface
    fun openVaultBrowser(rawJson: String): String {
        return try {
            val input = JSONObject(rawJson)
            val id = input.getString("id")
            val enableSessionOnSave = input.optBoolean("enableSessionOnSave", false)
            val wallet = ServiceLocator.store.getWallets().firstOrNull { it.id == id }
                ?: return errorJson("Wallet not found.")

            val isSealed = wallet.authMode == WalletAccount.AUTH_KEY && wallet.keyShredded
            if (enableSessionOnSave && isSealed && !wallet.autoClaimEnabled) {
                resumeSealedWallet(wallet)
                return JSONObject().put("ok", true).toString()
            }
            activity.runOnUiThread {
                if (WebViewProfileHelper.mayHoldVault(wallet)) {
                    // Without a screen lock, this lets everyone through without asking.
                    val asksWhoItIs = DeviceAuthHelper.isDeviceSecure(activity)
                    DeviceAuthHelper.authenticate(
                        activity = activity,
                        title = "Unlock ${wallet.name} Vault",
                        subtitle = "Verify identity before opening isolated Vault Browser",
                        onSuccess = { activity.openVaultBrowserOverlay(id, enableSessionOnSave, userVerified = asksWhoItIs) },
                        onError = { msg -> activity.notifyUiToast(msg, isError = true) },
                    )
                } else {
                    activity.openVaultBrowserOverlay(id, enableSessionOnSave, userVerified = false)
                }
            }
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Could not open Vault Browser")
        }
    }

    @JavascriptInterface
    fun disableAutoClaim(rawJson: String): String {
        return try {
            val id = JSONObject(rawJson).getString("id")
            val store = ServiceLocator.store
            val wallet = store.updateWallet(id) { cur ->
                cur.copy(
                    autoClaimEnabled = false,
                    authMode = WalletAccount.AUTH_NONE,
                    encryptedSecret = null,
                    encryptedPassword = null,
                    keyShredded = false,
                    profileGen = cur.profileGen + 1,
                    scheduledClaimAtMs = 0L,
                    lastOutcome = "24/7 disabled & local key wiped",
                )
            } ?: return errorJson("Wallet not found.")

            eraseOldSignIn(wallet)
            scope.launch {
                ClaimScheduler.scheduleNextAlarm(activity.applicationContext, store)
                store.appendLog(wallet.name, "Disabled 24/7 & shredded local session/key")
            }
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to disable auto-claim")
        }
    }

    @JavascriptInterface
    fun triggerClaimNow(rawJson: String): String {
        return try {
            val id = JSONObject(rawJson).getString("id")
            val wallet = ServiceLocator.store.getWallets().firstOrNull { it.id == id }
                ?: return errorJson("Wallet not found.")
            if (wallet.authMode == WalletAccount.AUTH_NONE) {
                return errorJson("Enable 24/7 or sign in via Vault Browser first.")
            }
            if (!activeClaimWalletIds.add(id)) {
                return JSONObject().put("ok", true).put("message", "${wallet.name} check already running...").toString()
            }
            pushStateCallback()
            scope.launch {
                try {
                    val outcome = ServiceLocator.engine.runWalletCheck(
                        walletId = id,
                        force = true,
                        onManualAttentionNeeded = ::notifyIfAway,
                    )
                    ClaimScheduler.scheduleNextAlarm(activity.applicationContext, ServiceLocator.store)
                    showOutcome(outcome)
                } finally {
                    activeClaimWalletIds.remove(id)
                    pushStateCallback()
                }
            }
            JSONObject().put("ok", true).put("message", "Checking ${wallet.name} in local WebView...").toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to start claim")
        }
    }

    @JavascriptInterface
    fun toggleWatcher(rawJson: String): String {
        return try {
            val enable = JSONObject(rawJson).getBoolean("enabled")
            val store = ServiceLocator.store
            val cur = store.getSettings()
            store.saveSettings(cur.copy(watcherEnabled = enable))
            scope.launch {
                if (enable) {
                    runCatching {
                        ClaimForegroundService.start(activity.applicationContext, ClaimForegroundService.ACTION_RUN_DUE)
                    }
                    store.appendLog("Watcher", "Background watcher enabled")
                } else {
                    runCatching {
                        ClaimForegroundService.start(activity.applicationContext, ClaimForegroundService.ACTION_STOP)
                    }
                    ClaimScheduler.cancelAlarms(activity.applicationContext)
                    store.appendLog("Watcher", "Background watcher paused")
                }
            }
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to toggle watcher")
        }
    }

    @JavascriptInterface
    fun saveSettings(rawJson: String): String {
        return try {
            val input = JSONObject(rawJson)
            val store = ServiceLocator.store
            val cur = store.getSettings()
            val rpcExplicit = input.has("rpcUrl")
            val rpcRaw = if (rpcExplicit) input.optString("rpcUrl", "").trim() else cur.rpcUrl
            val safeRpc = NearMoonMath.validatePublicHttpsUrl(rpcRaw)
                ?: return errorJson("RPC URL must be a valid public https:// address (private/local hosts blocked).")

            val minSec = input.optInt("jitterMinSec", cur.jitterMinSec).coerceIn(30, 3600)
            val maxSec = input.optInt("jitterMaxSec", cur.jitterMaxSec).coerceIn(minSec + 30, 7200)
            val quietEnabled = input.optBoolean("quietHoursEnabled", cur.quietHoursEnabled)
            val quietStart = input.optInt("quietStartHour", cur.quietStartHour).coerceIn(0, 23)
            val quietEnd = input.optInt("quietEndHour", cur.quietEndHour).coerceIn(0, 23)

            val next = cur.copy(
                rpcUrl = safeRpc,
                jitterMinSec = minSec,
                jitterMaxSec = maxSec,
                quietHoursEnabled = quietEnabled,
                quietStartHour = quietStart,
                quietEndHour = quietEnd,
            )

            if (rpcExplicit && safeRpc != cur.rpcUrl && DeviceAuthHelper.isDeviceSecure(activity)) {
                DeviceAuthHelper.authenticate(
                    activity = activity,
                    title = "Confirm RPC Node Change",
                    subtitle = "Verify identity before changing NEAR Mainnet RPC endpoint",
                    onSuccess = {
                        store.saveSettings(next)
                        scope.launch {
                            store.appendLog("Settings", "Updated authenticated RPC endpoint")
                            ClaimScheduler.scheduleNextAlarm(activity.applicationContext, store)
                        }
                        activity.notifyUiToast("RPC endpoint saved", isError = false)
                        pushStateCallback()
                    },
                    onError = { msg ->
                        activity.notifyUiToast(msg, isError = true)
                        pushStateCallback()
                    },
                )
                return JSONObject().put("ok", true).put("pendingAuth", true).toString()
            }

            store.saveSettings(next)
            scope.launch {
                store.appendLog("Settings", "Updated human timing (jitter ${minSec / 60}–${maxSec / 60}m)")
                ClaimScheduler.scheduleNextAlarm(activity.applicationContext, store)
            }
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to save settings")
        }
    }

    @JavascriptInterface
    fun toggleScreenShield(rawJson: String): String {
        return try {
            val enabled = JSONObject(rawJson).getBoolean("enabled")
            val applyChange = {
                val store = ServiceLocator.store
                val cur = store.getSettings()
                store.saveSettings(cur.copy(screenShieldEnabled = enabled))
                activity.applyScreenShield(enabled)
                store.appendLog("Security", if (enabled) "Enabled FLAG_SECURE screen shield" else "Disabled FLAG_SECURE screen shield")
                pushStateCallback()
            }
            if (!enabled && DeviceAuthHelper.isDeviceSecure(activity)) {
                DeviceAuthHelper.authenticate(
                    activity = activity,
                    title = "Disable Screen Shield?",
                    subtitle = "Allow screenshots & screen recording of Harvest Moon",
                    onSuccess = { applyChange() },
                    onError = { msg ->
                        activity.notifyUiToast(msg, isError = true)
                        pushStateCallback()
                    },
                )
                return JSONObject().put("ok", true).put("pendingAuth", true).toString()
            }
            applyChange()
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to toggle screen shield")
        }
    }

    @JavascriptInterface
    fun toggleBiometricLock(rawJson: String): String {
        return try {
            val enabled = JSONObject(rawJson).getBoolean("enabled")
            if (enabled && !DeviceAuthHelper.isDeviceSecure(activity)) {
                return errorJson("Set a screen PIN, pattern, or biometric in Android Settings first.")
            }
            val applyChange = {
                val store = ServiceLocator.store
                val cur = store.getSettings()
                store.saveSettings(cur.copy(biometricLockEnabled = enabled))
                store.appendLog("Security", if (enabled) "Enabled biometric vault lock" else "Disabled biometric vault lock")
                pushStateCallback()
            }
            if (!enabled && DeviceAuthHelper.isDeviceSecure(activity)) {
                DeviceAuthHelper.authenticate(
                    activity = activity,
                    title = "Disable Vault Lock?",
                    subtitle = "Verify identity before disabling biometric / PIN vault lock",
                    onSuccess = { applyChange() },
                    onError = { msg ->
                        activity.notifyUiToast(msg, isError = true)
                        pushStateCallback()
                    },
                )
                return JSONObject().put("ok", true).put("pendingAuth", true).toString()
            }
            applyChange()
            JSONObject().put("ok", true).toString()
        } catch (ex: Exception) {
            errorJson(ex.message ?: "Failed to toggle biometric lock")
        }
    }

    @JavascriptInterface
    fun lockAppNow() {
        activity.lockVaultManually()
    }

    @JavascriptInterface
    fun openDeviceSecuritySettings() {
        activity.runOnUiThread { activity.openDeviceSecuritySettings() }
    }

    @JavascriptInterface
    fun panicShredAll(): String {
        val runShred = {
            runCatching { ClaimForegroundService.start(activity.applicationContext, ClaimForegroundService.ACTION_STOP) }
            ClaimScheduler.cancelAlarms(activity.applicationContext)
            ServiceLocator.store.panicShredAll()
            activity.runOnUiThread {
                ServiceLocator.engine.stopOutdatedCheck()
                WebViewProfileHelper.eraseEverything(activity.applicationContext)
                activity.scrubClipboardIfSensitive(force = true)
            }
            pushStateCallback()
            activity.notifyUiToast("All vaults, WebView profiles & Keystore keys shredded", isError = false)
        }

        if (DeviceAuthHelper.isDeviceSecure(activity)) {
            DeviceAuthHelper.authenticate(
                activity = activity,
                title = "Confirm Emergency Shred",
                subtitle = "Destroys all sealed keys, Keystore aliases, and isolated browser sessions",
                onSuccess = { runShred() },
                onError = { msg -> activity.notifyUiToast(msg, isError = true) },
            )
            return JSONObject().put("ok", true).put("pendingAuth", true).toString()
        }

        runShred()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun requestBatteryUnrestricted() {
        activity.runOnUiThread { activity.requestBatteryOptimizationExemption() }
    }

    @JavascriptInterface
    fun requestNotificationsPermission() {
        activity.runOnUiThread { activity.requestPostNotificationsPermission() }
    }

    @JavascriptInterface
    fun requestExactAlarmPermission() {
        activity.runOnUiThread { activity.requestExactAlarmsPermission() }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        activity.runOnUiThread { activity.copyText(text) }
    }

    @JavascriptInterface
    fun readClipboardText(): String {
        var result = ""
        val latch = CountDownLatch(1)
        activity.runOnUiThread {
            try {
                result = activity.readClipboardPlainText()
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
        return JSONObject().put("ok", true).put("text", result).toString()
    }

    @JavascriptInterface
    fun clearLogs(): String {
        ServiceLocator.store.clearLogs()
        pushStateCallback()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun haptic(style: String) {
        activity.runOnUiThread { activity.performHaptic(style) }
    }

    // ───────────── In-app updates ─────────────
    // None of these take a URL or file from the page: the updater only ever installs the release it
    // found and verified itself.

    @JavascriptInterface
    fun checkForUpdates(): String {
        if (!AppUpdater.enabled) return errorJson("In-app updates are off in this build")
        AppUpdater.checkNow(activity, AppUpdater.Reason.MANUAL)
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun startUpdate(): String {
        val error = AppUpdater.startUpdate(activity)
        return if (error == null) JSONObject().put("ok", true).toString() else errorJson(error)
    }

    @JavascriptInterface
    fun showUpdateConfirm() {
        AppUpdater.relaunchConfirm()
    }

    @JavascriptInterface
    fun dismissUpdate(version: String): String {
        AppUpdater.dismiss(activity, version)
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun acknowledgeUpdateNotice() {
        AppUpdater.acknowledgeJustUpdated(activity)
    }

    @JavascriptInterface
    fun openUpdateReleasePage() {
        val intent = AppUpdater.releasePageIntent(activity) ?: return
        activity.launchSystemScreen(intent)
    }

    fun resumePendingProvisioningIfNeeded() {
        val pending = ServiceLocator.store.getWallets().filter {
            it.autoClaimEnabled &&
                it.authMode == WalletAccount.AUTH_KEY &&
                !it.keyShredded &&
                !it.encryptedSecret.isNullOrEmpty()
        }
        for (w in pending) {
            if (w.id !in activeClaimWalletIds) provisionAndArmWallet(w.id)
        }
    }

    /**
     * 24/7 was paused, but the key is still sealed in the wallet's vault. Only Eclipse knows that vault's password, so there
     * is nothing to sign in to: the check either opens the vault or says what is wrong. Not reachable from the page.
     */
    fun resumeSealedWallet(wallet: WalletAccount) {
        val store = ServiceLocator.store
        store.updateWallet(wallet.id) { it.copy(autoClaimEnabled = true, lastOutcome = "Checking the sealed vault…") }
        turnOnWatcher()
        store.appendLog(wallet.name, "Resuming 24/7 with the key sealed earlier")
        activity.notifyUiToast("Resuming with the key sealed earlier — no sign-in needed", isError = false)
        provisionAndArmWallet(wallet.id)
    }

    private fun turnOnWatcher() {
        val store = ServiceLocator.store
        val settings = store.getSettings()
        if (!settings.watcherEnabled) store.saveSettings(settings.copy(watcherEnabled = true))
    }

    /** Runs a first check that proves that the key or Meteor sign-in just saved works. Not reachable from the page. */
    fun provisionAndArmWallet(walletId: String) {
        scope.launch {
            // An earlier check of this wallet may still be ending.
            while (!activeClaimWalletIds.add(walletId)) delay(300L)
            pushStateCallback()
            try {
                runCatching {
                    ClaimForegroundService.start(activity.applicationContext, ClaimForegroundService.ACTION_START)
                }
                val outcome = ServiceLocator.engine.runWalletCheck(
                    walletId = walletId,
                    provisionOnly = true,
                    onManualAttentionNeeded = ::notifyIfAway,
                )
                ClaimScheduler.scheduleNextAlarm(activity.applicationContext, ServiceLocator.store)
                showOutcome(outcome)
            } finally {
                activeClaimWalletIds.remove(walletId)
                pushStateCallback()
            }
        }
    }

    /** The user sees what came of a check that they started, unless they have left the app since. */
    private fun notifyIfAway(wallet: WalletAccount, reason: String) {
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        ClaimForegroundService.notifyAttention(activity.applicationContext, wallet, reason)
    }

    private fun showOutcome(outcome: EngineCheckOutcome) {
        if (outcome.status == "stopped") return // by a change to the wallet, which has a message of its own
        val isErr = outcome.status != "claimed" && outcome.status != "skipped_cooling"
        activity.notifyUiToast(outcome.message, isError = isErr)
    }

    /** Call after the wallet was removed or moved to its next profile, see [WebViewProfileHelper.eraseOldProfiles]. */
    private fun eraseOldSignIn(wallet: WalletAccount) {
        activity.runOnUiThread {
            ServiceLocator.engine.stopOutdatedCheck()
            WebViewProfileHelper.eraseOldProfiles(activity.applicationContext, wallet, ServiceLocator.store.getWallets())
        }
    }

    private fun errorJson(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    companion object {
        private const val MAX_WALLETS = 16
    }
}
