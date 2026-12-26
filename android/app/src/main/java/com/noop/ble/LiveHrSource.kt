package com.noop.ble

/** One registry entry's connection lifecycle. Drivers own protocol, reconnects and persistence.
 * Discovery-only wizard instances also use [scan]; paired links normally start by stable address.
 */
interface LiveHrSource {
    /** Decoded, live-only values for this physical source; independent of focus and persistence. */
    val liveSamples: LiveSampleOutlet

    /** Discover and connect to the source's peripheral by scanning (the fallback when the registry row
     *  has no usable stored address). */
    fun scan()

    /** Connect directly to the source's known peripheral by its stable BLE [address] (preferred over
     *  [scan]). */
    fun connect(address: String)

    /** Tear the source down and stop streaming. Idempotent. */
    fun stop()
}
