package com.blufox.vpn

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Public VPN Gate entries are community-operated; metadata is not an uptime or safety guarantee. */
data class VpnGateServer(
    val hostName: String,
    val ip: String,
    val country: String,
    val countryCode: String,
    val pingMs: Long,
    val speedBps: Long,
    val sessions: Int,
    val configBase64: String
) {
    val displayName: String get() = "$country • $ip"
    val speedLabel: String get() = when {
        speedBps >= 1_000_000_000 -> String.format(Locale.US, "%.2f Gbps", speedBps / 1_000_000_000.0)
        speedBps >= 1_000_000 -> String.format(Locale.US, "%.1f Mbps", speedBps / 1_000_000.0)
        speedBps >= 1_000 -> String.format(Locale.US, "%.0f Kbps", speedBps / 1_000.0)
        else -> "نامشخص"
    }
}

object VpnGateRepository {
    private const val API = "https://www.vpngate.net/api/iphone/"
    private const val MAX_ROWS_TO_PARSE = 250
    private const val DEFAULT_LIMIT = 40

    /** Fetches a bounded, best-effort snapshot from VPN Gate. Results can be stale or unreachable. */
    suspend fun fetchServers(limit: Int = DEFAULT_LIMIT): List<VpnGateServer> = withContext(Dispatchers.IO) {
        require(limit in 1..MAX_ROWS_TO_PARSE) { "تعداد سرورها باید بین ۱ تا $MAX_ROWS_TO_PARSE باشد." }
        val connection = (URL(API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 18_000
            useCaches = false
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "BluFoxVPN/0.3 Android")
            setRequestProperty("Accept", "text/csv,*/*")
        }
        try {
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("دریافت فهرست سرورها ناموفق بود (HTTP $status).")
            val rows = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val result = mutableListOf<VpnGateServer>()
                var line = reader.readLine()
                while (line != null && result.size < MAX_ROWS_TO_PARSE) {
                    if (line.isNotBlank() && !line.startsWith("*") && !line.startsWith("#")) {
                        val cells = parseCsvLine(line)
                        if (cells.size >= 15) {
                            val encoded = cells[14].trim()
                            val ip = cells[1].trim()
                            val country = cells[5].trim()
                            val code = cells[6].trim()
                            val ping = cells[3].toLongOrNull() ?: Long.MAX_VALUE
                            val speed = cells[4].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                            val sessions = cells[7].toIntOrNull()?.coerceAtLeast(0) ?: 0
                            if (isIpv4Address(ip) && country.isNotBlank() && encoded.isNotBlank()) {
                                result.add(
                                    VpnGateServer(
                                        hostName = cells[0].trim(),
                                        ip = ip,
                                        country = country,
                                        countryCode = code,
                                        pingMs = ping,
                                        speedBps = speed,
                                        sessions = sessions,
                                        configBase64 = encoded
                                    )
                                )
                            }
                        }
                    }
                    line = reader.readLine()
                }
                result
            }
            rows.distinctBy { it.ip }
                .sortedWith(compareBy<VpnGateServer> { it.pingMs }.thenByDescending { it.speedBps })
                .take(limit)
        } finally {
            connection.disconnect()
        }
    }

    private fun isIpv4Address(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.all(Char::isDigit) && part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private fun parseCsvLine(line: String): List<String> {
        val values = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var index = 0
        while (index < line.length) {
            val char = line[index]
            when {
                char == '"' && quoted && index + 1 < line.length && line[index + 1] == '"' -> {
                    cell.append('"')
                    index++
                }
                char == '"' -> quoted = !quoted
                char == ',' && !quoted -> {
                    values.add(cell.toString())
                    cell.setLength(0)
                }
                else -> cell.append(char)
            }
            index++
        }
        values.add(cell.toString())
        return values
    }

    fun decodeConfig(encoded: String): String {
        val normalized = encoded.trim().replace("\\s".toRegex(), "")
        val bytes = try {
            Base64.decode(normalized, Base64.DEFAULT)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("فایل تنظیمات سرور خراب یا ناقص است.")
        }
        return bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }
}
