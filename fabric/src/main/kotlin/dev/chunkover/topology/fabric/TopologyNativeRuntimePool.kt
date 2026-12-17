package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.NativeFfmRuntimeControl
import dev.chunkover.topology.loader.SharedNativeRuntimePool

/**
 * One FFM library binding per process, with independent runtime handles leased
 * to the logical client and server. The binding is unloaded after the last
 * side has completed its lifecycle shutdown.
 */
internal object TopologyNativeRuntimePool {
    private val pool = SharedNativeRuntimePool {
        NativeFfmRuntimeControl(
            NativeLibraryLocator.resolve(TopologyFabricEntrypoint.NATIVE_LIBRARY_PROPERTY),
        )
    }

    fun acquire(): SharedNativeRuntimePool.Lease = pool.acquire()
}
