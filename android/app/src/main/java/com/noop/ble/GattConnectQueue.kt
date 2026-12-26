package com.noop.ble

import android.bluetooth.BluetoothGatt
import android.os.Handler
import android.os.Looper
import android.util.Log

/** One direct dial per process, not one live GATT. WHOOP's passive autoConnect only registers
 * an OS request: waiting for a passive advertisement would prevent unrelated devices from dialing. */
class GattConnectQueue {
    private val handler = Handler(Looper.getMainLooper())
    private val attempts = SerialConnectAttempts<BluetoothGatt> { expire ->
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

    internal fun cancelQueued(owner: Any) = dispatch { attempts.cancelQueued(owner) }
}

/** Main-thread state machine with no Android dependencies; owner and handle compare by identity. */
internal class SerialConnectAttempts<T : Any>(private val schedule: (() -> Unit) -> (() -> Unit)) {
    private data class Request<T>(val owner: Any, val passive: Boolean, val timeoutOnlyWithWaiter: Boolean,
        val abort: (T) -> Unit, val start: () -> T?)
    private data class Active<T>(val request: Request<T>, val handle: T,
        var cancelTimer: (() -> Unit)? = null, var retiring: Boolean = false)
    private val pending = mutableListOf<Request<T>>()
    private var active: Active<T>? = null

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
        val current = active ?: return
        if (current.request.owner === owner) current.retiring = true
        if (pending.isEmpty() && current.request.timeoutOnlyWithWaiter) {
            current.cancelTimer?.invoke()
            current.cancelTimer = null
        }
    }

    fun complete(owner: Any, handle: T) {
        val current = active ?: return
        if (current.request.owner !== owner || current.handle !== handle) return
        current.cancelTimer?.invoke()
        active = null
        pump()
    }

    private fun pump() {
        while (active == null && pending.isNotEmpty()) {
            val request = pending.removeAt(0)
            val handle = request.start() ?: continue
            if (!request.passive) active = Active(request, handle)
        }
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
