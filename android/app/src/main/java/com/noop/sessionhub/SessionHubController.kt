package com.noop.sessionhub

import android.content.Context
import com.noop.ble.LiveSampleBus
import com.noop.data.SecurePrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class HubSettings(val address: String = "", val hasToken: Boolean = false, val enabled: Boolean = false)
internal enum class HubSave { OK, ADDRESS, TOKEN, STORAGE }

/** Stores the opt-in and credentials together, in the app's existing encrypted preferences. Only the
 * foreground service owns a sender. Opening Settings or pairing alone cannot start network traffic. */
internal class SessionHubController(private val context: Context, private val bus: LiveSampleBus) {
    private val prefs get() = SecurePrefs.of(context, "noop_session_hub_secure")
    private class Config(val address: String = "", val token: String = "", val enabled: Boolean = false)
    private val config = MutableStateFlow(Config())
    private val lock = Mutex()
    private val service = Mutex()
    private var loaded = false
    private val _settings = MutableStateFlow(HubSettings())
    val settings = _settings.asStateFlow()
    private val _status = MutableStateFlow(HubStatus())
    val status = _status.asStateFlow()
    @Volatile private var serving = false

    private fun update(value: Config) {
        config.value = value
        _settings.value = HubSettings(value.address, value.token.isNotEmpty(), value.enabled)
        if (!serving) _status.value = HubStatus(if (value.enabled) HubPhase.WAITING_FOR_SERVICE else HubPhase.OFF)
    }

    private fun loadLocked() {
        if (loaded) return
        val store = prefs
        val url = hubIngestUrl(store.getString("address", "").orEmpty())
        val token = store.getString("token", "").orEmpty().takeIf(::validHubToken).orEmpty()
        update(Config(url?.toString().orEmpty(), token, url != null && token.isNotEmpty() && store.getBoolean("enabled", false)))
        loaded = true
    }

    suspend fun load(): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching { loadLocked() }.onFailure { _status.value = HubStatus(HubPhase.STORAGE_ERROR) }.isSuccess
        }
    }

    suspend fun start(address: String, input: String): HubSave = withContext(Dispatchers.IO) {
        val url = hubIngestUrl(address)?.toString() ?: return@withContext HubSave.ADDRESS
        lock.withLock {
            runCatching {
                loadLocked()
                val old = config.value
                // A credential saved for one endpoint must never silently go to a new one.
                val token = input.ifEmpty { if (old.address == url) old.token else "" }
                if (!validHubToken(token)) return@withLock HubSave.TOKEN
                check(prefs.edit().putString("address", url).putString("token", token).putBoolean("enabled", true).commit())
                update(Config(url, token, true))
                HubSave.OK
            }.getOrDefault(HubSave.STORAGE)
        }
    }

    suspend fun stop(): HubSave = withContext(Dispatchers.IO) {
        lock.withLock {
            val old = config.value
            update(Config(old.address, old.token, false))
            if (runCatching { prefs.edit().putBoolean("enabled", false).commit() }.getOrDefault(false)) HubSave.OK
            else HubSave.STORAGE
        }
    }

    suspend fun runForeground(): Unit = service.withLock {
        serving = true
        try {
            if (!load()) return@withLock
            config.collectLatest { value ->
                if (!value.enabled) {
                    _status.value = HubStatus()
                    return@collectLatest
                }
                val url = hubIngestUrl(value.address) ?: return@collectLatest
                val sender = SessionHubStream(url, value.token)
                bus.sink = sender::offer
                try {
                    coroutineScope {
                        launch { sender.status.collect { _status.value = it } }
                        sender.run()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // No endpoint, headers, payload, or exception message can reach logs.
                    _status.value = HubStatus(HubPhase.SENDER_ERROR)
                } finally {
                    bus.sink = null
                    sender.close()
                }
            }
        } finally {
            serving = false
            if (_status.value.phase != HubPhase.STORAGE_ERROR) {
                _status.value = HubStatus(if (config.value.enabled) HubPhase.WAITING_FOR_SERVICE else HubPhase.OFF)
            }
        }
    }
}
