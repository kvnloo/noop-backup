package com.noop.ble

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One driver's recording route. Serial adoption and inserts share a lock so a late batch
 * cannot recreate the old row after its history moved. Focus is not an input. */
internal class DeviceSampleRoute(private var id: String) {
    private val lock = Mutex()

    suspend fun write(block: suspend (String) -> Unit) = lock.withLock { block(id) }

    suspend fun adopt(newId: String, migrate: suspend () -> Boolean): Boolean = lock.withLock {
        migrate().also { moved -> if (moved) id = newId }
    }
}
