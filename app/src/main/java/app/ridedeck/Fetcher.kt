package app.ridedeck

import java.net.HttpURLConnection
import java.net.URL

/** Fetches map, routing and search data from the internet. Only the services the app uses are allowed. */
object Fetcher {
    val HOSTS = setOf("tiles.openfreemap.org", "valhalla1.openstreetmap.de", "photon.komoot.io")

    fun allowed(url: String): Boolean = try {
        val u = URL(url)
        u.protocol == "https" && u.host in HOSTS
    } catch (e: Exception) {
        false
    }

    fun fetch(url: String): HttpResp {
        if (!allowed(url)) return HttpResp(403, false, "text/plain", ByteArray(0))
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            c.setRequestProperty("Accept-Encoding", "gzip")
            c.setRequestProperty("User-Agent", "RideDeck/0.1 (personal motorcycle display)")
            val status = c.responseCode
            val stream = if (status >= 400) c.errorStream else c.inputStream
            val body = stream?.use { it.readBytes() } ?: ByteArray(0)
            return HttpResp(status, c.contentEncoding.equals("gzip", ignoreCase = true), c.contentType ?: "application/octet-stream", body)
        } finally {
            c.disconnect()
        }
    }
}
