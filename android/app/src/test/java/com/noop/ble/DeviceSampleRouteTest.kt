package com.noop.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceSampleRouteTest {
    @Test fun simultaneousWritesWithTheSameTimestampKeepTheirDeviceId() = runBlocking {
        val rows = mutableMapOf<Pair<String, Int>, Int>()
        val timestamp = 100
        val ring = DeviceSampleRoute("ring")
        val muse = DeviceSampleRoute("headband")
        val ringWrite = launch { ring.write { rows[it to timestamp] = 61 } }
        val museWrite = launch { muse.write { rows[it to timestamp] = 72 } }
        ringWrite.join(); museWrite.join()
        assertEquals(mapOf(("ring" to timestamp) to 61, ("headband" to timestamp) to 72), rows)
    }

    @Test fun lateRingSamplesWaitForSerialMigrationThenUseTheStableId() = runBlocking {
        val route = DeviceSampleRoute("ring-address")
        val migrating = CompletableDeferred<Unit>()
        val finishMigration = CompletableDeferred<Unit>()
        val ids = mutableListOf<String>()
        route.write { ids += it }
        val adoption = launch { route.adopt("ring-serial") { migrating.complete(Unit); finishMigration.await(); true } }
        migrating.await()
        val batch = launch { route.write { ids += it } }
        finishMigration.complete(Unit)
        adoption.join(); batch.join()
        assertEquals(listOf("ring-address", "ring-serial"), ids)
    }
}
