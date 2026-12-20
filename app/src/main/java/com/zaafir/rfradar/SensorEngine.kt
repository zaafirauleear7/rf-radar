package com.zaafir.rfradar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sqrt
import android.bluetooth.le.ScanResult as BleScanResult

/**
 * Turns radio signal strength (RSSI) from three kinds of sources into MOTION / PRESENT / EMPTY.
 *
 *  - CONNECTED: the Wi-Fi network the phone is connected to (most stable, about 1 reading/s)
 *  - BLE:       Bluetooth Low Energy devices around (earbuds, watches, TVs...), several readings/s
 *  - SCAN:      nearby Wi-Fi networks, without connecting (every 3 s at best)
 *
 * Each source is a "link". A link first calibrates for CALIB_MS on its own, and only links that
 * were steady during calibration are trusted. Devices that move by themselves are ignored.
 */
class SensorEngine(context: Context) {

    enum class Kind { CONNECTED, BLE, SCAN }
    enum class State { STARTING, CALIBRATING, EMPTY, PRESENT, MOTION, NO_SOURCES }

    class Link(val key: String, val kind: Kind, var label: String) {
        val samples = ArrayDeque<Pair<Long, Int>>()
        val calib = ArrayList<Int>()
        var firstSeen = 0L
        var lastSeen = 0L
        var lastScanTs = 0L
        var baseline: Double? = null
        var calibSd = 0.0
        var noiseSd = 1.0          // this link's own normal fluctuation, learned and kept up to date
        var steady = false
        var calibrated = false
        var last = 0
        var prev: Int? = null
        var mean = 0.0
        var sd = 0.0
        var active = false
        var motion = false
        val drop: Double get() = baseline?.let { it - mean } ?: 0.0
    }

    data class LinkView(val key: String, val kind: Kind, val label: String, val rssi: Int,
                        val active: Boolean, val motion: Boolean, val drop: Double)

    data class Snapshot(
        val state: State,
        val calibSecondsLeft: Int,
        val links: List<LinkView>,
        val connectedRssi: Int?,
        val connectedSd: Double,
        val bleActive: Int, val bleSeen: Int,
        val scanActive: Int, val scanSeen: Int,
        val sensitivity: Double,
        val scanThrottled: Boolean,
        val bleRunning: Boolean,
    )

    companion object {
        const val CALIB_MS = 20_000L
        const val WINDOW_MS = 6_000L            // BLE
        const val WINDOW_CONNECTED_MS = 10_000L
        const val WINDOW_SCAN_MS = 12_000L
        const val FORGET_MS = 90_000L
        const val STALE_MS = 8_000L
        const val MOTION_HOLD_MS = 2_500L
        const val SCAN_EVERY_MS = 3_000L
        const val PRESENCE_DROP_DB = 3.0
        const val MOTION_JUMP_DB = 4
    }

    private val appContext = context.applicationContext
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val bt = appContext.getSystemService(BluetoothManager::class.java)?.adapter
    private val handler = Handler(Looper.getMainLooper())
    private val links = LinkedHashMap<String, Link>()

    /** When true, the phone's own Wi-Fi connection (and its router in scans) is not used. */
    var ignoreConnected = false
        @Synchronized set(v) {
            field = v
            if (v) {
                links.remove("connected")
                myBssid?.let { links.remove("wifi:$it") }
            }
        }
    private var myBssid: String? = null

    /**
     * Sensitivity, as a multiple of each link's own normal noise.
     * Motion = a link fluctuating this many times more than it usually does. Lower = more sensitive.
     */
    var motionSd = 2.5
        set(v) { field = v.coerceIn(1.2, 6.0) }

    private var resetAt = SystemClock.elapsedRealtime()
    private var lastMotionAt = 0L
    private var running = false
    private var scanThrottled = false
    private var bleScanner: BluetoothLeScanner? = null
    private var bleRunning = false

    // ---------------- sources ----------------

    private val scanReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) = readScanResults()
    }

    private val bleCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: BleScanResult) = onBle(result)
        override fun onBatchScanResults(results: MutableList<BleScanResult>) { results.forEach { onBle(it) } }
        override fun onScanFailed(errorCode: Int) { bleRunning = false }
    }

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                scanThrottled = wifi?.startScan() != true   // deprecated, but still the only way
            } catch (_: SecurityException) { scanThrottled = true }
            handler.postDelayed(this, SCAN_EVERY_MS)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(scanReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(scanReceiver, filter)
        }
        handler.post(scanLoop)
        try {
            if (bt != null && bt.isEnabled) {
                bleScanner = bt.bluetoothLeScanner
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setReportDelay(0)
                    .build()
                bleScanner?.startScan(null, settings, bleCallback)
                bleRunning = bleScanner != null
            }
        } catch (_: SecurityException) {
            bleRunning = false
        } catch (_: IllegalStateException) {
            bleRunning = false
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(scanLoop)
        try { appContext.unregisterReceiver(scanReceiver) } catch (_: IllegalArgumentException) {}
        try { bleScanner?.stopScan(bleCallback) } catch (_: Exception) {}
        bleRunning = false
    }

    /** Forget all baselines and calibrate again (keep the line clear for 20 s). */
    @Synchronized
    fun recalibrate() {
        links.clear()
        resetAt = SystemClock.elapsedRealtime()
        lastMotionAt = 0L
    }

    @SuppressLint("MissingPermission")
    private fun onBle(r: BleScanResult) {
        val addr = r.device?.address ?: return
        // The name a device broadcasts in its advertisement, when it has one (no extra permission needed)
        val name = r.scanRecord?.deviceName?.takeIf { it.isNotBlank() }?.take(14) ?: "BT ${addr.takeLast(5)}"
        add("ble:$addr", Kind.BLE, name, r.rssi, null)
    }

    @SuppressLint("MissingPermission")
    private fun readScanResults() {
        val results = try { wifi?.scanResults } catch (_: SecurityException) { null } ?: return
        for (r in results) {
            if (ignoreConnected && r.BSSID != null && r.BSSID == myBssid) continue
            @Suppress("DEPRECATION")
            val name = r.SSID?.takeIf { it.isNotBlank() } ?: "hidden"
            add("wifi:${r.BSSID}", Kind.SCAN, name.take(14), r.level, r.timestamp)
        }
    }

    private var lastConnectedSample = 0L

    private fun pollConnected() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastConnectedSample < 1_000L) return      // one sample per second, like the Mac script
        lastConnectedSample = now
        @Suppress("DEPRECATION")
        val info = try { wifi?.connectionInfo } catch (_: SecurityException) { null } ?: return
        info.bssid?.takeIf { it != "02:00:00:00:00:00" }?.let { myBssid = it }
        if (ignoreConnected) return
        val rssi = info.rssi
        if (rssi in -110..-1) add("connected", Kind.CONNECTED, "Wi-Fi link", rssi, null)
    }

    @Synchronized
    private fun add(key: String, kind: Kind, label: String, rssi: Int, scanTs: Long?) {
        if (rssi !in -120..-1) return
        val now = SystemClock.elapsedRealtime()
        val link = links.getOrPut(key) { Link(key, kind, label).also { it.firstSeen = now } }
        if (scanTs != null) {               // cached scan results come back again: skip repeats
            if (scanTs == link.lastScanTs) return
            link.lastScanTs = scanTs
        }
        link.label = label
        link.prev = if (link.samples.isEmpty()) null else link.last
        link.last = rssi
        link.lastSeen = now
        link.samples.addLast(now to rssi)
        if (!link.calibrated) link.calib.add(rssi)
    }

    // ---------------- detection ----------------

    /** The connected Wi-Fi counts double: it is the steadiest source. */
    private fun weight(l: Link): Int = if (l.kind == Kind.CONNECTED) 2 else 1

    @Synchronized
    fun tick(): Snapshot {
        val now = SystemClock.elapsedRealtime()
        pollConnected()

        val iter = links.values.iterator()
        while (iter.hasNext()) if (now - iter.next().lastSeen > FORGET_MS) iter.remove()

        for (l in links.values) {
            val window = when (l.kind) { Kind.CONNECTED -> WINDOW_CONNECTED_MS; Kind.SCAN -> WINDOW_SCAN_MS; Kind.BLE -> WINDOW_MS }
            while (l.samples.isNotEmpty() && now - l.samples.first().first > window) l.samples.removeFirst()
            val vals = l.samples.map { s -> s.second.toDouble() }
            if (vals.isNotEmpty()) {
                l.mean = vals.average()
                l.sd = sqrt(vals.sumOf { v -> (v - l.mean) * (v - l.mean) } / vals.size)
            }

            // Each link calibrates on its own first CALIB_MS
            if (!l.calibrated && now - l.firstSeen >= CALIB_MS) {
                val need = when (l.kind) { Kind.CONNECTED -> 8; Kind.BLE -> 12; Kind.SCAN -> 4 }
                if (l.calib.size >= need) {
                    val sorted = l.calib.sorted()
                    val med = sorted[sorted.size / 2].toDouble()
                    val m = l.calib.average()
                    l.calibSd = sqrt(l.calib.sumOf { v -> (v - m) * (v - m) } / l.calib.size)
                    l.baseline = med
                    l.noiseSd = maxOf(l.calibSd, 0.3)
                    l.steady = l.calibSd <= when (l.kind) { Kind.CONNECTED -> 2.5; Kind.SCAN -> 4.0; Kind.BLE -> 4.0 }
                    l.calibrated = true
                    l.calib.clear()
                } else if (now - l.firstSeen > 120_000L) {
                    l.calibrated = true          // too few readings in 2 min: stays untrusted
                    l.calib.clear()
                }
            }

            val minSamples = if (l.kind == Kind.SCAN) 2 else 3
            l.active = l.calibrated && l.steady && l.baseline != null &&
                now - l.lastSeen < STALE_MS && l.samples.size >= minSamples

            // Each link is judged against its OWN normal noise: a quiet link reacts to small changes,
            // a naturally jumpy one needs a bigger change. Small floors stop pure rounding noise.
            val sdFloor = when (l.kind) { Kind.CONNECTED -> 0.6; Kind.SCAN -> 1.0; Kind.BLE -> 1.5 }
            val jumpFloor = when (l.kind) { Kind.CONNECTED -> 2.0; Kind.SCAN -> 3.0; Kind.BLE -> 5.0 }
            val sdLimit = maxOf(motionSd * l.noiseSd, sdFloor)
            val jumpLimit = maxOf(2.0 * motionSd * l.noiseSd, jumpFloor)
            val jump = l.prev?.let { p -> abs(l.last - p) } ?: 0
            l.motion = l.active && (l.sd > sdLimit || jump >= jumpLimit)

            // When calm: follow slow drift of the baseline, and keep learning the link's normal noise
            if (l.active && !l.motion) {
                l.baseline = l.baseline!! + 0.002 * (l.mean - l.baseline!!)
                l.noiseSd = maxOf(0.3, l.noiseSd + 0.01 * (l.sd - l.noiseSd))
            }
        }

        val active = links.values.filter { l -> l.active }
        val motionScore = active.filter { l -> l.motion }.sumOf { l -> weight(l) }
        val needed = if (active.sumOf { l -> weight(l) } <= 1) 1 else 2
        if (motionScore >= needed) lastMotionAt = now

        val conn = links["connected"]
        val dropping = active.count { l -> l.drop > PRESENCE_DROP_DB }
        val present = (conn != null && conn.active && conn.drop > PRESENCE_DROP_DB) ||
            (dropping >= 2 && dropping >= 0.4 * active.size)

        val calibLeft = ((CALIB_MS - (now - resetAt)) / 1000).toInt()
        val state = when {
            now - lastMotionAt < MOTION_HOLD_MS && lastMotionAt > 0 -> State.MOTION
            calibLeft > 0 -> State.CALIBRATING
            links.isEmpty() -> State.NO_SOURCES
            active.isEmpty() -> State.NO_SOURCES
            present -> State.PRESENT
            else -> State.EMPTY
        }

        return Snapshot(
            state = state,
            calibSecondsLeft = calibLeft.coerceAtLeast(0),
            links = links.values.map { l -> LinkView(l.key, l.kind, l.label, l.last, l.active, l.motion, l.drop) },
            connectedRssi = conn?.takeIf { now - it.lastSeen < STALE_MS }?.last,
            connectedSd = conn?.sd ?: 0.0,
            bleActive = active.count { l -> l.kind == Kind.BLE },
            bleSeen = links.values.count { l -> l.kind == Kind.BLE },
            scanActive = active.count { l -> l.kind == Kind.SCAN },
            scanSeen = links.values.count { l -> l.kind == Kind.SCAN },
            sensitivity = motionSd,
            scanThrottled = scanThrottled,
            bleRunning = bleRunning,
        )
    }
}
