package app.ridedeck

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Pocket-phone screen: grant the two permissions, then leave it running in the background. */
class PhoneActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var btButton: Button
    private lateinit var musicButton: Button
    private lateinit var runButton: Button
    private var wantRunning = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun text(s: String, size: Float, color: Int) = TextView(this).apply {
            text = s; textSize = size; setTextColor(color); setPadding(0, 0, 0, pad / 2)
        }.also { box.addView(it) }
        fun button(s: String, onClick: () -> Unit) = Button(this).apply {
            text = s; isAllCaps = false; textSize = 16f; minHeight = (56 * d).toInt()
            setOnClickListener { onClick() }
        }.also { box.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = pad / 2 }) }

        text("RideDeck: my phone", 24f, Color.WHITE)
        statusView = text("", 17f, Color.parseColor("#C6F432"))
        text("This phone shares its music controls and internet with the display on your bike, over Bluetooth. Set it up once, then keep it in your pocket.", 14f, Color.parseColor("#A3A9B2"))
        btButton = button("1. Allow Bluetooth") { askPermissions() }
        musicButton = button("2. Allow music control") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        text("Step 2 opens Android's \"Notification access\" list: switch on RideDeck. Android uses that setting to decide which apps may control the music player. RideDeck does not read your notifications.", 13f, Color.parseColor("#A3A9B2"))
        runButton = button("Stop") {
            wantRunning = !LinkService.running
            if (wantRunning) startLink() else stopService(Intent(this, LinkService::class.java))
            handler.postDelayed({ refresh() }, 300)
        }
        text("Pair the two phones in Android's Bluetooth settings before the first ride.", 13f, Color.parseColor("#A3A9B2"))
        button("Use this phone as the display instead") {
            stopService(Intent(this, LinkService::class.java))
            getSharedPreferences("ridedeck", MODE_PRIVATE).edit().remove("role").apply()
            startActivity(Intent(this, RoleActivity::class.java).putExtra("choose", true))
            finish()
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B0D10")); addView(box) })
        if (!hasBluetooth()) askPermissions()
    }

    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    override fun onResume() {
        super.onResume()
        if (wantRunning && hasBluetooth() && !LinkService.running) startLink()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun hasBluetooth() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasMusicAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.split(":").any { ComponentName.unflattenFromString(it)?.packageName == packageName }
    }

    private fun askPermissions() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) want += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33) want += Manifest.permission.POST_NOTIFICATIONS
        if (want.isNotEmpty()) requestPermissions(want.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (hasBluetooth() && wantRunning) startLink()
        refresh()
    }

    private fun startLink() {
        try { startForegroundService(Intent(this, LinkService::class.java)) } catch (e: Exception) { LinkService.status = "Could not start: ${e.message}" }
    }

    private fun refresh() {
        val bt = hasBluetooth()
        val music = hasMusicAccess()
        btButton.text = if (bt) "1. Bluetooth allowed ✓" else "1. Allow Bluetooth"
        btButton.isEnabled = !bt
        musicButton.text = if (music) "2. Music control allowed ✓" else "2. Allow music control"
        runButton.text = if (LinkService.running) "Stop sharing" else "Start sharing"
        runButton.isEnabled = bt
        statusView.text = when {
            !bt -> "Bluetooth permission needed"
            !LinkService.running -> LinkService.status
            !music -> LinkService.status + " · music control not allowed yet"
            else -> LinkService.status
        }
    }
}
