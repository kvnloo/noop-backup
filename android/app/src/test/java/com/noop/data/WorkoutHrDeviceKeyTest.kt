package com.noop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #510: `fillWorkoutHrFromStrap` used to read every workout's HR window under a hardcoded "my-whoop",
 * so a workout recorded on a SECOND WHOOP (id "whoop-<mac>", its HR banked under that id) read an empty
 * window and lost its Avg HR / calories / Effort. [WhoopRepository.workoutHrDeviceIds] now resolves the
 * correct read key per row; this pins that resolution and the strap-native classification it rides on.
 */
class WorkoutHrDeviceKeyTest {

    // #856: the resolver returns a LIST now — one id for a detected bout (the strap that recorded it),
    // the active ∪ canonical union for manual/imported. These cases all assert the id that wins, which
    // is `.first()` in both branches, so the original expectations are unchanged.


    @Test fun `strap-native sources are classified as strap-native`() {
        assertTrue(WhoopRepository.isStrapNativeWorkout("manual"))
        assertTrue(WhoopRepository.isStrapNativeWorkout("MANUAL"))          // case-insensitive
        assertTrue(WhoopRepository.isStrapNativeWorkout("my-whoop-noop"))   // detected (canonical)
        assertTrue(WhoopRepository.isStrapNativeWorkout("whoop-aabbcc-noop")) // detected (2nd WHOOP)
    }

    @Test fun `imported sources are NOT strap-native`() {
        assertFalse(WhoopRepository.isStrapNativeWorkout("apple-health"))
        assertFalse(WhoopRepository.isStrapNativeWorkout("Apple Health"))
        assertFalse(WhoopRepository.isStrapNativeWorkout("Health Connect"))
        assertFalse(WhoopRepository.isStrapNativeWorkout("activity-file"))
        assertFalse(WhoopRepository.isStrapNativeWorkout("lifting"))
        assertFalse(WhoopRepository.isStrapNativeWorkout("my-whoop"))       // WHOOP CSV import (ends -whoop, not -noop)
    }

    @Test fun `detected row reads HR under its own base strap, not the active strap`() {
        // A detected bout on a SECOND WHOOP lives under "whoop-aabbcc-noop"; its HR is banked under
        // "whoop-aabbcc". The active strap being something else must NOT redirect the read.
        assertEquals(
            "whoop-aabbcc",
            WhoopRepository.workoutHrDeviceIds("whoop-aabbcc-noop", "whoop-aabbcc-noop", activeStrapId = "my-whoop").first(),
        )
        // Canonical single-WHOOP detected row is unchanged from the old "my-whoop" behaviour.
        assertEquals(
            "my-whoop",
            WhoopRepository.workoutHrDeviceIds("my-whoop-noop", "my-whoop-noop", activeStrapId = "my-whoop").first(),
        )
    }

    @Test fun `manual workout charts use pinned strap even after the other strap connects`() {
        assertEquals(listOf("polar-a"), WhoopRepository.workoutHrDeviceIds("manual", "polar-a", "polar-b"))
        assertEquals(listOf("polar-b"), WhoopRepository.workoutHrDeviceIds("manual", "polar-b", "polar-a"))
    }

    @Test fun `charts never combine two devices even if both have HR in the same window`() {
        for (source in listOf("manual", "apple-health", "activity-file", "whoop-aabbcc-noop")) {
            assertEquals(1, WhoopRepository.workoutHrDeviceIds(source, "whoop-ddeeff", "my-whoop").size)
        }
    }

    @Test fun `imported row reads HR under the active strap (the worn strap), preserving the #77 fill`() {
        // An Apple/HC/activity-file row carries no strap HR; #77 fills it from the worn strap = active strap.
        assertEquals(
            "whoop-aabbcc",
            WhoopRepository.workoutHrDeviceIds("apple-health", "apple-health", activeStrapId = "whoop-aabbcc").first(),
        )
        assertEquals(
            "my-whoop",
            WhoopRepository.workoutHrDeviceIds("activity-file", "activity-file", activeStrapId = "my-whoop").first(),
        )
    }

    @Test fun `a bare strap id with no -noop suffix is returned unchanged`() {
        // removeSuffix is a no-op when the suffix is absent — a detected row's base id must not be
        // truncated. (Only detected rows carry rowDeviceId into the read key at all; see the manual/
        // imported cases above for the union path.)
        assertEquals(
            "whoop-aabbcc",
            WhoopRepository.workoutHrDeviceIds("whoop-aabbcc-noop", "whoop-aabbcc", activeStrapId = "ignored").first(),
        )
    }

    @Test fun `canonical WHOOP manual workout remains pinned when a second device is live`() {
        assertEquals(listOf("my-whoop"), WhoopRepository.workoutHrDeviceIds("manual", "my-whoop", "polar-a"))
    }
}
