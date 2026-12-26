package com.noop.ui

/** A workout pins its HR source when it starts. Gaps are not backfilled from another live device. */
internal object WorkoutHrSource {
    fun accepts(pinnedId: String, incomingId: String): Boolean = pinnedId == incomingId
}
