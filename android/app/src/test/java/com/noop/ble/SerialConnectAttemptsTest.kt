package com.noop.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SerialConnectAttemptsTest {
    private class Harness {
        var timer: (() -> Unit)? = null
        val events = mutableListOf<String>()
        val queue = SerialConnectAttempts<Any> { expire ->
            timer = expire
            val cancel: () -> Unit = { timer = null }
            cancel
        }

        fun dial(label: String, owner: Any, link: Any?, passive: Boolean = false,
            timeoutOnlyWithWaiter: Boolean = false) {
            queue.submit(owner, passive, timeoutOnlyWithWaiter, abort = { events += "abort:$label" }) {
                events += "dial:$label"
                link
            }
        }
    }

    @Test fun onlyOneDirectAttemptRunsUntilItsOwnLinkCompletes() {
        val h = Harness()
        val whoop = Any(); val ring = Any(); val muse = Any()
        val whoopGatt = Any(); val ringGatt = Any()
        h.dial("whoop", whoop, whoopGatt)
        h.dial("ring", ring, ringGatt)
        h.dial("muse", muse, Any())
        h.queue.complete(whoop, Any())
        assertEquals(listOf("dial:whoop"), h.events)
        h.queue.complete(whoop, whoopGatt)
        h.queue.complete(whoop, whoopGatt) // a late callback cannot release the ring's slot
        assertEquals(listOf("dial:whoop", "dial:ring"), h.events)
        h.queue.complete(ring, ringGatt)
        assertEquals(listOf("dial:whoop", "dial:ring", "dial:muse"), h.events)
    }

    @Test fun expirationClosesBeforeStartingTheNextDeviceAndNullStartDoesNotBlock() {
        val h = Harness()
        h.dial("ring", Any(), Any())
        h.dial("missing-muse", Any(), null)
        h.dial("whoop", Any(), Any())
        h.timer!!.invoke()
        assertEquals(listOf("dial:ring", "abort:ring", "dial:missing-muse", "dial:whoop"), h.events)
    }

    @Test fun passiveWhoopRegistrationAndCancelDoNotBlockOtherDials() {
        val h = Harness()
        val owner = Any(); val link = Any(); val archived = Any()
        h.dial("ring", owner, link)
        h.dial("archived", archived, Any())
        h.dial("passive-whoop", Any(), Any(), passive = true)
        h.dial("muse", Any(), Any())
        h.queue.cancelQueued(archived)
        h.queue.complete(owner, link)
        assertEquals(listOf("dial:ring", "dial:passive-whoop", "dial:muse"), h.events)
    }

    @Test fun retargetAfterDisconnectWaitsForPreviousHandleToClose() {
        val h = Harness()
        val whoop = Any(); val old = Any()
        h.dial("old-whoop", whoop, old, timeoutOnlyWithWaiter = true)
        h.queue.cancelQueued(whoop)
        h.dial("new-whoop", whoop, Any(), timeoutOnlyWithWaiter = true)
        assertEquals(listOf("dial:old-whoop"), h.events)
        h.queue.complete(whoop, old)
        assertEquals(listOf("dial:old-whoop", "dial:new-whoop"), h.events)
    }

    @Test fun soloWhoopHasNoNewTimeout() {
        val h = Harness()
        val contender = Any()
        h.dial("whoop", Any(), Any(), timeoutOnlyWithWaiter = true)
        assertNull(h.timer)
        h.dial("ring", contender, Any())
        assertNotNull(h.timer)
        h.queue.cancelQueued(contender)
        assertNull(h.timer)
    }
}
