package com.noop.sessionhub

import com.noop.ble.LiveDevice
import com.noop.ble.LiveHrSource
import com.noop.ble.LiveSample
import com.noop.ble.LiveSampleBus
import com.noop.ble.LiveSampleOutlet
import com.noop.ble.MuseLiveSamples
import com.noop.ble.MuseProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SessionHubStreamTest {
    private class FakeSource : LiveHrSource {
        override val liveSamples = LiveSampleOutlet()
        override fun scan() = Unit
        override fun connect(address: String) = Unit
        override fun stop() = Unit
    }

    private data class Received(val method: String, val path: String, val auth: String?, val mime: String?, val body: String)
    private class FakeHub : AutoCloseable {
        val code = AtomicInteger(204)
        val redirects = AtomicInteger()
        private val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != "/ingest") {
                        redirects.incrementAndGet()
                        return MockResponse().setResponseCode(404)
                    }
                    val status = code.get()
                    return MockResponse().setResponseCode(status).apply {
                        if (status == 307) addHeader("Location", "/unsafe")
                    }
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        val url = hubIngestUrl("http://127.0.0.1:${server.port}")!!
        fun next(): Received {
            val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "fake hub received no request" }
            return Received(request.method.orEmpty(), request.path.orEmpty(), request.getHeader("Authorization"),
                request.getHeader("Content-Type"), request.body.readUtf8())
        }
        fun hasPendingRequest() = server.takeRequest(0, TimeUnit.SECONDS) != null
        override fun close() = server.close()
    }

    @Test fun `one listener batches two straps, four raw EEG channels and an unknown sensor`() = runBlocking {
        FakeHub().use { hub ->
            val bus = LiveSampleBus()
            val a = FakeSource()
            val b = FakeSource()
            val muse = FakeSource()
            val unknown = FakeSource()
            val bindings = listOf(a to LiveDevice("strap-a", "Strap A"), b to LiveDevice("strap-b", "Strap B"),
                muse to LiveDevice("eeg-1", "Headband"), unknown to LiveDevice("new-type", "Future sensor"))
                .map { (source, id) -> bus.attach(source.liveSamples, id) }
            // Emitting before consent, or from a detached source, never reaches the destination.
            a.liveSamples.heart(100, t = 1)
            val sender = SessionHubStream(hub.url, "fixture-token")
            bus.sink = sender::offer
            val at = 1770000000000L
            a.liveSamples.heart(72, listOf(824, 833), at)
            b.liveSamples.heart(104, listOf(576), at)
            val eeg = MuseProtocol.decodeEeg(ByteArray(20))!!
            for (ch in MuseLiveSamples.electrodeNames) muse.liveSamples.emit { MuseLiveSamples.eeg(eeg, ch, at) }
            unknown.liveSamples.emit { LiveSample("oxygen_flux", at, listOf(2.5), "count", quality = 0.9) }
            bindings.last().close()
            unknown.liveSamples.point("must-not-leak", 1, "count", at)
            val job = launch(Dispatchers.IO) { sender.run() }
            try {
                val request = hub.next()
                assertEquals("POST", request.method)
                assertEquals("/ingest", request.path)
                assertEquals("Bearer fixture-token", request.auth)
                assertTrue(request.mime.orEmpty().startsWith("application/x-ndjson"))
                assertTrue(request.body.endsWith("\n"))
                val rows = request.body.trimEnd().lines().map(::JSONObject)
                assertEquals(9, rows.size)
                assertTrue(rows.all { it.getInt("v") == 1 })
                val rr = rows.filter { it.getString("kind") == "rr" }
                assertEquals(listOf("strap-a", "strap-b"), rr.map { it.getString("device") })
                assertTrue(rr.all { it.getString("unit") == "ms" && it.getLong("t") == at && it.isNull("rate") })
                assertEquals(824, rr[0].getJSONArray("values").getInt(0))
                val raw = rows.filter { it.getString("kind") == "eeg" }
                assertEquals(MuseLiveSamples.electrodeNames, raw.map { it.getString("channel") })
                assertTrue(raw.all { it.getString("unit") == "µV" && it.getDouble("rate") == 256.0 &&
                    it.getJSONArray("values").length() == 12 && it.getJSONArray("values").getDouble(0) == -1000.0 })
                assertEquals(0.9, rows.last().getDouble("quality"), 0.0)
                assertEquals("Future sensor", rows.last().getString("name"))
                assertEquals("oxygen_flux", rows.last().getString("kind"))
                val status = withTimeout(5000) { sender.status.first { it.phase == HubPhase.LIVE } }
                assertEquals(setOf("strap-a", "strap-b", "eeg-1", "new-type"), status.devices.keys)
            } finally {
                job.cancelAndJoin()
                sender.close()
            }
        }
    }

    @Test fun `outage drops oldest, preserves recent mixed readings and retries without following redirects`() = runBlocking {
        FakeHub().use { hub ->
            hub.code.set(307)
            val sender = SessionHubStream(hub.url, "fixture-token", capacity = 3, batchLimit = 3,
                batchMs = 5, initialRetryMs = 500)
            val bus = LiveSampleBus().apply { sink = sender::offer }
            val a = FakeSource()
            val b = FakeSource()
            bus.attach(a.liveSamples, LiveDevice("a", "A"))
            bus.attach(b.liveSamples, LiveDevice("b", "B"))
            a.liveSamples.point("hr", 60, "bpm", 1)
            val job = launch(Dispatchers.IO) { sender.run() }
            try {
                val failure = withTimeout(5000) { sender.status.first { it.phase == HubPhase.RETRYING } }
                assertEquals(307, failure.responseCode)
                for (i in 2..6) (if (i % 2 == 0) a else b).liveSamples.point("hr", 60 + i, "bpm", i.toLong())
                hub.code.set(204)
                val status = withTimeout(5000) { sender.status.first { it.phase == HubPhase.LIVE } }
                assertEquals(3L, status.dropped)
                assertEquals(2L, status.devices.getValue("a").dropped)
                assertEquals(1L, status.devices.getValue("b").dropped)
                assertEquals(0, hub.redirects.get())
                assertEquals(1L, JSONObject(hub.next().body).getLong("t"))
                assertEquals(listOf(4L, 5L, 6L), hub.next().body.trimEnd().lines().map { JSONObject(it).getLong("t") })
                sender.close()
                b.liveSamples.point("hr", 75, "bpm", 7)
                delay(20)
                assertFalse(hub.hasPendingRequest())
            } finally {
                job.cancelAndJoin()
                sender.close()
            }
        }
    }

    @Test fun `endpoint validates local IPs and refuses public cleartext, redirects and URL secrets`() {
        assertEquals("https://studio.tailnet.ts.net/ingest", hubIngestUrl("https://studio.tailnet.ts.net")?.toString())
        assertNotNull(hubIngestUrl("http://192.168.1.1:8877/ingest"))
        assertNotNull(hubIngestUrl("http://[::1]:8877"))
        for (bad in listOf("http://studio.local", "http://100.64.0.22", "http://1.1.1.1", "http://172.32.0.1",
            "https://hi:secret@studio.tailnet.ts.net", "https://studio.tailnet.ts.net/?token=secret", "https://a.example/other")) {
            assertNull(bad, hubIngestUrl(bad))
        }
        assertFalse(validHubToken("bad\ntoken"))
    }

    @Test fun `classic Muse motion decodes signed interleaved axes and rejects a truncated packet`() {
        val packet = ByteArray(20).apply { this[2] = 0x40; this[4] = 0xc0.toByte(); this[8] = 0x20 }
        val motion = MuseLiveSamples.motion(packet, "accel", 1000)
        assertEquals(listOf("x", "y", "z"), motion.map { it.channel })
        assertEquals(listOf(1.0, 0.5, 0.0), motion[0].values)
        assertEquals(listOf(-1.0, 0.0, 0.0), motion[1].values)
        assertEquals(52.0, motion[0].rate!!, 0.0)
        assertTrue(MuseLiveSamples.motion(packet.copyOf(19), "gyro", 1000).isEmpty())
    }
}
