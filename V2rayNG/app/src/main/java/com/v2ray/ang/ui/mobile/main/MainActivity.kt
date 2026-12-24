package com.v2ray.ang.ui.mobile.main

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.lifecycleScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.enums.PermissionType
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.base.HelperBaseComponentActivity
import com.v2ray.ang.ui.mobile.main.component.MainDestination
import com.v2ray.ang.util.Utils
import com.v2ray.ang.vm.MainViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

open class MainActivity : HelperBaseComponentActivity() {

    protected val mainViewModel: MainViewModel by viewModels {
        MainViewModel.Factory(application)
    }

    protected val settingsActivityLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val restartService = SettingsChangeManager.consumeRestartService()
            val refreshGroups = SettingsChangeManager.consumeSetupGroupTab()
            mainViewModel.refreshUiSettings()
            if (refreshGroups) mainViewModel.onAction(MainAction.RefreshGroups)
            if (restartService) LauncherManager.restartService(this)
        }

    private var pendingAutoConnect = false
    private var autoConnectJob: Job? = null
    private var refreshJob: Job? = null

    private var subscriptionUrl by mutableStateOf(DEFAULT_SUB_URL)
    private var remainingTrafficText by mutableStateOf("Unlimited")
    private var lastSyncMs: Long = 0L
    private var isFindingBest by mutableStateOf(false)
    private var isRefreshingSub by mutableStateOf(false)
    private var activeServerInfo by mutableStateOf("")
    private var showSubDialog by mutableStateOf(false)
    private var subDialogInput by mutableStateOf("")

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) {
                if (pendingAutoConnect) {
                    pendingAutoConnect = false
                    startAutoConnectBestServer()
                } else {
                    startV2Ray()
                }
            } else {
                pendingAutoConnect = false
                isFindingBest = false
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadSavedPrefs()
        mainViewModel.onAction(MainAction.Initialize)

        checkAndRequestPermission(PermissionType.POST_NOTIFICATIONS) {}
        handleRefreshIntent(intent)
        refreshCurrentServerLabel()
        autoSyncOnLaunchIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleRefreshIntent(intent)
    }

    private fun handleRefreshIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(AppConfig.EXTRA_REFRESH_AFTER_IMPORT, false) == true) {
            intent.removeExtra(AppConfig.EXTRA_REFRESH_AFTER_IMPORT)
            mainViewModel.onAction(MainAction.RefreshGroups)
        }
    }

    private fun loadSavedPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedUrl = prefs.getString(KEY_SUB_URL, "").orEmpty().trim()
        subscriptionUrl = savedUrl.ifEmpty { DEFAULT_SUB_URL }
        remainingTrafficText = prefs.getString(
            KEY_REMAINING_TRAFFIC,
            if (isUsingDefaultCloud()) "Unlimited" else "—"
        ).orEmpty()
        lastSyncMs = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
    }

    private fun savePrefs(url: String, traffic: String, migrated: Boolean = true, syncedAt: Long = System.currentTimeMillis()) {
        lastSyncMs = syncedAt
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_SUB_URL, url)
            .putString(KEY_REMAINING_TRAFFIC, traffic)
            .putBoolean(KEY_VLESS_MIGRATED, migrated)
            .putLong(KEY_LAST_SYNC_MS, syncedAt)
            .apply()
    }

    private fun isVlessMigrated(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_VLESS_MIGRATED, false)
    }

    private fun isUsingDefaultCloud(): Boolean {
        return subscriptionUrl.trim().equals(DEFAULT_SUB_URL, ignoreCase = true)
    }

    private fun autoSyncOnLaunchIfNeeded() {
        lifecycleScope.launch {
            if (mainViewModel.uiState.value.isRunning) return@launch
            val existingCount = withContext(Dispatchers.IO) { MmkvManager.decodeAllServerList().size }
            val isStale = (System.currentTimeMillis() - lastSyncMs) > AUTO_SYNC_INTERVAL_MS
            if (existingCount == 0 || !isVlessMigrated() || isStale) {
                importSubscriptionOrConfig(subscriptionUrl, silent = true)
            }
        }
    }

    private fun extractDomain(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.equals(DEFAULT_SUB_URL, ignoreCase = true)) {
            return "V2M Cloud • Auto"
        }
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return "Custom config"
        }
        return runCatching { URI(trimmed).host }.getOrNull().orEmpty().ifBlank { "Subscription" }
    }

    private fun refreshCurrentServerLabel() {
        val guid = mainViewModel.uiState.value.selectedGuid ?: MmkvManager.decodeAllServerList().firstOrNull()
        if (guid == null) {
            activeServerInfo = ""
            return
        }
        val name = MmkvManager.decodeServerConfig(guid)?.remarks.orEmpty()
        val delayMs = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
        activeServerInfo = when {
            name.isNotBlank() && delayMs > 0L -> "$name (${delayMs} ms)"
            name.isNotBlank() -> name
            else -> ""
        }
    }

    @Composable
    override fun ScreenContent() {
        BackHandler { moveTaskToBack(false) }
        MainContent(mainViewModel, { }, { })
    }

    @Composable
    protected open fun MainContent(
        mainViewModel: MainViewModel,
        onAction: (MainAction) -> Unit,
        onNavigate: (MainDestination) -> Unit
    ) {
        val uiState by mainViewModel.uiState.collectAsState()
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            SimpleVpnScreen(
                isConnected = uiState.isRunning,
                isBusy = isFindingBest || uiState.isTesting || isRefreshingSub,
                busyMessage = when {
                    isRefreshingSub -> "Updating verified servers..."
                    isFindingBest || uiState.isTesting -> "Finding fastest server..."
                    else -> ""
                },
                serverSubtitle = activeServerInfo,
                domainLabel = extractDomain(subscriptionUrl),
                remainingTraffic = remainingTrafficText,
                onPowerClick = { handlePowerClick(uiState.isRunning) },
                onNextServerClick = { switchToNextServer(uiState.isRunning) },
                onRefreshClick = { handleRefreshClick() },
                onTelegramClick = { Utils.openUri(this, TELEGRAM_URL) },
                onSocksClick = { copyToClipboard("127.0.0.1:10808") },
                onSubscriptionClick = {
                    subDialogInput = if (isUsingDefaultCloud()) "" else subscriptionUrl
                    showSubDialog = true
                }
            )

            if (showSubDialog) {
                SubscriptionLinkDialog(
                    value = subDialogInput,
                    onValueChange = { subDialogInput = it },
                    onPasteClick = {
                        val clip = readClipboard()
                        if (clip.isNotBlank()) subDialogInput = clip
                    },
                    onDismiss = { showSubDialog = false },
                    onConfirm = {
                        val trimmed = subDialogInput.trim()
                        showSubDialog = false
                        val targetUrl = trimmed.ifEmpty { DEFAULT_SUB_URL }
                        importSubscriptionOrConfig(targetUrl, silent = false)
                    }
                )
            }
        }
    }

    private fun handlePowerClick(isRunning: Boolean) {
        if (isFindingBest) {
            autoConnectJob?.cancel()
            autoConnectJob = null
            isFindingBest = false
            mainViewModel.cancelAllPing()
            return
        }

        if (isRunning) {
            LauncherManager.stopService(this)
            return
        }

        if (SettingsManager.isVpnMode()) {
            val vpnIntent = VpnService.prepare(this)
            if (vpnIntent != null) {
                pendingAutoConnect = true
                requestVpnPermission.launch(vpnIntent)
                return
            }
        }
        startAutoConnectBestServer()
    }

    private fun startAutoConnectBestServer() {
        autoConnectJob?.cancel()
        autoConnectJob = lifecycleScope.launch {
            try {
                isFindingBest = true

                if (refreshJob?.isActive == true) {
                    refreshJob?.join()
                }

                var allGuids = withContext(Dispatchers.IO) { MmkvManager.decodeAllServerList() }
                val isStale = (System.currentTimeMillis() - lastSyncMs) > AUTO_SYNC_INTERVAL_MS
                if ((allGuids.isEmpty() || !isVlessMigrated() || (isUsingDefaultCloud() && isStale)) && subscriptionUrl.isNotBlank()) {
                    runCatching { fetchAndImportSuspend(subscriptionUrl) }
                    allGuids = withContext(Dispatchers.IO) { MmkvManager.decodeAllServerList() }
                }

                if (allGuids.isEmpty()) {
                    isFindingBest = false
                    showToast("Unable to load servers. Check internet & tap Refresh.")
                    return@launch
                }

                mainViewModel.setupGroupTab(forceRefresh = true).join()
                delay(200)

                var bestPair = runPingAndPickBest(onlyTcp = false, maxWaitMs = 18_000L)
                if (bestPair == null) {
                    bestPair = runPingAndPickBest(onlyTcp = true, maxWaitMs = 10_000L)
                }

                val targetGuid = bestPair?.first ?: allGuids.first()
                val targetDelay = bestPair?.second ?: -1L

                mainViewModel.updateSelectedGuid(targetGuid)
                val name = withContext(Dispatchers.IO) {
                    MmkvManager.decodeServerConfig(targetGuid)?.remarks.orEmpty()
                }
                activeServerInfo = when {
                    name.isNotBlank() && targetDelay > 0L -> "$name (${targetDelay} ms)"
                    name.isNotBlank() -> name
                    else -> ""
                }

                isFindingBest = false
                startV2Ray()
            } catch (e: CancellationException) {
                isFindingBest = false
                throw e
            } catch (e: Exception) {
                isFindingBest = false
                showToast("Connection failed: ${e.message ?: "error"}")
            }
        }
    }

    private suspend fun runPingAndPickBest(onlyTcp: Boolean, maxWaitMs: Long): Pair<String, Long>? {
        mainViewModel.testAllRealPing(onlyTcp = onlyTcp)
        delay(450)

        var waited = 0L
        while (mainViewModel.uiState.value.isTesting && waited < maxWaitMs) {
            delay(250)
            waited += 250
        }
        if (mainViewModel.uiState.value.isTesting) {
            mainViewModel.cancelAllPing()
        }
        delay(350)

        return withContext(Dispatchers.IO) {
            val guids = MmkvManager.decodeAllServerList()
            var bestGuid: String? = null
            var bestDelay = Long.MAX_VALUE
            for (guid in guids) {
                val delayMs = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: -1L
                if (delayMs > 0L && delayMs < bestDelay) {
                    bestDelay = delayMs
                    bestGuid = guid
                }
            }
            if (bestGuid != null) bestGuid to bestDelay else null
        }
    }

    private fun switchToNextServer(isRunning: Boolean) {
        if (isFindingBest || isRefreshingSub) return
        lifecycleScope.launch {
            val ordered = withContext(Dispatchers.IO) {
                val guids = MmkvManager.decodeAllServerList()
                guids.sortedBy { guid ->
                    val d = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: -1L
                    if (d > 0L) d else Long.MAX_VALUE
                }
            }
            if (ordered.isEmpty()) {
                showToast("No servers available")
                return@launch
            }
            val current = mainViewModel.uiState.value.selectedGuid
            val idx = ordered.indexOf(current)
            val nextGuid = ordered[(idx + 1) % ordered.size]
            mainViewModel.updateSelectedGuid(nextGuid)

            val (name, delayMs) = withContext(Dispatchers.IO) {
                val n = MmkvManager.decodeServerConfig(nextGuid)?.remarks.orEmpty()
                val d = MmkvManager.decodeServerAffiliationInfo(nextGuid)?.testDelayMillis ?: 0L
                n to d
            }
            activeServerInfo = when {
                name.isNotBlank() && delayMs > 0L -> "$name (${delayMs} ms)"
                name.isNotBlank() -> name
                else -> ""
            }
            showToast(if (activeServerInfo.isNotBlank()) "Server: $activeServerInfo" else "Switched server")
            if (isRunning) {
                LauncherManager.restartService(this@MainActivity)
            }
        }
    }

    private fun handleRefreshClick() {
        if (isRefreshingSub || isFindingBest) return
        val target = subscriptionUrl.ifBlank { DEFAULT_SUB_URL }
        importSubscriptionOrConfig(target, silent = false)
    }

    private fun importSubscriptionOrConfig(input: String, silent: Boolean = false) {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            isRefreshingSub = true
            try {
                val count = fetchAndImportSuspend(input)
                if (count > 0) {
                    if (!silent) showToast("Updated: $count verified servers")
                    refreshCurrentServerLabel()
                } else if (!silent) {
                    showToast("No servers found in link")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!silent) {
                    showToast("Update failed: ${e.message ?: "network error"}")
                }
            } finally {
                isRefreshingSub = false
            }
        }
    }

    private suspend fun fetchAndImportSuspend(input: String): Int {
        val trimmed = input.trim().ifEmpty { DEFAULT_SUB_URL }
        val isHttp = trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)

        val result = withContext(Dispatchers.IO) {
            val rawBody: String
            var trafficText = remainingTrafficText

            if (isHttp) {
                val connection = (URL(trimmed).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("User-Agent", "v2rayNG/2.0.0")
                }
                try {
                    val code = connection.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code")
                    }
                    val userInfoHeader = connection.getHeaderField("subscription-userinfo")
                    trafficText = parseRemainingTraffic(userInfoHeader)
                    rawBody = connection.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    connection.disconnect()
                }
            } else {
                rawBody = trimmed
                trafficText = "N/A"
            }

            if (rawBody.isBlank()) {
                return@withContext 0 to trafficText
            }

            MmkvManager.removeAllServer()
            val groupId = mainViewModel.uiState.value.selectedGroupId
            val preparedBody = prepareImportBody(rawBody)
            var (count, _) = AngConfigManager.importBatchConfig(preparedBody, groupId, false)

            if (count <= 0) {
                val decoded = decodeBase64Safe(preparedBody)
                if (!decoded.isNullOrBlank()) {
                    val migratedDecoded = migrateVlessVnextIfJson(decoded)
                    count = AngConfigManager.importBatchConfig(migratedDecoded, groupId, false).first
                }
            }

            val firstGuid = MmkvManager.decodeAllServerList().firstOrNull()
            if (firstGuid != null) {
                MmkvManager.setSelectServer(firstGuid)
            }
            count to trafficText
        }

        subscriptionUrl = trimmed
        remainingTrafficText = result.second
        savePrefs(subscriptionUrl, remainingTrafficText, migrated = true)
        mainViewModel.setupGroupTab(forceRefresh = true).join()
        val firstGuid = withContext(Dispatchers.IO) { MmkvManager.decodeAllServerList().firstOrNull() }
        if (firstGuid != null) {
            mainViewModel.updateSelectedGuid(firstGuid)
        }
        return result.first
    }

    private fun prepareImportBody(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return migrateVlessVnextIfJson(trimmed)
        }
        val decoded = decodeBase64Safe(trimmed)?.trim()
        if (!decoded.isNullOrEmpty() && (decoded.startsWith("{") || decoded.startsWith("["))) {
            return migrateVlessVnextIfJson(decoded)
        }
        return trimmed
    }

    private fun decodeBase64Safe(input: String): String? {
        val cleaned = input.replace("\\s".toRegex(), "")
        if (cleaned.isEmpty()) return null
        return runCatching {
            String(Base64.decode(cleaned, Base64.DEFAULT), Charsets.UTF_8)
        }.recoverCatching {
            String(Base64.decode(cleaned, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun migrateVlessVnextIfJson(text: String): String {
        val trimmed = text.trim()
        return try {
            when {
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    migrateJsonObject(obj)
                    obj.toString()
                }
                trimmed.startsWith("[") -> {
                    val arr = JSONArray(trimmed)
                    migrateJsonArray(arr)
                    arr.toString()
                }
                else -> text
            }
        } catch (_: Exception) {
            text
        }
    }

    private fun migrateJsonArray(arr: JSONArray) {
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is JSONObject -> migrateJsonObject(item)
                is JSONArray -> migrateJsonArray(item)
            }
        }
    }

    private fun migrateJsonObject(obj: JSONObject) {
        val protocol = obj.optString("protocol", "")
        if (protocol.equals("vless", ignoreCase = true)) {
            val settings = obj.optJSONObject("settings")
            val vnext = settings?.optJSONArray("vnext")
            if (settings != null && vnext != null && vnext.length() > 0) {
                val firstServer = vnext.optJSONObject(0)
                if (firstServer != null) {
                    val serverKeys = firstServer.keys()
                    while (serverKeys.hasNext()) {
                        val key = serverKeys.next()
                        if (key != "users") {
                            settings.put(key, firstServer.get(key))
                        }
                    }
                    val users = firstServer.optJSONArray("users")
                    val firstUser = if (users != null && users.length() > 0) users.optJSONObject(0) else null
                    if (firstUser != null) {
                        val userKeys = firstUser.keys()
                        while (userKeys.hasNext()) {
                            val key = userKeys.next()
                            settings.put(key, firstUser.get(key))
                        }
                    }
                    if (!settings.has("encryption")) {
                        settings.put("encryption", "none")
                    }
                    settings.remove("vnext")
                }
            }
        }

        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (val child = obj.opt(key)) {
                is JSONObject -> migrateJsonObject(child)
                is JSONArray -> migrateJsonArray(child)
            }
        }
    }

    private fun parseRemainingTraffic(header: String?): String {
        if (header.isNullOrBlank()) return "—"
        var upload = 0L
        var download = 0L
        var total = 0L
        var expire = 0L

        header.split(";").forEach { part ->
            val kv = part.trim().split("=", limit = 2)
            if (kv.size == 2) {
                val key = kv[0].trim().lowercase(Locale.US)
                val value = kv[1].trim().toLongOrNull() ?: 0L
                when (key) {
                    "upload" -> upload = value
                    "download" -> download = value
                    "total" -> total = value
                    "expire" -> expire = value
                }
            }
        }

        val dataPart = if (total <= 0L) {
            "Unlimited"
        } else {
            val remaining = (total - upload - download).coerceAtLeast(0L)
            formatBytes(remaining)
        }

        if (expire > 0L) {
            val expireMs = if (expire < 10_000_000_000L) expire * 1000L else expire
            val daysLeft = (expireMs - System.currentTimeMillis()) / 86_400_000L
            return if (daysLeft >= 0L) "$dataPart • ${daysLeft}d" else "$dataPart • Expired"
        }
        return dataPart
    }

    private fun formatBytes(bytes: Long): String {
        val gb = 1024.0 * 1024.0 * 1024.0
        val mb = 1024.0 * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            else -> "${bytes / 1024} KB"
        }
    }

    private fun startV2Ray() {
        val guid = mainViewModel.uiState.value.selectedGuid
        if (guid.isNullOrEmpty()) {
            showToast("No server selected")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            checkAndRequestPermission(PermissionType.ACCESS_LOCAL_NETWORK) {}
        }
        LauncherManager.startService(this)
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("SOCKS5", text))
        showToast("Copied $text")
    }

    private fun readClipboard(): String {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            moveTaskToBack(false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        private const val PREFS_NAME = "v2m_simple_prefs"
        private const val KEY_SUB_URL = "sub_url"
        private const val KEY_REMAINING_TRAFFIC = "remaining_traffic"
        private const val KEY_VLESS_MIGRATED = "vless_flat_migrated_v1"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val AUTO_SYNC_INTERVAL_MS = 30L * 60L * 1000L
        private const val DEFAULT_SUB_URL = "https://v2m-sub.mahbob-pourghaffar.workers.dev/"
        private const val TELEGRAM_URL = "https://t.me/ProxyMT2027"
    }
}

@Composable
private fun SimpleVpnScreen(
    isConnected: Boolean,
    isBusy: Boolean,
    busyMessage: String,
    serverSubtitle: String,
    domainLabel: String,
    remainingTraffic: String,
    onPowerClick: () -> Unit,
    onNextServerClick: () -> Unit,
    onRefreshClick: () -> Unit,
    onTelegramClick: () -> Unit,
    onSocksClick: () -> Unit,
    onSubscriptionClick: () -> Unit
) {
    val bgColor = Color(0xFF0B0D18)
    val cardBg = Color(0xFF121524)
    val cardBorder = Color(0xFF252A3E)
    val greenAccent = Color(0xFF22C55E)
    val amberAccent = Color(0xFFF59E0B)
    val mutedText = Color(0xFF8B93A7)
    val btnBg = Color(0xFF101C1C)
    val btnBorder = Color(0xFF203532)

    val ringColor = when {
        isBusy -> amberAccent
        isConnected -> greenAccent
        else -> Color(0xFF2E344B)
    }
    val iconColor = when {
        isBusy -> amberAccent
        isConnected -> greenAccent
        else -> Color(0xFF7B8296)
    }
    val circleFill = when {
        isConnected -> Color(0xFF0E241C)
        else -> Color(0xFF141826)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                text = "VPN",
                style = TextStyle(
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
            )
            BasicText(
                text = domainLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = mutedText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Normal
                )
            )
        }

        Spacer(modifier = Modifier.height(52.dp))

        Box(
            modifier = Modifier
                .size(168.dp)
                .clip(CircleShape)
                .background(circleFill)
                .border(width = 3.dp, color = ringColor, shape = CircleShape)
                .clickable(onClick = onPowerClick),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(64.dp)) {
                val strokeWidth = 6.dp.toPx()
                val arcInset = strokeWidth / 2f
                val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
                drawArc(
                    color = iconColor,
                    startAngle = -55f,
                    sweepAngle = 290f,
                    useCenter = false,
                    topLeft = Offset(arcInset, arcInset + 4.dp.toPx()),
                    size = Size(arcSize.width, arcSize.height - 4.dp.toPx()),
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                )
                drawLine(
                    color = iconColor,
                    start = Offset(size.width / 2f, 2.dp.toPx()),
                    end = Offset(size.width / 2f, size.height * 0.48f),
                    strokeWidth = strokeWidth,
                    cap = StrokeCap.Round
                )
            }
        }

        Spacer(modifier = Modifier.height(34.dp))

        BasicText(
            text = when {
                isBusy -> "Connecting..."
                isConnected -> "Connected"
                else -> "Disconnected"
            },
            style = TextStyle(
                color = if (isConnected && !isBusy) greenAccent else Color.White,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
        )

        Spacer(modifier = Modifier.height(10.dp))

        val subtitleText = when {
            isBusy && busyMessage.isNotBlank() -> busyMessage
            isConnected && serverSubtitle.isNotBlank() -> serverSubtitle
            isConnected -> "Protected via best server"
            else -> "Tap the power button to connect."
        }
        BasicText(
            text = subtitleText,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = mutedText,
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )
        )

        Spacer(modifier = Modifier.height(42.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(cardBg)
                .border(1.dp, cardBorder, RoundedCornerShape(16.dp))
                .padding(horizontal = 18.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicText(
                    text = "Remaining traffic",
                    style = TextStyle(
                        color = mutedText,
                        fontSize = 14.sp
                    )
                )
                BasicText(
                    text = remainingTraffic,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = if (remainingTraffic != "—") Color.White else mutedText,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Color(0xFF212639))
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onSocksClick)
                    .padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicText(
                    text = "Telegram SOCKS5",
                    style = TextStyle(
                        color = mutedText,
                        fontSize = 14.sp
                    )
                )
                BasicText(
                    text = "127.0.0.1:10808",
                    style = TextStyle(
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ActionPillButton(
                label = "Next server",
                bg = btnBg,
                border = btnBorder,
                textColor = Color(0xFFC8D0DC),
                modifier = Modifier.weight(1f),
                onClick = onNextServerClick
            )
            ActionPillButton(
                label = "Refresh",
                bg = btnBg,
                border = btnBorder,
                textColor = Color(0xFFC8D0DC),
                modifier = Modifier.weight(1f),
                onClick = onRefreshClick
            )
            ActionPillButton(
                label = "Telegram",
                bg = btnBg,
                border = btnBorder,
                textColor = Color(0xFFC8D0DC),
                modifier = Modifier.weight(1f),
                onClick = onTelegramClick
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        ActionPillButton(
            label = "Subscription link",
            bg = cardBg,
            border = cardBorder,
            textColor = Color.White,
            bold = true,
            modifier = Modifier.fillMaxWidth(),
            onClick = onSubscriptionClick
        )

        Spacer(modifier = Modifier.height(22.dp))

        BasicText(
            text = "VPN Client v1.2",
            style = TextStyle(
                color = Color(0xFF565E73),
                fontSize = 13.sp
            )
        )
    }
}

@Composable
private fun ActionPillButton(
    label: String,
    bg: Color,
    border: Color,
    textColor: Color,
    modifier: Modifier = Modifier,
    bold: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = textColor,
                fontSize = 14.sp,
                fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun SubscriptionLinkDialog(
    value: String,
    onValueChange: (String) -> Unit,
    onPasteClick: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF141828))
                .border(1.dp, Color(0xFF282F47), RoundedCornerShape(18.dp))
                .padding(20.dp)
        ) {
            BasicText(
                text = "Subscription link",
                style = TextStyle(
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            )

            Spacer(modifier = Modifier.height(14.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF0B0D18))
                    .border(1.dp, Color(0xFF2C3450), RoundedCornerShape(12.dp))
                    .padding(14.dp)
            ) {
                if (value.isEmpty()) {
                    BasicText(
                        text = "Default Cloud Auto (or paste custom link)",
                        style = TextStyle(
                            color = Color(0xFF565E73),
                            fontSize = 14.sp
                        )
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    cursorBrush = SolidColor(Color(0xFF22C55E)),
                    textStyle = TextStyle(
                        color = Color.White,
                        fontSize = 14.sp
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ActionPillButton(
                    label = "Paste",
                    bg = Color(0xFF1B2136),
                    border = Color(0xFF2D3550),
                    textColor = Color(0xFFD1D5DB),
                    modifier = Modifier.weight(1f),
                    onClick = onPasteClick
                )
                ActionPillButton(
                    label = "Cancel",
                    bg = Color(0xFF1B2136),
                    border = Color(0xFF2D3550),
                    textColor = Color(0xFFD1D5DB),
                    modifier = Modifier.weight(1f),
                    onClick = onDismiss
                )
                ActionPillButton(
                    label = "Save",
                    bg = Color(0xFF16A34A),
                    border = Color(0xFF22C55E),
                    textColor = Color.White,
                    bold = true,
                    modifier = Modifier.weight(1f),
                    onClick = onConfirm
                )
            }
        }
    }
}
