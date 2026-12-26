package com.noop.ble

import android.bluetooth.BluetoothGatt
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One direct dial per process, not one live GATT. WHOOP's passive autoConnect only registers
 * an OS request: waiting for a passive advertisement would prevent unrelated devices from dialing. */
class GattConnectQueue {
    private val handler = Handler(Looper.getMainLooper())
    private val _states = MutableStateFlow<Map<Any, DialState>>(emptyMap())
    internal val states = _states.asStateFlow()
    private val attempts = SerialConnectAttempts<BluetoothGatt>(linkBudget = 6, publish = { _states.value = it }) { expire ->
        val task = Runnable { expire() }
        handler.postDelayed(task, 15_000L)
        val cancel: () -> Unit = { handler.removeCallbacks(task) }
        cancel
    }

    private fun dispatch(task: () -> Unit) {
        if (Looper.myLooper() == handler.looper) task() else handler.post { task() }
    }

    internal fun submit(
        owner: Any,
        passive: Boolean = false,
        timeoutOnlyWithWaiter: Boolean = false,
        abort: (BluetoothGatt) -> Unit,
        start: () -> BluetoothGatt?,
    ) = dispatch {
        attempts.submit(owner, passive, timeoutOnlyWithWaiter,
            abort = { link -> guarded { abort(link) } }, start = { guarded(start) })
    }

    private fun <T> guarded(block: () -> T): T? = try { block() } catch (e: Exception) {
        Log.w("GattConnectQueue", "BLE attempt failed (${e.javaClass.simpleName})")
        null
    }

    // Do not run the next driver's connect from inside this driver's teardown/callback.
    internal fun complete(owner: Any, link: BluetoothGatt) {
        handler.post { attempts.complete(owner, link) }
    }

    internal fun connected(owner: Any, link: BluetoothGatt) {
        handler.post { attempts.connected(owner, link) }
    }

    internal fun cancelQueued(owner: Any) = dispatch { attempts.cancelQueued(owner) }
}

internal enum class DialState(val label: String) {
    QUEUED("Waiting for another Bluetooth connection attempt"),
    AT_CAPACITY("Waiting for a Bluetooth connection slot"),
    CONNECTING("Connecting…"),
    PASSIVE("Waiting for the device to appear"),
}

/** Main-thread state machine with no Android dependencies; owner and handle compare by identity. */
internal class SerialConnectAttempts<T : Any>(
    private val linkBudget: Int = Int.MAX_VALUE,
    private val publish: (Map<Any, DialState>) -> Unit = {},
    private val schedule: (() -> Unit) -> (() -> Unit),
) {
    private data class Request<T>(val owner: Any, val passive: Boolean, val timeoutOnlyWithWaiter: Boolean,
        val abort: (T) -> Unit, val start: () -> T?)
    private data class Active<T>(val request: Request<T>, val handle: T,
        var cancelTimer: (() -> Unit)? = null, var retiring: Boolean = false)
    private val pending = mutableListOf<Request<T>>()
    private var active: Active<T>? = null
    // Android has no public query for remaining GATT client slots. Reserve at most six of our own
    // (including passive requests); other apps/controllers can impose a smaller effective limit.
    private data class Reservation<T>(val handle: T, val passive: Boolean, val connected: Boolean = false)
    private val reserved = mutableMapOf<Any, Reservation<T>>()

    private fun report() {
        val states = mutableMapOf<Any, DialState>()
        reserved.forEach { (owner, link) -> if (link.passive && !link.connected) states[owner] = DialState.PASSIVE }
        active?.let { states[it.request.owner] = DialState.CONNECTING }
        pending.forEach { states[it.owner] = if (reserved.size >= linkBudget && it.owner !in reserved)
            DialState.AT_CAPACITY else DialState.QUEUED }
        publish(states)
    }

    fun submit(owner: Any, passive: Boolean = false, timeoutOnlyWithWaiter: Boolean = false,
        abort: (T) -> Unit, start: () -> T?) {
        val current = active
        if (current?.request?.owner === owner && !current.retiring) return
        val request = Request(owner, passive, timeoutOnlyWithWaiter, abort, start)
        val existing = pending.indexOfFirst { it.owner === owner }
        if (existing >= 0) pending[existing] = request else pending.add(request)
        pump()
    }

    fun cancelQueued(owner: Any) {
        pending.removeAll { it.owner === owner }
        report()
        val current = active ?: return
        if (current.request.owner === owner) current.retiring = true
        if (pending.isEmpty() && current.request.timeoutOnlyWithWaiter) {
            current.cancelTimer?.invoke()
            current.cancelTimer = null
        }
    }

    fun complete(owner: Any, handle: T) {
        if (reserved[owner]?.handle === handle) reserved.remove(owner)
        finishAttempt(owner, handle)
    }

    fun connected(owner: Any, handle: T) {
        val link = reserved[owner]
        if (link?.handle === handle) reserved[owner] = link.copy(connected = true)
        finishAttempt(owner, handle)
    }

    private fun finishAttempt(owner: Any, handle: T) {
        val current = active
        if (current != null && current.request.owner === owner && current.handle === handle) {
            current.cancelTimer?.invoke()
            active = null
        }
        pump()
    }

    private fun pump() {
        while (active == null && pending.isNotEmpty()) {
            val index = pending.indexOfFirst { reserved.size < linkBudget || it.owner in reserved }
            if (index == -1) break
            val request = pending.removeAt(index)
            // The sources replace/close their previous handle for this owner inside start().
            reserved.remove(request.owner)
            val handle = request.start() ?: continue
            reserved[request.owner] = Reservation(handle, request.passive)
            if (!request.passive) active = Active(request, handle)
        }
        report()
        val current = active ?: return
        if (current.cancelTimer == null && (!current.request.timeoutOnlyWithWaiter || pending.isNotEmpty())) {
            current.cancelTimer = schedule {
                if (active === current) {
                    try { current.request.abort(current.handle) }
                    finally { complete(current.request.owner, current.handle) }
                }
            }
        }
    }
}
