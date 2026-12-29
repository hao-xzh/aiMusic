package app.pipo.nativeapp

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

object StabilityDiagnostics {
    private val installed = AtomicBoolean(false)
    @Volatile private var applicationContext: Context? = null
    private val _networkRecoveries = MutableStateFlow(0L)
    val networkRecoveries = _networkRecoveries.asStateFlow()

    fun networkSnapshot(context: Context): Map<String, Any?> =
        runCatching { activeNetworkFields(context.applicationContext) }.getOrDefault(emptyMap())

    fun requestSnapshot(): Map<String, Any?> = runCatching {
        val context = applicationContext ?: return@runCatching mapOf("snapshotAvailable" to false)
        environmentFields(context) + mapOf("snapshotAvailable" to true)
    }.getOrElse { error ->
        mapOf("snapshotAvailable" to false, "snapshotErrorType" to error::class.java.simpleName)
    }

    fun requestFailureFields(start: Map<String, Any?>): Map<String, Any?> {
        val end = requestSnapshot()
        val comparable = start["snapshotAvailable"] == true && end["snapshotAvailable"] == true
        fun changed(vararg keys: String): Boolean? =
            if (comparable) keys.any { start[it] != end[it] } else null
        return start.mapKeys { (key, _) -> "start${key.replaceFirstChar { it.uppercaseChar() }}" } +
            end.mapKeys { (key, _) -> "end${key.replaceFirstChar { it.uppercaseChar() }}" } + mapOf(
                "networkChanged" to changed("hasNetwork", "network", "transport"),
                "networkStateChanged" to changed("internet", "validated", "metered", "notMetered", "notRoaming"),
                "deviceStateChanged" to changed("interactive", "deviceIdle", "powerSave", "keyguardLocked"),
            )
    }

    fun install(context: Context) {
        val app = context.applicationContext
        applicationContext = app
        if (!installed.compareAndSet(false, true)) return
        DiagnosticsLogStore.record(
            area = AREA,
            event = "environment_start",
            fields = environmentFields(app),
        )
        registerScreenAndPowerReceiver(app)
        registerNetworkCallback(app)
    }

    fun recordAppForeground(context: Context, foreground: Boolean, resumedCount: Int) {
        DiagnosticsLogStore.record(
            area = AREA,
            event = if (foreground) "app_foreground" else "app_background",
            fields = environmentFields(context.applicationContext) + mapOf("resumedCount" to resumedCount),
        )
    }

    private fun registerScreenAndPowerReceiver(context: Context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val event = when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> "screen_off"
                    Intent.ACTION_SCREEN_ON -> "screen_on"
                    Intent.ACTION_USER_PRESENT -> "user_present"
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> "device_idle_changed"
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> "power_save_changed"
                    else -> "environment_changed"
                }
                DiagnosticsLogStore.record(
                    area = AREA,
                    event = event,
                    fields = environmentFields(ctx.applicationContext) + mapOf("action" to intent.action),
                )
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
    }

    private fun registerNetworkCallback(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        DiagnosticsLogStore.record(
            area = AREA,
            event = "network_initial",
            fields = environmentFields(context),
        )
        runCatching {
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var validatedNetwork: Network? = null
                override fun onAvailable(network: Network) {
                    DiagnosticsLogStore.record(
                        area = AREA,
                        event = "network_available",
                        fields = environmentFields(context) + networkFields(manager, network),
                    )
                }

                override fun onLost(network: Network) {
                    flushRepeatedCapabilities()
                    if (validatedNetwork == network) validatedNetwork = null
                    DiagnosticsLogStore.record(
                        area = AREA,
                        event = "network_lost",
                        fields = environmentFields(context) + mapOf("network" to network.toString()),
                    )
                }

                override fun onLosing(network: Network, maxMsToLive: Int) {
                    DiagnosticsLogStore.record(
                        area = AREA,
                        event = "network_losing",
                        fields = environmentFields(context) +
                            networkFields(manager, network) +
                            mapOf("maxMsToLive" to maxMsToLive),
                    )
                }

                override fun onUnavailable() {
                    validatedNetwork = null
                    DiagnosticsLogStore.record(
                        area = AREA,
                        event = "network_unavailable",
                        fields = environmentFields(context),
                    )
                }

                // network_capabilities 回调很密：带宽估计抖动时同一毫秒连发多条，一天 400+ 条占了诊断导出的大头
                // （2026-10-29）。只在字段集合相对上一条记录变化时写一条；upKbps/downKbps 不计入比较，只有相对
                // 上一条记录变化 ≥4 倍才算变化。被吞掉的重复在下次状态变化（或网络丢失）时合并为一条带
                // repeats / spanMs 的同名记录，字段取最后一次回调的值。回调都在 ConnectivityManager 的单线程上。
                private var lastSignature: Map<String, Any?>? = null
                private var lastRecorded: Map<String, Any?> = emptyMap()
                private var repeatedFields: Map<String, Any?> = emptyMap()
                private var repeats = 0
                private var firstRepeatAtMs = 0L
                private var lastRepeatAtMs = 0L

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    val usable = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (usable && validatedNetwork != network) {
                        validatedNetwork = network
                        _networkRecoveries.value += 1L
                    } else if (!usable && validatedNetwork == network) {
                        validatedNetwork = null
                    }
                    val fields = environmentFields(context) + capabilityFields(networkCapabilities)
                    val signature = fields - BANDWIDTH_KEYS
                    val unchanged = signature == lastSignature &&
                        !bandwidthChanged(lastRecorded["upKbps"], fields["upKbps"]) &&
                        !bandwidthChanged(lastRecorded["downKbps"], fields["downKbps"])
                    if (unchanged) {
                        val now = System.currentTimeMillis()
                        if (repeats == 0) firstRepeatAtMs = now
                        lastRepeatAtMs = now
                        repeats += 1
                        repeatedFields = fields
                        return
                    }
                    flushRepeatedCapabilities()
                    DiagnosticsLogStore.record(area = AREA, event = "network_capabilities", fields = fields)
                    lastSignature = signature
                    lastRecorded = fields
                }

                private fun flushRepeatedCapabilities() {
                    if (repeats == 0) return
                    DiagnosticsLogStore.record(
                        area = AREA,
                        event = "network_capabilities",
                        fields = repeatedFields + mapOf(
                            "repeats" to repeats,
                            "spanMs" to (lastRepeatAtMs - firstRepeatAtMs),
                        ),
                    )
                    repeats = 0
                }
            })
        }.onFailure { err ->
            DiagnosticsLogStore.record(
                area = AREA,
                event = "network_monitor_failed",
                fields = mapOf(
                    "errorType" to err::class.java.simpleName,
                    "message" to err.message,
                ),
            )
        }
    }

    private fun environmentFields(context: Context): Map<String, Any?> {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return mapOf(
            "interactive" to power?.isInteractive,
            "deviceIdle" to (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && power?.isDeviceIdleMode == true),
            "powerSave" to power?.isPowerSaveMode,
            "keyguardLocked" to keyguard?.isKeyguardLocked,
        ) + activeNetworkFields(context)
    }

    private fun activeNetworkFields(context: Context): Map<String, Any?> {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyMap()
        val network = manager.activeNetwork ?: return mapOf(
            "hasNetwork" to false,
            "metered" to manager.isActiveNetworkMetered,
        )
        return mapOf(
            "hasNetwork" to true,
            "metered" to manager.isActiveNetworkMetered,
            "network" to network.toString(),
        ) + networkFields(manager, network)
    }

    private fun networkFields(manager: ConnectivityManager, network: Network): Map<String, Any?> {
        val caps = manager.getNetworkCapabilities(network) ?: return mapOf("network" to network.toString())
        return mapOf("network" to network.toString()) + capabilityFields(caps)
    }

    private fun capabilityFields(caps: NetworkCapabilities): Map<String, Any?> {
        return mapOf(
            "transport" to transports(caps),
            "internet" to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            "validated" to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            "notMetered" to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            "notRoaming" to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
            "downKbps" to caps.linkDownstreamBandwidthKbps,
            "upKbps" to caps.linkUpstreamBandwidthKbps,
        )
    }

    private fun transports(caps: NetworkCapabilities): String {
        val names = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("bluetooth")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
        }
        return names.joinToString("|").ifBlank { "unknown" }
    }

    private const val AREA = "stability"
    private val BANDWIDTH_KEYS = setOf("upKbps", "downKbps")

    /** 带宽估计只有量级变化（相对上一条记录 ≥4 倍）才算变化；≤0 视为未知，不触发。 */
    private fun bandwidthChanged(previous: Any?, current: Any?): Boolean {
        val before = (previous as? Int) ?: return false
        val after = (current as? Int) ?: return false
        if (before == after || before <= 0 || after <= 0) return false
        return maxOf(before, after).toDouble() / minOf(before, after) >= 4.0
    }
}
