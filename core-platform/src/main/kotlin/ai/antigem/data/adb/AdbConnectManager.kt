package ai.antigem.data.adb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import ai.antigem.core.platform.R
import ai.antigem.data.local.LocalCommandResult
import ai.antigem.data.local.LinuxEnvironmentBusyException
import ai.antigem.data.local.LinuxSystemManagement
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.coroutines.resume

/**
 * Connects the terminal's adb to this device over Wireless debugging, the way Shizuku does:
 * the pairing and connect ports are found over mDNS (adbd advertises them), the pairing code
 * is typed into a notification so the Settings pairing dialog stays open, and the connection
 * is re-made by itself whenever Wireless debugging turns back on (its port changes every time).
 */
object AdbConnectManager {
    private const val TAG = "AdbConnect"
    private const val PREFS = "adb_connect"
    private const val PAIRING_SERVICE = "_adb-tls-pairing._tcp"
    private const val CONNECT_SERVICE = "_adb-tls-connect._tcp"
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private const val CHANNEL_ID = "adb_pairing"
    const val PAIRING_NOTIFICATION_ID = 4310
    private const val RESULT_NOTIFICATION_ID = 4311
    const val KEY_PAIRING_CODE = "pairing_code"
    const val DEFAULT_HOST = "localhost"

    sealed interface Pairing {
        data object Idle : Pairing
        data object Searching : Pairing
        data class Ready(val port: Int) : Pairing
        data class InProgress(val port: Int) : Pairing
        data object Paired : Pairing
        data class Failed(val message: String, val port: Int?) : Pairing
    }

    data class Device(val serial: String, val state: String)

    data class State(
        val adbInstalled: Boolean? = null,
        val adbVersion: String? = null,
        /** Set when adb is installed but won't run (e.g. a library it needs is out of date); [adbInstalled] is then false. */
        val adbBroken: String? = null,
        val refreshing: Boolean = false,
        val installing: Boolean = false,
        val installLog: List<String> = emptyList(),
        val installError: String? = null,
        val deviceInventory: AdbDeviceInventory = AdbDeviceInventory.Pending,
        val busy: String? = null,
        val message: String? = null,
        val isError: Boolean = false,
        val pairing: Pairing = Pairing.Idle,
        val host: String = DEFAULT_HOST,
        val autoReconnect: Boolean = true,
        val pairedOnce: Boolean = false
    ) {
        val devices: List<Device> get() = (deviceInventory as? AdbDeviceInventory.Checked)?.devices.orEmpty()
        val connectedDevice: Device? get() = devices.firstOrNull { it.state == "device" }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private lateinit var appContext: Context
    private var pairingJob: Job? = null
    private var autoConnectJob: Job? = null
    private var installJob: Job? = null
    @Volatile private var pairingServiceRunning = false

    private val prefs get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        _state.update {
            it.copy(
                host = prefs.getString("host", DEFAULT_HOST) ?: DEFAULT_HOST,
                autoReconnect = prefs.getBoolean("auto_reconnect", true),
                pairedOnce = prefs.getBoolean("paired_once", false)
            )
        }
        // adbd picks a new port each time Wireless debugging turns on (also after Wi-Fi drops)
        runCatching {
            appContext.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(ADB_WIFI_ENABLED), false,
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        if (isWirelessDebuggingOn(appContext)) maybeAutoConnect()
                    }
                }
            )
        }.onFailure { Log.w(TAG, "Cannot watch Wireless debugging: ${it.message}") }
        if (isWirelessDebuggingOn(appContext)) maybeAutoConnect()
    }

    /** Ports of this phone's Wireless debugging "connect" service (changes every time Wireless debugging turns on). */
    fun connectPorts(): Flow<Int> = localServicePorts(CONNECT_SERVICE)

    /** Ports of this phone's "Pair device with pairing code" dialog while it is open. */
    fun pairingPorts(): Flow<Int> = localServicePorts(PAIRING_SERVICE)

    fun isDeveloperOptionsOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    fun isWirelessDebuggingOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) == 1

    fun isWirelessDebuggingSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Opens Developer options scrolled to Wireless debugging, or About phone when Developer options are off. */
    fun openWirelessDebuggingSettings(context: Context) {
        val intent = if (isDeveloperOptionsOn(context)) {
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
                putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", "toggle_adb_wireless") })
            }
        } else {
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
        }
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    private fun setHost(value: String) {
        prefs.edit().putString("host", value).apply()
        _state.update { it.copy(host = value) }
    }

    fun setAutoReconnect(enabled: Boolean) {
        prefs.edit().putBoolean("auto_reconnect", enabled).apply()
        _state.update { it.copy(autoReconnect = enabled) }
        if (enabled && isWirelessDebuggingOn(appContext)) maybeAutoConnect()
    }

    fun clearMessage() = _state.update { it.copy(message = null, isError = false) }

    private fun report(message: String, isError: Boolean = false) =
        _state.update { it.copy(message = message, isError = isError) }

    // ---------------- adb ----------------

    /** In server mode adb means the SERVER's adb: everything here runs there, over the app's SSH connection. */
    private val remote get() = AuthPreferences.currentRemoteMode

    private suspend fun shell(command: String, timeoutSeconds: Long = 30, onLine: ((String) -> Unit)? = null): LocalCommandResult {
        if (remote) return serverShell(command, timeoutSeconds, onLine)
        val runtime = RuntimeEnvironments.current(appContext)
        if (runtime is RuntimeEnvironment.IndependentLinux && !runtime.isInstalled) {
            return LocalCommandResult(127, "当前独立 Linux 环境（${runtime.distro.title}）尚未安装，无法运行 ADB。", 0L)
        }
        return runtime.executeCommand(
            "( $command ) < /dev/null", timeoutSeconds = timeoutSeconds,
            customEnv = mapOf("DEBIAN_FRONTEND" to "noninteractive"), onOutputLine = onLine
        )
    }

    private suspend fun serverShell(command: String, timeoutSeconds: Long, onLine: ((String) -> Unit)?): LocalCommandResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val (code, out) = DeviceBridgeHooks.remoteExec(command, (timeoutSeconds * 1000).toInt())
        if (onLine != null) out.lineSequence().forEach(onLine)
        LocalCommandResult(code, out, System.currentTimeMillis() - started)
    }


    // `timeout` keeps a stuck adb from blocking the output reader forever
    private suspend fun adb(args: String, seconds: Int = 20) = shell("timeout $seconds adb $args", seconds + 5L)

    // A late background listing must not overwrite a result read after connect/disconnect.
    private val deviceInventoryMutex = Mutex()

    /** [quiet] skips the spinner, for background re-checks. */
    fun refresh(quiet: Boolean = false) = scope.launch {
        if (!quiet || !deviceInventoryMutex.isLocked) refreshNow(showProgress = !quiet)
    }

    /** Reconnect a previously paired phone when the user opens or refreshes ADB settings. */
    fun refreshAndConnect() = scope.launch {
        if (!refreshNow(showProgress = true)) return@launch
        val state = _state.value
        if (remote || !state.autoReconnect || !state.pairedOnce || state.adbInstalled != true ||
            state.connectedDevice != null || pairingJob?.isActive == true || autoConnectJob?.isActive == true ||
            connectJob?.isActive == true || !isWirelessDebuggingOn(appContext)
        ) return@launch
        connectJob = scope.launch { connectNow(null, quiet = true) }
    }

    private suspend fun refreshNow(
        requireDevices: Boolean = true,
        showProgress: Boolean = false,
    ): Boolean = deviceInventoryMutex.withLock {
        var versionVerified = false
        fun failed(): Boolean {
            _state.update { it.copy(deviceInventory = AdbDeviceInventory.Failed) }
            return versionVerified && !requireDevices
        }
        if (showProgress) _state.update { it.copy(refreshing = true) }
        try {
            val found = shell("command -v adb >/dev/null 2>&1 || exit 127; adb version", 15)
            // Transport errors, timeouts and an interrupted runtime lease are not a broken adb binary.
            if (found.exitCode < 0 || found.exitCode == 124 || found.exitCode == 143) return@withLock failed()
            val output = found.output.trim()
            val works = found.exitCode == 0 && output.startsWith("Android Debug Bridge")
            if (!works) {
                val broken = if (found.exitCode == 127) null else
                    output.ifBlank { appContext.getString(R.string.notification_adb_exited, found.exitCode) }.take(600)
                _state.update {
                    it.copy(adbInstalled = false, adbBroken = broken, adbVersion = null, deviceInventory = AdbDeviceInventory.Unavailable)
                }
                return@withLock false
            }

            versionVerified = true
            _state.update { it.copy(adbInstalled = true, adbBroken = null, adbVersion = output.lineSequence().first()) }
            val server = shell("adb start-server >/dev/null 2>&1", 20)
            if (server.exitCode == 143) return@withLock failed()
            // adb devices can start/reach the daemon itself, so its own receipt is authoritative.
            val inventory = queryDevices()
            _state.update { it.copy(deviceInventory = inventory) }
            inventory is AdbDeviceInventory.Checked || !requireDevices
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LinuxEnvironmentBusyException) {
            failed()
        } catch (failure: Exception) {
            Log.w(TAG, "Cannot check ADB devices", failure)
            failed()
        } finally {
            if (showProgress) _state.update { it.copy(refreshing = false) }
        }
    }

    private suspend fun queryDevices(): AdbDeviceInventory = try {
        val result = adb("devices")
        parseAdbDeviceInventory(result.exitCode, result.output)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: LinuxEnvironmentBusyException) {
        AdbDeviceInventory.Failed
    } catch (failure: Exception) {
        Log.w(TAG, "Cannot list ADB devices", failure)
        AdbDeviceInventory.Failed
    }

    private suspend fun updateDevices() = deviceInventoryMutex.withLock {
        val inventory = queryDevices()
        _state.update { it.copy(deviceInventory = inventory) }
    }

    fun installAdb() {
        if (installJob?.isActive == true) return
        installJob = scope.launch {
            _state.update { it.copy(installing = true, installLog = emptyList(), installError = null) }
            if (remote) {
                appendInstallLog(appContext.getString(R.string.notification_adb_installing_server))
                val r = DeviceBridgeHooks.installServerAdb()
                appendInstallLog(r.fold({ it }, { it.message ?: appContext.getString(R.string.notification_adb_install_failed) }))
                refreshNow()
                _state.update { it.copy(installing = false, installError = r.exceptionOrNull()?.message) }
                return@launch
            }
            val currentRuntime = RuntimeEnvironments.current(appContext)
            val command = if (currentRuntime is RuntimeEnvironment.IndependentLinux) {
                if (!currentRuntime.isInstalled) {
                    val missingMsg = "当前独立 Linux 环境（${currentRuntime.distro.title}）尚未安装，请先在「设置 > 服务器与运行环境」中安装。"
                    appendInstallLog(missingMsg)
                    _state.update { it.copy(installing = false, installError = missingMsg) }
                    return@launch
                }
                val keep = "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
                when (LinuxSystemManagement.family(currentRuntime.distro)) {
                    LinuxSystemManagement.PackageFamily.APT ->
                        "export DEBIAN_FRONTEND=noninteractive; dpkg --configure -a >/dev/null 2>&1; " +
                        "apt-get update -q && apt-get install -y -q --no-install-recommends $keep adb fastboot"
                    LinuxSystemManagement.PackageFamily.APK ->
                        "apk add --no-cache android-tools"
                    LinuxSystemManagement.PackageFamily.RPM ->
                        "dnf install -y android-tools"
                }
            } else {
                // Legacy Termux compatibility: refresh package lists and direct dependencies of android-tools
                val keepConfigs = "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
                val pkg = "android-tools"
                "apt-get update && apt-get install -y $keepConfigs $pkg && " +
                    "apt-get install -y $keepConfigs ${'$'}(apt-cache depends $pkg | awk '/Depends:/ && ${'$'}2 !~ /^</ {print ${'$'}2}')"
            }
            appendInstallLog("$ $command")
            val result = shell(command, 900) { line -> if (line.isNotBlank()) appendInstallLog(line) }
            val ok = refreshNow(requireDevices = false)
            _state.update {
                it.copy(installing = false, installError = if (ok) null else appContext.getString(R.string.notification_adb_install_log, result.exitCode))
            }
            if (ok) appendInstallLog("✓ ${_state.value.adbVersion ?: appContext.getString(R.string.notification_adb_installed)}")
        }
    }

    private fun appendInstallLog(line: String) =
        _state.update { it.copy(installLog = (it.installLog + line).takeLast(400)) }

    /** Connects to [port], or finds this device's Wireless debugging port over mDNS when [port] is null. */
    fun validManualHost(host: String): Boolean = normalizeAdbConnectionHost(host) != null

    fun parsePort(port: String): Int? = parseAdbConnectionPort(port)

    fun connectManually(host: String, port: Int) {
        if (port !in 1..65535 || _state.value.busy != null || connectJob?.isActive == true) return
        if (!remote) setHost(normalizeAdbConnectionHost(host) ?: return)
        connect(port)
    }

    fun connect(port: Int?) {
        if (port != null && port !in 1..65535) return
        if (_state.value.busy != null || connectJob?.isActive == true) return
        connectJob = scope.launch { connectNow(port, quiet = false) }
    }

    private var connectJob: Job? = null

    /** Stops a running search/connect (for example the Wireless debugging port search) right away. */
    fun cancelConnect() {
        connectJob?.cancel()
        autoConnectJob?.cancel()
        _state.update { it.copy(busy = null) }
        report(appContext.getString(R.string.notification_adb_cancelled))
    }

    /** Disconnects every device (in server mode: takes the phone away from the server's adb). */
    fun disconnectAll() = scope.launch {
        if (remote) DeviceBridgeHooks.disconnectServerAdb(appContext) else adb("disconnect", 10)
        updateDevices()
        report(appContext.getString(R.string.notification_adb_disconnected))
    }

    private val connectMutex = Mutex()

    private suspend fun connectNow(port: Int?, quiet: Boolean): Boolean = connectMutex.withLock {
        if (quiet && port == null && _state.value.connectedDevice != null) return@withLock true
        connectDevice(port, quiet)
    }

    private suspend fun connectDevice(port: Int?, quiet: Boolean): Boolean {
        if (remote) {
            try {
                _state.update { it.copy(busy = appContext.getString(R.string.notification_adb_connecting_server)) }
                val r = DeviceBridgeHooks.connectServerAdb(appContext, port)
                r.fold({ report(it) }, { if (!quiet) report(it.message ?: appContext.getString(R.string.notification_adb_failed_to_connect), true) })
                updateDevices()
                return r.isSuccess
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
        val host = if (port == null) DEFAULT_HOST else normalizeAdbConnectionHost(_state.value.host) ?: return false
        try {
            val target = port ?: run {
                _state.update { it.copy(busy = appContext.getString(R.string.notification_adb_finding_port)) }
                withTimeoutOrNull(25_000) { localServicePorts(CONNECT_SERVICE).first() }
            }
            if (target == null) {
                if (!quiet) report(appContext.getString(R.string.notification_adb_debugging_port_missing), true)
                return false
            }
            _state.update { it.copy(busy = appContext.getString(R.string.notification_adb_connecting_host, host, target)) }
            // Old ports from an earlier Wireless debugging session show up as offline; drop them first
            (queryDevices() as? AdbDeviceInventory.Checked)?.devices
                ?.filter { it.state == "offline" }?.forEach { adb("disconnect ${it.serial}", 10) }
            val out = adb("connect ${shellQuote("$host:$target")}").output.trim()
            val ok = out.contains("connected to") && !out.contains("failed") && !out.contains("cannot")
            if (ok) report(appContext.getString(R.string.notification_adb_connected_host, host, target)) else if (!quiet) report(out.ifBlank { appContext.getString(R.string.notification_adb_connect_failed) }, true)
            updateDevices()
            return ok
        } finally {
            _state.update { it.copy(busy = null) }
        }
    }

    fun disconnect(serial: String) = scope.launch {
        if (remote) DeviceBridgeHooks.disconnectServerAdb(appContext) else adb("disconnect $serial", 10)
        updateDevices()
        report(appContext.getString(R.string.notification_adb_disconnected_host, serial))
    }

    // ---------------- for other features (android_automation_mcp) ----------------

    /** The connected device, connecting first when it was paired and Wireless debugging is on. Null when adb isn't usable. */
    suspend fun ensureConnected(): Device? {
        if (!::appContext.isInitialized) return null
        if (!refreshNow()) return null
        _state.value.connectedDevice?.let { return it }
        if (_state.value.adbInstalled != true || !_state.value.pairedOnce || !isWirelessDebuggingOn(appContext)) return null
        connectNow(null, quiet = true)
        return _state.value.connectedDevice
    }

    /** Runs `adb <args>` against [device] (args are passed to bash as-is). */
    suspend fun runAdb(device: Device, args: String, seconds: Int = 30) = adb("-s ${device.serial} $args", seconds)

    /** Runs [command] in `adb shell` on [device], as the shell user. */
    suspend fun deviceShell(device: Device, command: String, seconds: Int = 30) =
        adb("-s ${device.serial} shell ${shellQuote(command)}", seconds)

    fun shellQuote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private fun maybeAutoConnect() {
        val s = _state.value
        if (!s.autoReconnect || !s.pairedOnce || autoConnectJob?.isActive == true || pairingJob?.isActive == true) return
        autoConnectJob = scope.launch {
            delay(1500) // let adbd come up and advertise itself
            if (!refreshNow()) return@launch
            if (_state.value.adbInstalled != true || _state.value.connectedDevice != null) return@launch
            Log.d(TAG, "Wireless debugging is on, reconnecting")
            connectNow(null, quiet = true)
        }
    }

    // ---------------- pairing ----------------

    fun startPairing(context: Context) {
        if (pairingJob?.isActive == true) return
        _state.update { it.copy(pairing = Pairing.Searching, message = null) }
        pairingServiceRunning = true
        ContextCompat.startForegroundService(context, Intent(context, AdbPairingService::class.java))
        pairingJob = scope.launch {
            launch {
                delay(10 * 60_000L)
                if (_state.value.pairing !is Pairing.InProgress) stopPairing(context)
            }
            // The pairing dialog advertises a fresh port each time it opens; always use the newest
            runCatching {
                localServicePorts(PAIRING_SERVICE).collect { port ->
                    if (_state.value.pairing !is Pairing.InProgress) setPairing(Pairing.Ready(port))
                }
            }.onFailure { if (it !is kotlinx.coroutines.CancellationException) setPairing(Pairing.Failed(it.message ?: appContext.getString(R.string.notification_adb_pairing_discovery_failed), null)) }
        }
    }

    fun stopPairing(context: Context) {
        pairingServiceRunning = false
        pairingJob?.cancel()
        pairingJob = null
        _state.update { if (it.pairing is Pairing.Paired) it else it.copy(pairing = Pairing.Idle) }
        context.stopService(Intent(context, AdbPairingService::class.java))
    }

    /** Takes what was typed in the notification: the 6-digit code, or "port code" when no port was found. */
    fun submitPairingCode(context: Context, input: String) {
        val numbers = Regex("\\d+").findAll(input).map { it.value }.toList()
        val current = _state.value.pairing
        val knownPort = (current as? Pairing.Ready)?.port ?: (current as? Pairing.Failed)?.port
        val (port, code) = when {
            numbers.size >= 2 -> numbers[0].toIntOrNull() to numbers[1]
            numbers.size == 1 -> knownPort to numbers[0]
            else -> knownPort to ""
        }
        if (code.length != 6) {
            setPairing(Pairing.Failed(appContext.getString(R.string.notification_adb_pairing_bad_code), knownPort))
            return
        }
        if (port == null) {
            setPairing(Pairing.Failed(appContext.getString(R.string.notification_adb_pairing_missing_port), null))
            return
        }
        pair(context, port, code)
    }

    /** Pairs with a port and code typed in the app (the manual fallback). */
    fun pairManually(context: Context, port: Int, code: String) {
        if (_state.value.pairing is Pairing.InProgress || port !in 1..65535) return
        val value = code.trim()
        if (value.length != 6 || !value.all { it in '0'..'9' }) return
        pair(context, port, value, normalizeAdbConnectionHost(_state.value.host) ?: DEFAULT_HOST)
    }

    private fun pair(context: Context, port: Int, code: String, host: String = DEFAULT_HOST) = scope.launch {
        setPairing(Pairing.InProgress(port))
        val out = if (remote) DeviceBridgeHooks.pairServerAdb(appContext, code, port).fold({ "Successfully paired" }, { it.message ?: "Pairing failed" })
        else adb("pair ${shellQuote("$host:$port")} ${shellQuote(code)}", 25).output.trim()
        if (!out.contains("Successfully paired")) {
            // Ubuntu 22.04's adb (29) has no `adb pair`: Wi-Fi pairing needs adb 30 or newer
            if (out.contains("unknown command", ignoreCase = true)) {
                setPairing(Pairing.Failed(appContext.getString(R.string.notification_adb_too_old_pairing), port))
                return@launch
            }
            val reason = out.lineSequence().lastOrNull { it.isNotBlank() }?.removePrefix("error: ") ?: appContext.getString(R.string.notification_adb_no_response)
            setPairing(Pairing.Failed(appContext.getString(R.string.notification_adb_pairing_try_again, reason), port))
            return@launch
        }
        prefs.edit().putBoolean("paired_once", true).apply()
        _state.update { it.copy(pairedOnce = true) }
        setPairing(Pairing.Paired)
        pairingJob?.cancel()
        pairingJob = null
        val connected = if (remote || host == DEFAULT_HOST) connectNow(null, quiet = true) else false
        val device = _state.value.connectedDevice?.serial
        postResult(
            if (connected) appContext.getString(R.string.notification_adb_connected) else appContext.getString(R.string.notification_adb_result_paired),
            if (connected) appContext.getString(R.string.notification_adb_connected_device, device) else appContext.getString(R.string.notification_adb_connect_in_settings)
        )
        if (!connected) report(appContext.getString(R.string.notification_adb_unavailable_port), true)
        if (pairingServiceRunning) stopPairing(context)
    }

    private fun setPairing(pairing: Pairing) {
        _state.update { it.copy(pairing = pairing) }
        if (pairingServiceRunning) {
            runCatching { notificationManager().notify(PAIRING_NOTIFICATION_ID, pairingNotification(appContext)) }
        }
    }

    // ---------------- mDNS ----------------

    /** Ports of [type] services advertised by this device itself (not other phones on the Wi-Fi). */
    private fun localServicePorts(type: String): Flow<Int> = callbackFlow {
        val nsd = appContext.getSystemService(NsdManager::class.java)
        val resolving = Mutex() // older NsdManager rejects concurrent resolves
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                launch {
                    val resolved = resolving.withLock { resolve(nsd, info) } ?: return@launch
                    @Suppress("DEPRECATION")
                    if (isLocalAddress(resolved.host)) trySend(resolved.port)
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { close(IllegalStateException("mDNS discovery failed ($errorCode)")) }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? = withTimeoutOrNull(5_000) {
        suspendCancellableCoroutine { cont ->
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { if (cont.isActive) cont.resume(null) }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) { if (cont.isActive) cont.resume(serviceInfo) }
            })
        }
    }

    private fun isLocalAddress(address: InetAddress?): Boolean =
        address != null && (address.isLoopbackAddress || runCatching { NetworkInterface.getByInetAddress(address) != null }.getOrDefault(false))

    // ---------------- notifications ----------------

    private fun notificationManager() = appContext.getSystemService(NotificationManager::class.java)

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.notification_adb_pairing_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                description = context.getString(R.string.notification_adb_pairing_channel_description)
                setShowBadge(false)
            }
        )
    }

    fun pairingNotification(context: Context): android.app.Notification {
        ensureChannel(context)
        val pairing = _state.value.pairing
        val (title, text) = when (pairing) {
            is Pairing.Ready -> context.getString(R.string.notification_adb_pairing_ready) to context.getString(R.string.notification_adb_pairing_ready_instruction)
            is Pairing.InProgress -> context.getString(R.string.notification_adb_pairing_in_progress) to context.getString(R.string.notification_adb_pairing_target, _state.value.host, pairing.port)
            is Pairing.Failed -> context.getString(R.string.notification_adb_pairing_failed) to pairing.message
            is Pairing.Paired -> context.getString(R.string.notification_adb_paired) to context.getString(R.string.device_adb_connecting)
            else -> context.getString(R.string.notification_adb_pairing_wait) to context.getString(R.string.notification_adb_pairing_wait_instruction)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(pairing is Pairing.Searching || pairing is Pairing.InProgress || pairing is Pairing.Paired)
            .setContentIntent(PendingIntent.getActivity(context, 0,
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, context.getString(R.string.device_adb_action_stop), servicePendingIntent(context, AdbPairingService.ACTION_STOP, 1, mutable = false))
        if (pairing is Pairing.InProgress || pairing is Pairing.Paired) {
            builder.setProgress(0, 0, true)
        } else {
            val hasPort = pairing is Pairing.Ready || (pairing as? Pairing.Failed)?.port != null
            val label = if (hasPort) context.getString(R.string.notification_adb_enter_code) else context.getString(R.string.notification_adb_enter_port_and_code)
            val input = RemoteInput.Builder(KEY_PAIRING_CODE)
                .setLabel(if (hasPort) context.getString(R.string.notification_adb_code_format) else context.getString(R.string.notification_adb_port_and_code_format))
                .build()
            builder.addAction(
                NotificationCompat.Action.Builder(0, label, servicePendingIntent(context, AdbPairingService.ACTION_CODE, 2, mutable = true))
                    .addRemoteInput(input)
                    .setAllowGeneratedReplies(false)
                    .build()
            )
        }
        return builder.build()
    }

    private fun servicePendingIntent(context: Context, action: String, requestCode: Int, mutable: Boolean): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or when {
            mutable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> PendingIntent.FLAG_MUTABLE
            mutable -> 0
            else -> PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getService(context, requestCode, Intent(context, AdbPairingService::class.java).setAction(action), flags)
    }

    private fun postResult(title: String, text: String) = runCatching {
        ensureChannel(appContext)
        notificationManager().notify(
            RESULT_NOTIFICATION_ID,
            NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(appContext.applicationInfo.icon)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setTimeoutAfter(30_000)
                .build()
        )
    }
}
