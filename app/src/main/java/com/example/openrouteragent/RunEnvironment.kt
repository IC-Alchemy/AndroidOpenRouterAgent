package com.example.openrouteragent

import android.app.NotificationManager
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import android.view.accessibility.AccessibilityManager
import kotlinx.coroutines.delay
import org.json.JSONObject

/** How far back a network change still counts as a likely cause of a dropped stream. */
internal const val NETWORK_CHANGE_WINDOW_MILLIS = 120_000L

/** How long a run waits for a working network before it picks up again after a dropped request. */
internal const val NETWORK_WAIT_MILLIS = 30_000L

/** One change of the phone's default network, timed with [SystemClock.elapsedRealtime]. */
internal data class NetworkChange(val at: Long, val what: String)

/**
 * What the phone was doing when a stream dropped: whether the screen was on, whether the app was in front, power
 * saving, and recent network changes. Android aborts open sockets when the phone moves between Wi-Fi and mobile data
 * or cuts an app's network, and that shows up as "Software caused connection abort". This makes the error say which.
 */
object RunEnvironment {
    private const val MAX_CHANGES = 8
    @Volatile private var appContext: Context? = null
    private val changes = ArrayDeque<NetworkChange>()
    private var current: Network? = null
    private var currentLabel: String? = null

    /** Starts watching the default network. Safe to call more than once. */
    fun start(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    record(network, networkLabel(capabilities))
                }

                override fun onLost(network: Network) {
                    synchronized(this@RunEnvironment) {
                        if (network != current) return
                        current = null
                        currentLabel = null
                        add("lost its network")
                    }
                }
            })
        }.onFailure { Log.w("AgentRun", "Could not watch the network: ${it.message}") }
    }

    private fun record(network: Network, label: String) = synchronized(this) {
        if (network == current && label == currentLabel) return
        val previous = currentLabel
        val first = current == null && previous == null && changes.isEmpty()
        current = network
        currentLabel = label
        // The first network seen at start-up is not a change.
        if (!first) add(if (previous == null) "connected to $label" else "switched from $previous to $label")
    }

    /** Call with the lock held. */
    private fun add(what: String) {
        changes.addLast(NetworkChange(SystemClock.elapsedRealtime(), what))
        while (changes.size > MAX_CHANGES) changes.removeFirst()
    }

    /**
     * Whether the phone has a network that reaches the internet (Android has validated it). True before [start], so a
     * missing context never holds a run back.
     */
    fun networkReady(): Boolean {
        val context = appContext ?: return true
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return true
        return runCatching {
            val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(true)
    }

    /** One short line for an error message, or null before [start]. */
    fun describe(): String? {
        val context = appContext ?: return null
        val power = context.getSystemService(PowerManager::class.java)
        val recent = synchronized(this) { changes.toList() }
        return describePhoneState(
            screenOn = power?.isInteractive,
            appInFront = AppVisibility.visible,
            powerSave = power?.isPowerSaveMode == true,
            deviceIdle = power?.isDeviceIdleMode == true,
            changes = recent,
            now = SystemClock.elapsedRealtime(),
        )
    }
}

internal fun networkLabel(capabilities: NetworkCapabilities): String = when {
    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
    else -> "another network"
}

/** Builds the phone line of a dropped-stream error. Network changes older than the window are left out. */
internal fun describePhoneState(
    screenOn: Boolean?, appInFront: Boolean, powerSave: Boolean, deviceIdle: Boolean,
    changes: List<NetworkChange>, now: Long,
): String {
    val parts = mutableListOf<String>()
    screenOn?.let { parts += if (it) "screen on" else "screen off" }
    parts += if (appInFront) "app on screen" else "app in the background"
    if (powerSave) parts += "battery saver on"
    if (deviceIdle) parts += "Doze idle"
    val recent = changes.filter { now - it.at in 0..NETWORK_CHANGE_WINDOW_MILLIS }
    parts += if (recent.isEmpty()) "no network change in the last ${NETWORK_CHANGE_WINDOW_MILLIS / 60_000} minutes"
        else recent.joinToString(", ") { "phone ${it.what} ${ago(now - it.at)} earlier" }
    return parts.joinToString(", ")
}

private fun ago(millis: Long): String =
    if (millis < 1_000) "under a second" else "${(millis + 500) / 1_000} s"

/**
 * Waits until [ready] reports a working network, checking every [pollMillis], for at most [timeoutMillis]. Returns
 * whether the network came up. A request sent the instant the phone moves from Wi-Fi to mobile data fails again, so a
 * run picks up only once the new network works, or after the wait, when the request's own retries take over.
 */
internal suspend fun waitForNetwork(
    ready: () -> Boolean, timeoutMillis: Long = NETWORK_WAIT_MILLIS, pollMillis: Long = 500,
    now: () -> Long = System::currentTimeMillis,
): Boolean {
    val deadline = now() + timeoutMillis
    while (true) {
        if (ready()) return true
        if (now() >= deadline) return false
        delay(pollMillis)
    }
}

/**
 * Live read-only device telemetry for the agent runtime's built-in dynamic parameters.
 * Every field is best-effort: a failed read leaves that key out instead of breaking the
 * snapshot. No new permissions are needed for any of these reads. The runtime reads it
 * fresh on every turn through the WebView bridge, and the copy taken when the run starts
 * travels in the run options as a fallback.
 */
internal fun deviceSnapshot(context: Context): JSONObject {
    val out = JSONObject()
    val app = context.applicationContext
    try {
        val battery = app.getSystemService(BatteryManager::class.java)
        val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (level in 0..100) out.put("batteryLevel", level)
        val sticky = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        out.put("charging", plugged != 0)
    } catch (_: Exception) {
    }
    try {
        val power = app.getSystemService(PowerManager::class.java)
        out.put("powerSave", power?.isPowerSaveMode == true)
        out.put("deviceIdle", power?.isDeviceIdleMode == true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            out.put("thermal", when (power?.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "none"
                PowerManager.THERMAL_STATUS_LIGHT -> "light"
                PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                PowerManager.THERMAL_STATUS_SEVERE -> "severe"
                PowerManager.THERMAL_STATUS_CRITICAL, PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "critical"
                else -> "none"
            })
        }
    } catch (_: Exception) {
    }
    try {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val caps = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
        out.put("network", when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        })
        out.put("metered", connectivity?.isActiveNetworkMetered() == true)
        out.put("roaming", caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING))
        val down = caps?.linkDownstreamBandwidthKbps ?: 0
        if (down > 0) out.put("downstreamKbps", down)
    } catch (_: Exception) {
    }
    try {
        val uiMode = app.getSystemService(UiModeManager::class.java)
        out.put("carMode", uiMode?.currentModeType == Configuration.UI_MODE_TYPE_CAR)
    } catch (_: Exception) {
    }
    try {
        val accessibility = app.getSystemService(AccessibilityManager::class.java)
        out.put("talkBack", accessibility?.isTouchExplorationEnabled == true)
    } catch (_: Exception) {
    }
    try {
        val config = app.resources.configuration
        out.put("fontScale", config.fontScale.toDouble())
        out.put("smallestWidthDp", config.smallestScreenWidthDp)
    } catch (_: Exception) {
    }
    try {
        val notifications = app.getSystemService(NotificationManager::class.java)
        out.put("dnd", when (notifications?.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "all"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority_only"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms_only"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "none"
            else -> "all"
        })
        out.put("localHour", java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY))
    } catch (_: Exception) {
    }
    try {
        out.put("calendarGranted", app.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED)
    } catch (_: Exception) {
    }
    try {
        val users = app.getSystemService(UserManager::class.java)
        out.put("workProfile", users?.isManagedProfile == true)
    } catch (_: Exception) {
    }
    out.put("foreground", AppVisibility.visible)
    return out
}
