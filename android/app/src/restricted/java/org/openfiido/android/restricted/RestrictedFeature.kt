package org.openfiido.android.restricted

import org.openfiido.android.engine.BikeClient

/**
 * The restricted build (`-Popenfiido.restricted=true`): the owner's speed-limit switch.
 * Using it on public roads is illegal in the EU and many other places; see the README.
 */
object RestrictedFeature {
    fun create(
        client: BikeClient,
        store: ModeStore,
        bikeName: () -> String?,
        isStopped: () -> Boolean,
    ): ModeControl? = ModeSwitch(client, store, bikeName = bikeName, isStopped = isStopped)
}
