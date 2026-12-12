package com.spop.poverlay.studio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL

data class MacTelemetry(
    val macConnected: Boolean = false,
    val hrConnected: Boolean = false,
    val hrBpm: Int = 0,
    val dfaAlpha1: Double? = null,
    val pwHrDecouplingPct: Double? = null,
    val recording: Boolean = false,
    val elapsedSec: Int = 0,
    val rrCount: Int = 0,
    val strapName: String = ""
)

/**
 * Polls StudioCardioLab.app running on the Mac mini over the wired USB-C gnirehtet tunnel
 * (10.0.2.2:18765 -> Mac 127.0.0.1:18765) for live ECG HR, DFA alpha-1, and Pw:Hr telemetry.
 */
class MacTelemetryClient(
    private val scope: CoroutineScope,
    private val baseUrl: String = "http://10.0.2.2:18765"
) {
    private val _telemetry = MutableStateFlow(MacTelemetry())
    val telemetry: StateFlow<MacTelemetry> = _telemetry.asStateFlow()

    private var pollJob: Job? = null

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val next = fetchStatus()
                _telemetry.value = next
                delay(1000L)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    fun postWorkoutTag(mode: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val conn = (URL("$baseUrl/workout").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 800
                    readTimeout = 800
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val payload = JSONObject().put("mode", mode).toString()
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode // trigger request
                conn.disconnect()
            } catch (e: Exception) {
                Timber.d("MacTelemetryClient postWorkoutTag failed: ${e.message}")
            }
        }
    }

    private fun fetchStatus(): MacTelemetry {
        return try {
            val conn = (URL("$baseUrl/status").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 800
                readTimeout = 800
            }
            try {
                if (conn.responseCode !in 200..299) return MacTelemetry(macConnected = false)
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                parseStatusJson(body)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            MacTelemetry(macConnected = false)
        }
    }

    companion object {
        internal fun parseStatusJson(body: String): MacTelemetry {
            val j = JSONObject(body)
            val dfa = if (j.isNull("latestDfaAlpha1")) null else j.optDouble("latestDfaAlpha1").takeIf { !it.isNaN() }
            val decoup = if (j.isNull("pwHrDecouplingPct")) null else j.optDouble("pwHrDecouplingPct").takeIf { !it.isNaN() }
            return MacTelemetry(
                macConnected = true,
                hrConnected = j.optBoolean("hrConnected", false),
                hrBpm = j.optInt("hrBpm", 0),
                dfaAlpha1 = dfa,
                pwHrDecouplingPct = decoup,
                recording = j.optBoolean("recording", false),
                elapsedSec = j.optInt("elapsedSec", 0),
                rrCount = j.optInt("rrCount", 0),
                strapName = j.optString("strapName", "")
            )
        }
    }
}
