package com.zaafir.rfradar

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var engine: SensorEngine
    private lateinit var radar: RadarView
    private lateinit var status: TextView
    private lateinit var threat: TextView
    private lateinit var info: TextView
    private val ui = Handler(Looper.getMainLooper())
    private var visible = false
    private var askedPermissions = false
    private var askedLocation = false

    private val green = Color.rgb(0, 230, 90)
    private val red = Color.rgb(255, 60, 60)
    private val yellow = Color.rgb(255, 200, 40)
    private val grey = Color.rgb(150, 150, 150)

    private val loop = object : Runnable {
        override fun run() {
            if (!visible) return
            render(engine.tick())
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine = SensorEngine(this)
        val prefs = getSharedPreferences("rfradar", MODE_PRIVATE)
        engine.ignoreConnected = prefs.getBoolean("ignoreConnected", false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(24, 48, 24, 24)
        }
        val title = mono("SECTOR SURVEILLANCE  //  RF-1", 15f, Color.WHITE).apply { gravity = Gravity.CENTER }
        radar = RadarView(this)
        status = mono("STARTING", 26f, green).apply { gravity = Gravity.CENTER; setTypeface(Typeface.MONOSPACE, Typeface.BOLD) }
        threat = mono("", 16f, green).apply { gravity = Gravity.CENTER }
        info = mono("", 13f, green)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(button("RECALIBRATE") { engine.recalibrate() }, weight())
        buttons.addView(button("SENS -") { engine.motionSd += 0.3 }, weight())
        buttons.addView(button("SENS +") { engine.motionSd -= 0.3 }, weight())

        root.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(radar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(threat, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(info, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val myWifi = button(myWifiLabel()) {}
        myWifi.setOnClickListener {
            engine.ignoreConnected = !engine.ignoreConnected
            prefs.edit().putBoolean("ignoreConnected", engine.ignoreConnected).apply()
            myWifi.text = myWifiLabel()
        }
        radar.showNames = prefs.getBoolean("showNames", false)
        val names = button(namesLabel()) {}
        names.setOnClickListener {
            radar.showNames = !radar.showNames
            prefs.edit().putBoolean("showNames", radar.showNames).apply()
            names.text = namesLabel()
        }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(myWifi, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply { setMargins(6, 12, 6, 0) })
        row2.addView(names, weight())
        root.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty() || askedPermissions) {
            startSensing()                       // run with whatever was granted
        } else {
            askedPermissions = true
            requestPermissions(missing.toTypedArray(), 1)
        }
        ui.post(loop)
    }

    override fun onPause() {
        super.onPause()
        visible = false
        ui.removeCallbacks(loop)
        engine.stop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startSensing()   // start with whatever was granted; the info line says what is missing
    }

    private fun startSensing() {
        engine.start()
        if (!locationOn() && !askedLocation) {
            askedLocation = true
            ui.postDelayed({ startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }, 1500)
        }
    }

    private fun neededPermissions(): List<String> {
        val p = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) p += Manifest.permission.BLUETOOTH_SCAN
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.NEARBY_WIFI_DEVICES
        return p
    }

    private fun locationOn(): Boolean {
        val lm = getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    private fun render(s: SensorEngine.Snapshot) {
        radar.update(s)
        val blink = (System.currentTimeMillis() / 400) % 2 == 0L
        when (s.state) {
            SensorEngine.State.MOTION -> { status.text = "[ CONTACT - MOVING TARGET ]"; status.setTextColor(if (blink) red else Color.WHITE) }
            SensorEngine.State.PRESENT -> { status.text = "[ CONTACT - STATIONARY ]"; status.setTextColor(yellow) }
            SensorEngine.State.EMPTY -> { status.text = "[ ALL CLEAR ]"; status.setTextColor(green) }
            SensorEngine.State.CALIBRATING -> { status.text = "CALIBRATING ${s.calibSecondsLeft}s - KEEP CLEAR"; status.setTextColor(yellow) }
            SensorEngine.State.NO_SOURCES -> { status.text = "SEARCHING FOR SIGNALS"; status.setTextColor(grey) }
            SensorEngine.State.STARTING -> { status.text = "STARTING"; status.setTextColor(grey) }
        }
        val level = when (s.state) {
            SensorEngine.State.MOTION -> 3
            SensorEngine.State.PRESENT -> 2
            SensorEngine.State.EMPTY -> 1
            else -> 0
        }
        threat.text = "THREAT " + "▮".repeat(level * 4) + "·".repeat(12 - level * 4) + "  " +
            listOf("--", "LOW", "ELEVATED", "HIGH")[level]
        threat.setTextColor(if (level == 3) red else if (level == 2) yellow else green)

        val wifiLine = if (engine.ignoreConnected) "WIFI LINK  ignored (other sources only)"
            else s.connectedRssi?.let { "WIFI LINK  $it dBm  var %.1f".format(s.connectedSd) } ?: "WIFI LINK  not connected"
        val warn = buildList {
            if (!s.bleRunning) add("Bluetooth off or not allowed")
            if (s.scanThrottled) add("Wi-Fi scans throttled")
            if (!locationOn()) add("Location off")
        }
        info.text = buildString {
            appendLine(wifiLine)
            appendLine("BT LINKS   ${s.bleActive} trusted / ${s.bleSeen} seen")
            appendLine("WIFI SCAN  ${s.scanActive} trusted / ${s.scanSeen} seen")
            append("SENS       %.1fx normal noise (lower = more sensitive)".format(s.sensitivity))
            if (warn.isNotEmpty()) append("\n! " + warn.joinToString(" | "))
        }
    }

    private fun namesLabel() = if (radar.showNames) "NAMES: ON" else "NAMES: OFF"

    private fun myWifiLabel() = if (engine.ignoreConnected) "MY WI-FI: IGNORED (TAP TO USE)" else "MY WI-FI: USED (TAP TO IGNORE)"

    private fun mono(t: String, size: Float, color: Int) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); typeface = Typeface.MONOSPACE
        setPadding(0, 6, 0, 6)
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 12f; setTextColor(green); typeface = Typeface.MONOSPACE
        setBackgroundColor(Color.rgb(10, 30, 15))
        setOnClickListener { onClick() }
    }

    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(6, 12, 6, 0) }
}
