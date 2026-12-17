package org.openfiido.android.restricted

import org.openfiido.android.engine.BikeClient

/** The normal build: no speed-limit switch. See `-Popenfiido.restricted=true` in the README. */
object RestrictedFeature {
    @Suppress("UNUSED_PARAMETER")
    fun create(
        client: BikeClient,
        store: ModeStore,
        bikeName: () -> String?,
        isStopped: () -> Boolean,
    ): ModeControl? = null
}
