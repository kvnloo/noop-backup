package com.noop.sessionhub

import com.noop.ble.DeviceObservation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal fun hubIngestUrl(address: String): HttpUrl? {
    val url = address.trim().toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null ||
        url.encodedPath !in listOf("/", "/ingest", "/ingest/")) return null
    if (!url.isHttps && !isLocalLiteral(url.host)) return null
    return url.newBuilder().encodedPath("/ingest").build()
}

// No DNS names (even localhost/.local) or redirects on cleartext; a public DNS response must not
// turn a local-looking address into a public bearer-token destination. Tailscale requires HTTPS.
private fun isLocalLiteral(host: String): Boolean {
    if (host == "::1") return true
    val parts = host.split('.').map { it.toIntOrNull() ?: return false }
    if (parts.size != 4 || parts.any { it !in 0..255 } || parts.joinToString(".") != host) return false
    return when (parts[0]) {
        10, 127 -> true
        172 -> parts[1] in 16..31
        192 -> parts[1] == 168
        169 -> parts[1] == 254
        else -> false
    }
}

internal fun validHubToken(token: String): Boolean =
    token.length in 1..4096 && token.all { it in '!'..'~' }

internal fun DeviceObservation.ndjson(): String = JSONObject().apply {
    put("v", 1)
    put("device", device.id)
    put("name", device.name)
    put("kind", sample.kind)
    put("t", sample.t)
    put("values", JSONArray(sample.values))
    put("rate", sample.rate ?: JSONObject.NULL)
    put("unit", sample.unit)
    put("quality", sample.quality ?: JSONObject.NULL)
    sample.channel?.let { put("channel", it) }
}.toString()

internal enum class HubPhase { OFF, WAITING_FOR_SERVICE, WAITING_FOR_SAMPLES, SENDING, LIVE, RETRYING, STORAGE_ERROR, SENDER_ERROR }
internal data class HubDeviceStatus(val delivered: Long = 0, val dropped: Long = 0, val kinds: Set<String> = emptySet())
internal data class HubStatus(
    val phase: HubPhase = HubPhase.OFF,
    val dropped: Long = 0,
    val devices: Map<String, HubDeviceStatus> = emptyMap(),
    val responseCode: Int? = null,
)

internal fun hubHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .callTimeout(5, TimeUnit.SECONDS)
    .build()

/** Memory-only queue. The lock never encloses I/O or serialization. On failure, old in-flight
 * observations go behind neither newer data nor the bound: the oldest readings are evicted first. */
internal class SessionHubStream(
    private val url: HttpUrl,
    private val token: String,
    private val http: OkHttpClient = hubHttpClient(),
    private val capacity: Int = 4096,
    private val batchLimit: Int = 512,
    private val batchMs: Long = 200,
    private val initialRetryMs: Long = 500,
) {
    private val lock = Any()
    private val queue = ArrayDeque<DeviceObservation>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var closed = false
    private var dropped = 0L
    private val stats = mutableMapOf<String, HubDeviceStatus>()
    private val _status = MutableStateFlow(HubStatus(HubPhase.WAITING_FOR_SAMPLES))
    val status = _status.asStateFlow()

    init { require(capacity > 0 && batchLimit > 0) }

    fun offer(event: DeviceObservation) {
        val sample = event.sample
        if (sample.kind.isBlank() || sample.values.isEmpty() || sample.values.size > 1024 ||
            sample.values.any { !it.isFinite() } || sample.rate?.let { !it.isFinite() || it <= 0 } == true ||
            sample.quality?.let { it !in 0.0..1.0 } == true) return
        synchronized(lock) {
            if (closed) return
            if (queue.size == capacity) drop(queue.removeFirst())
            queue.addLast(event)
        }
        wake.trySend(Unit)
    }

    private fun drop(event: DeviceObservation) {
        dropped++
        val id = event.device.id
        val old = stats[id] ?: HubDeviceStatus()
        stats[id] = old.copy(dropped = old.dropped + 1)
    }

    private fun publish(phase: HubPhase, code: Int? = null) {
        _status.value = HubStatus(phase, dropped, stats.toMap(), code)
    }

    fun close() {
        synchronized(lock) { closed = true; queue.clear() }
        wake.close()
    }

    suspend fun run() {
        var retryMs = initialRetryMs
        while (true) {
            currentCoroutineContext().ensureActive()
            if (synchronized(lock) { queue.isEmpty() }) {
                if (wake.receiveCatching().isClosed) return
            }
            delay(batchMs)
            val batch = synchronized(lock) {
                List(minOf(queue.size, batchLimit)) { queue.removeFirst() }.also {
                    if (it.isNotEmpty() && _status.value.phase == HubPhase.WAITING_FOR_SAMPLES) publish(HubPhase.SENDING)
                }
            }
            if (batch.isEmpty()) continue
            val code = post(batch)
            if (code == 204) {
                retryMs = initialRetryMs
                synchronized(lock) {
                    for (event in batch) {
                        val id = event.device.id
                        val old = stats[id] ?: HubDeviceStatus()
                        stats[id] = old.copy(delivered = old.delivered + 1, kinds = old.kinds + event.sample.kind)
                    }
                    publish(HubPhase.LIVE)
                }
            } else {
                synchronized(lock) {
                    if (!closed) for (i in batch.indices.reversed()) queue.addFirst(batch[i])
                    while (queue.size > capacity) drop(queue.removeFirst())
                    publish(HubPhase.RETRYING, code)
                }
                delay(retryMs)
                retryMs = (retryMs * 2).coerceAtMost(30_000L)
            }
        }
    }

    private suspend fun post(batch: List<DeviceObservation>): Int? {
        val body = batch.joinToString(separator = "\n", postfix = "\n") { it.ndjson() }
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/x-ndjson".toMediaType())).build()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resume(null) }
                override fun onResponse(call: Call, response: Response) {
                    response.use { continuation.resume(it.code) }
                }
            })
        }
    }
}
