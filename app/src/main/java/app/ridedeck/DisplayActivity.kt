package app.ridedeck

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/**
 * The screen on the bike. Shows the web UI from the app's assets in a full-screen WebView and
 * gives it three things: GPS position, the Bluetooth link to the pocket phone, and a network
 * path where every map, route and search request travels over that link.
 */
class DisplayActivity : Activity() {

    companion object {
        const val APP_HOST = "app.ridedeck"
        const val STALE_MS = 7L * 24 * 3600 * 1000
    }

    private lateinit var web: WebView
    private val prefs by lazy { getSharedPreferences("ridedeck", Context.MODE_PRIVATE) }
    private val cacheDir2 by lazy { File(cacheDir, "net").apply { mkdirs() } }

    @Volatile private var running = false
    @Volatile private var link: Link? = null
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var linkState = "off"
    @Volatile private var linkName = ""
    private var clientThread: Thread? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0B0D10"))
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
        }
        web.addJavascriptInterface(Bridge(), "RideDeckNative")
        web.webViewClient = Client()
        setContentView(web)
        hideSystemBars()
        web.loadUrl("https://$APP_HOST/index.html")

        val want = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) want += Manifest.permission.BLUETOOTH_CONNECT
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (running) { startGps(); restartClient() }
    }

    override fun onStart() {
        super.onStart()
        running = true
        startGps()
        restartClient()
    }

    override fun onStop() {
        running = false
        stopGps()
        closeSocket()
        clientThread?.interrupt()
        super.onStop()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = js(JSONObject().put("t", "back"))

    private fun js(msg: JSONObject) {
        val code = "window.onNative&&window.onNative($msg)"
        web.post { web.evaluateJavascript(code, null) }
    }

    // ---------------- GPS ----------------

    private val gps = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            js(
                JSONObject().put("t", "gps").put("lat", l.latitude).put("lon", l.longitude)
                    .put("speed", if (l.hasSpeed()) l.speed.toDouble() else 0.0)
                    .put("bearing", if (l.hasBearing()) l.bearing.toDouble() else JSONObject.NULL)
                    .put("acc", if (l.hasAccuracy()) l.accuracy.toDouble() else 0.0)
            )
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private fun startGps() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(LocationManager::class.java)
        try {
            lm.removeUpdates(gps)
            if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gps, mainLooper)
                lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { gps.onLocationChanged(it) }
            }
        } catch (e: Exception) {
        }
    }

    private fun stopGps() {
        try { getSystemService(LocationManager::class.java).removeUpdates(gps) } catch (e: Exception) {}
    }

    // ---------------- Bluetooth link ----------------

    private fun hasBluetooth() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun setLink(state: String, name: String) {
        linkState = state
        linkName = name
        js(JSONObject().put("t", "link").put("state", state).put("name", name))
    }

    private fun closeSocket() {
        link?.close()
        try { socket?.close() } catch (e: Exception) {}
    }

    private fun restartClient() {
        clientThread?.interrupt()
        closeSocket()
        clientThread = thread(name = "link-client", isDaemon = true) { clientLoop() }
    }

    private fun clientLoop() {
        val me = Thread.currentThread()
        while (running && !me.isInterrupted) {
            try {
                val addr = prefs.getString("phoneAddr", null)
                val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                if (addr == null || adapter == null || !adapter.isEnabled || !hasBluetooth()) {
                    setLink("off", "")
                    Thread.sleep(3000)
                    continue
                }
                val device = adapter.getRemoteDevice(addr)
                val name = device.name ?: "your phone"
                setLink("connecting", name)
                val s = device.createRfcommSocketToServiceRecord(Link.SERVICE_UUID)
                socket = s
                s.connect()
                val done = CountDownLatch(1)
                val l = Link(s.inputStream, s.outputStream, object : Link.Listener {
                    override fun onJson(text: String) {
                        try { js(JSONObject(text)) } catch (e: Exception) {}
                    }
                    override fun onHttpRequest(id: Int, url: String) {}
                    override fun onClosed() { done.countDown() }
                })
                link = l
                l.start()
                l.sendJson("""{"t":"hello"}""")
                setLink("connected", name)
                while (!done.await(15, TimeUnit.SECONDS)) l.sendJson("""{"t":"ping"}""")
                link = null
                try { s.close() } catch (e: Exception) {}
                setLink("off", name)
                Thread.sleep(2000)
            } catch (e: InterruptedException) {
                break
            } catch (e: SecurityException) {
                setLink("off", "")
                try { Thread.sleep(3000) } catch (i: InterruptedException) { break }
            } catch (e: Exception) {
                try { socket?.close() } catch (x: Exception) {}
                setLink("off", linkName)
                try { Thread.sleep(4000) } catch (i: InterruptedException) { break }
            }
        }
    }

    private fun pairedDevices(): JSONArray {
        val out = JSONArray()
        if (!hasBluetooth()) return out
        try {
            val current = prefs.getString("phoneAddr", null)
            getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices?.forEach {
                out.put(JSONObject().put("name", it.name ?: it.address).put("addr", it.address).put("current", it.address == current))
            }
        } catch (e: SecurityException) {
        }
        return out
    }

    /** Calls from the web UI. These arrive on a WebView thread, not the main thread. */
    inner class Bridge {
        @JavascriptInterface
        fun post(text: String) {
            val m = try { JSONObject(text) } catch (e: Exception) { return }
            when (m.optString("t")) {
                "ready" -> js(JSONObject().put("t", "link").put("state", linkState).put("name", linkName))
                "media" -> link?.sendJson(text)
                "devices" -> js(JSONObject().put("t", "devices").put("list", pairedDevices()))
                "connect" -> {
                    prefs.edit().putString("phoneAddr", m.optString("addr")).apply()
                    runOnUiThread { if (running) restartClient() }
                }
                "exit" -> runOnUiThread { finish() }
            }
        }
    }

    // ---------------- network: everything goes over the link ----------------

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            if (url.host == APP_HOST) return asset(url.path?.trimStart('/') ?: "")
            if (url.scheme == "blob" || url.scheme == "data") return null
            val text = url.toString()
            if (request.method != "GET" || !Fetcher.allowed(text)) return answer(403, "text/plain", ByteArrayInputStream(ByteArray(0)))

            val cacheable = url.host == "tiles.openfreemap.org"
            val file = File(cacheDir2, sha(text))
            val isTile = text.endsWith(".pbf") || text.endsWith(".png") || text.endsWith(".jpg")
            if (cacheable && file.exists() && (isTile || System.currentTimeMillis() - file.lastModified() < STALE_MS)) {
                readCache(file)?.let { return it }
            }
            val live = link?.takeIf { it.open }?.fetch(text, 30_000)
                ?: try { Fetcher.fetch(text) } catch (e: Exception) { null } // only works if this phone has its own internet
            if (live != null && live.status == 200) {
                if (cacheable) writeCache(file, live)
                return toResponse(live)
            }
            if (cacheable && file.exists()) readCache(file)?.let { return it }
            return if (live != null) toResponse(live) else answer(504, "text/plain", ByteArrayInputStream(ByteArray(0)))
        }
    }

    private fun asset(path: String): WebResourceResponse {
        val mime = when (path.substringAfterLast('.')) {
            "html" -> "text/html"; "js" -> "text/javascript"; "css" -> "text/css"; "woff2" -> "font/woff2"
            else -> "application/octet-stream"
        }
        return try { answer(200, mime, assets.open(path)) } catch (e: Exception) { answer(404, "text/plain", ByteArrayInputStream(ByteArray(0))) }
    }

    private fun answer(status: Int, ctype: String, body: InputStream): WebResourceResponse {
        val mime = ctype.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
        val textual = mime.startsWith("text/") || mime.contains("json") || mime.contains("javascript")
        val reason = when (status) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; 504 -> "Gateway Timeout"; else -> "Status" }
        val safe = if (status in 300..399) 502 else status
        return WebResourceResponse(mime, if (textual) "utf-8" else null, safe, reason, mapOf("Access-Control-Allow-Origin" to "*"), body)
    }

    private fun toResponse(r: HttpResp): WebResourceResponse {
        val raw = ByteArrayInputStream(r.body)
        val body: InputStream = if (r.gzip && r.body.isNotEmpty()) try { GZIPInputStream(raw) } catch (e: Exception) { ByteArrayInputStream(ByteArray(0)) } else raw
        return answer(r.status, r.ctype, body)
    }

    private fun sha(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Cache file: one header line "gzip-flag<TAB>content-type", then the body bytes. */
    private fun writeCache(file: File, r: HttpResp) {
        try {
            val tmp = File(file.path + ".tmp")
            tmp.outputStream().use {
                it.write("${if (r.gzip) 1 else 0}\t${r.ctype.replace('\n', ' ')}\n".toByteArray())
                it.write(r.body)
            }
            tmp.renameTo(file)
        } catch (e: Exception) {
        }
    }

    private fun readCache(file: File): WebResourceResponse? = try {
        val bytes = file.readBytes()
        val nl = bytes.indexOf('\n'.code.toByte())
        val head = String(bytes, 0, nl).split('\t')
        toResponse(HttpResp(200, head[0] == "1", head[1], bytes.copyOfRange(nl + 1, bytes.size)))
    } catch (e: Exception) {
        null
    }
}
