package app.tslink.engine

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.lang.reflect.Proxy
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/**
 * Restart the Wi-Fi hotspot on a fixed public-looking subnet (phone 9.9.0.1,
 * car 9.9.0.2): the Tesla browser refuses private addresses. Uses the system
 * TetheringManager API (Android 11+), which needs shell rights.
 */
@SuppressLint("PrivateApi")
object Hotspot {
    const val PHONE = "9.9.0.1"
    private const val TETHERING_WIFI = 0
    private const val BAND_5GHZ = 2
    private const val TAG = "tslink"
    private const val OFF_POLLS = 15
    private const val OFF_POLL_MS = 200L
    private val STATES_OFF = setOf(11, 14)

    private val instances = ConcurrentHashMap<String, ApInstance>()

    private val watching by lazy {
        runCatching {
            val wm = Shell.context.getSystemService(WifiManager::class.java)
            val cbClass = Class.forName("android.net.wifi.WifiManager\$SoftApCallback")
            val cb = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { proxy, m, args ->
                val first = args?.getOrNull(0)
                val second = args?.getOrNull(1)
                when {
                    m.name == "hashCode" -> System.identityHashCode(proxy)
                    m.name == "equals" -> proxy === first
                    m.name == "toString" -> "tslink SoftApCallback"
                    m.name == "onInfoChanged" && first is List<*> -> onInfo(first)
                    m.name == "onConnectedClientsChanged" && first != null && second is List<*> -> onClients(first, second)
                    m.name == "onStateChanged" && stateOf(first) in STATES_OFF -> instances.clear()
                    else -> null
                }
            }
            WifiManager::class.java.getMethod("registerSoftApCallback", Executor::class.java, cbClass)
                .invoke(wm, Executor { it.run() }, cb)
        }.onFailure { Log.w(TAG, "hotspot info: ${Shell.cause(it)}") }.isSuccess
    }

    private fun Any.call(name: String): Any? = javaClass.getMethod(name).invoke(this)

    private fun stateOf(arg: Any?): Int? = when (arg) {
        is Int -> arg
        null -> null
        else -> runCatching { arg.call("getState") as Int }.getOrNull()
    }

    private fun idOf(info: Any) = info.call("getApInstanceIdentifier") as String? ?: ""

    private fun onInfo(infos: List<*>) {
        val now = infos.filterNotNull().associate { info ->
            val id = idOf(info)
            id to ApInstance(info.call("getFrequency") as Int, widthMhz(info.call("getBandwidth") as Int), instances[id]?.clients ?: 0)
        }
        instances.keys.retainAll(now.keys)
        instances.putAll(now)
    }

    private fun onClients(info: Any, clients: List<*>) {
        instances.computeIfPresent(idOf(info)) { _, i -> i.copy(clients = clients.size) }
    }

    fun link(): String? = runCatching {
        if (!watching || !carModeOn()) return null
        linkLabel(instances.values.toList(), phoneWifiMhz())
    }.getOrNull()

    private fun manager(): Any {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "tethering") as IBinder?
            ?: error("tethering service not found")
        val c = Class.forName("android.net.TetheringManager").getDeclaredConstructor(Context::class.java, Supplier::class.java)
        c.isAccessible = true
        return c.newInstance(Shell.context, Supplier { binder })
    }

    /** Restart the hotspot: on the fixed car subnet, or normal (car = false). */
    fun start(car: Boolean): String {
        val tm = manager()
        val wm = Shell.context.getSystemService(WifiManager::class.java)
        val wifiMhz = phoneWifiMhz()
        val channel = carHotspot5GhzChannel(Build.VERSION.SDK_INT, car, wifiMhz)
        if (car && channel == null) Log.i(TAG, "car hotspot: band left to Android (phone Wi-Fi $wifiMhz MHz)")
        for (ch in fiveGhzAttempts(channel)) {
            val name = if (ch == 0) "auto" else ch.toString()
            val result = runCatching { startOnce(tm, car, fiveGhzConfig(wm, ch)) }.getOrElse { "failed: ${Shell.cause(it)}" }
            if (result == "ok") {
                Log.i(TAG, "car hotspot on 5 GHz (channel $name)")
                return result
            }
            Log.w(TAG, "5 GHz car hotspot (channel $name) refused ($result)")
        }
        return startOnce(tm, car, null)
    }

    private val connectionInfo by lazy {
        runCatching {
            val wifi = Shell.service("wifi", "android.net.wifi.IWifiManager")!!
            val get = wifi.javaClass.getMethod("getConnectionInfo", String::class.java, String::class.java)
            val read: () -> Any = { get.invoke(wifi, Shell.PACKAGE, null)!! }
            read
        }.onFailure { Log.w(TAG, "no Wi-Fi service: ${Shell.cause(it)}") }.getOrNull()
    }

    private fun phoneWifiMhz(): Int = runCatching { connectionInfo!!().call("getFrequency") as Int }.getOrDefault(-1)

    private fun fiveGhzConfig(wm: WifiManager, channel: Int): Any {
        val saved = WifiManager::class.java.getMethod("getSoftApConfiguration").invoke(wm)!!
        val builder = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
        val b = builder.getConstructor(saved.javaClass).newInstance(saved)
        if (channel == 0) {
            builder.getMethod("setBand", Int::class.javaPrimitiveType).invoke(b, BAND_5GHZ)
        } else {
            builder.getMethod("setChannel", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(b, channel, BAND_5GHZ)
        }
        return builder.getMethod("build").invoke(b)!!
    }

    private fun startOnce(tm: Any, car: Boolean, softAp: Any?): String {
        stop(tm)
        Thread.sleep(1500)
        val builderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        val b = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(TETHERING_WIFI)
        if (car) {
            val la = Class.forName("android.net.LinkAddress")
            val lac = la.getDeclaredConstructor(String::class.java).apply { isAccessible = true }
            builderClass.getMethod("setStaticIpv4Addresses", la, la).invoke(b, lac.newInstance("$PHONE/24"), lac.newInstance("9.9.0.2/24"))
        }
        builderClass.getMethod("setExemptFromEntitlementCheck", Boolean::class.javaPrimitiveType).invoke(b, true)
        builderClass.getMethod("setShouldShowEntitlementUi", Boolean::class.javaPrimitiveType).invoke(b, false)
        if (softAp != null) builderClass.getMethod("setSoftApConfiguration", softAp.javaClass).invoke(b, softAp)
        val request = builderClass.getMethod("build").invoke(b)

        val cbClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
        val done = CountDownLatch(1)
        var result = "timeout"
        val cb = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { _, m, args ->
            when (m.name) {
                "onTetheringStarted" -> { result = "ok"; done.countDown() }
                "onTetheringFailed" -> { result = "failed: error ${args?.getOrNull(0)}"; done.countDown() }
            }
            null
        }
        tm.javaClass.getMethod("startTethering", request.javaClass, Executor::class.java, cbClass)
            .invoke(tm, request, Executor { it.run() }, cb)
        done.await(15, TimeUnit.SECONDS)
        return result
    }

    /** The hotspot is up on the fixed car address. */
    fun carModeOn(): Boolean = hasCarAddress(
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && isHotspotInterface(it.name) }
            .flatMap { i -> i.inetAddresses.toList().mapNotNull { it.hostAddress } },
    )

    /** Hotspot off (car gone). */
    fun off(): String {
        stop(manager())
        // Gone before returning: a car reconnecting right after must see it off and start it again.
        repeat(OFF_POLLS) {
            if (!carModeOn()) return "off"
            Thread.sleep(OFF_POLL_MS)
        }
        return "still on"
    }

    private fun stop(tm: Any) {
        tm.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(tm, TETHERING_WIFI)
    }
}

/** One of the phone's [addresses] is the car hotspot's. */
internal fun hasCarAddress(addresses: List<String>) = Hotspot.PHONE in addresses

/** A Wi-Fi hotspot interface by name (not a VPN that happens to use the address). */
internal fun isHotspotInterface(name: String) = name.startsWith("ap") || name.startsWith("wlan") || name.startsWith("softap")

/** Already up in car mode: restarting would only drop the car's Wi-Fi. */
internal fun hotspotNeedsStart(on: Boolean, carUp: Boolean) = !(on && carUp)

internal fun carHotspot5GhzChannel(sdk: Int, car: Boolean, phoneWifiMhz: Int): Int? = when {
    !car || sdk < 36 -> null
    phoneWifiMhz in RADAR_MHZ -> null
    phoneWifiMhz in BAND_5_MHZ -> channelOf(phoneWifiMhz)
    else -> 0
}

private val BAND_24_MHZ = 2400..2500
private val BAND_5_MHZ = 5150..5895
private val RADAR_MHZ = 5260..5720

internal data class ApInstance(val mhz: Int, val widthMhz: Int, val clients: Int)

internal fun fiveGhzAttempts(channel: Int?): List<Int> = when (channel) {
    null -> emptyList()
    0 -> listOf(0)
    else -> listOf(channel, 0)
}

internal fun channelOf(mhz: Int): Int? = when {
    mhz == 2484 -> 14
    mhz == 5935 -> 2
    mhz in BAND_24_MHZ -> (mhz - 2407) / 5
    mhz in BAND_5_MHZ -> (mhz - 5000) / 5
    mhz in 5955..7115 -> (mhz - 5950) / 5
    else -> null
}

private fun bandLabel(mhz: Int) = when (mhz) {
    in BAND_24_MHZ -> "2.4 GHz"
    in BAND_5_MHZ -> "5 GHz"
    else -> "6 GHz"
}

internal fun widthMhz(softApBandwidth: Int) = when (softApBandwidth) {
    1, 2 -> 20
    3 -> 40
    4 -> 80
    5, 6 -> 160
    11 -> 320
    else -> 0
}

internal fun linkLabel(ap: List<ApInstance>, wifiMhz: Int): String? {
    val used = ap.filter { it.clients > 0 }.ifEmpty { ap }.filter { channelOf(it.mhz) != null }
    if (used.isEmpty()) return null
    val hotspot = used.joinToString(" + ") {
        "${bandLabel(it.mhz)} channel ${channelOf(it.mhz)}" + if (it.widthMhz > 0) ", ${it.widthMhz} MHz" else ""
    }
    val wifi = channelOf(wifiMhz)?.let { ch ->
        " · phone Wi-Fi ${bandLabel(wifiMhz)} channel $ch" + if (used.any { it.mhz == wifiMhz }) " (same channel)" else ""
    }
    return "car hotspot $hotspot${wifi.orEmpty()}"
}
