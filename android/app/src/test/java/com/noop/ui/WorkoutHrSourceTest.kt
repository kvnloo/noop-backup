package com.noop.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkoutHrSourceTest {
    @Test fun overlappingSamplesAndReconnectDoNotChangeThePinnedTrace() {
        val incoming = listOf("polar-a" to 100, "polar-b" to 180, "polar-b" to 181, "polar-a" to 101)
        val accepted = incoming.filter { (id, _) -> WorkoutHrSource.accepts("polar-a", id) }.map { it.second }
        assertEquals(listOf(100, 101), accepted)
    }
}
