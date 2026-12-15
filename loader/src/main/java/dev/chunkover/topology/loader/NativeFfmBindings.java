package dev.chunkover.topology.loader;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;

/**
 * Java 25 FFM downcall layer for the Topology C ABI, including bounded bulk snapshots.
 *
 * Keeping signature-polymorphic MethodHandle.invokeExact calls in Java avoids
 * Kotlin interop ambiguity. No pointer or native-memory view escapes this class.
 */
public final class NativeFfmBindings implements AutoCloseable {
    private final Arena arena;
    private final MethodHandle abiVersion;
    private final MethodHandle chunkSummarize;
    private final MethodHandle chunkSummarizeScheduled;
    private final MethodHandle regionSummarizeScheduled;
    private final MethodHandle create;
    private final MethodHandle worldCreate;
    private final MethodHandle dimensionCreate;
    private final MethodHandle chunkLoad;
    private final MethodHandle chunkUnload;
    private final MethodHandle dimensionDestroy;
    private final MethodHandle worldDestroy;
    private final MethodHandle cancel;
    private final MethodHandle destroy;
    private boolean closed;

    public NativeFfmBindings(Path libraryPath) {
        this.arena = Arena.ofShared();
        try {
            Linker linker = Linker.nativeLinker();
            SymbolLookup symbols = SymbolLookup.libraryLookup(libraryPath, arena);
            this.abiVersion = bind(linker, symbols, "topology_abi_version",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT));
            this.chunkSummarize = bind(linker, symbols, "topology_chunk_summarize",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            this.chunkSummarizeScheduled = bind(linker, symbols, "topology_chunk_summarize_scheduled",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            this.regionSummarizeScheduled = bind(linker, symbols, "topology_region_summarize_scheduled",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            this.create = bind(linker, symbols, "topology_runtime_create",
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));
            this.worldCreate = bind(linker, symbols, "topology_world_create",
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
            this.dimensionCreate = bind(linker, symbols, "topology_dimension_create",
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
            this.chunkLoad = bind(linker, symbols, "topology_chunk_load",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            this.chunkUnload = bind(linker, symbols, "topology_chunk_unload",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            this.dimensionDestroy = bind(linker, symbols, "topology_dimension_destroy",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
            this.worldDestroy = bind(linker, symbols, "topology_world_destroy",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
            this.cancel = bind(linker, symbols, "topology_runtime_cancel",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
            this.destroy = bind(linker, symbols, "topology_runtime_destroy",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        } catch (Throwable failure) {
            arena.close();
            throw propagate("failed to load Topology native library", failure);
        }
    }

    public synchronized int abiVersion() {
        checkOpen();
        try {
            return (int) abiVersion.invokeExact();
        } catch (Throwable failure) {
            throw propagate("failed to read Topology ABI version", failure);
        }
    }

    public synchronized long createRuntime(int workerCount) {
        checkOpen();
        try {
            return (long) create.invokeExact(workerCount);
        } catch (Throwable failure) {
            throw propagate("failed to create Topology runtime", failure);
        }
    }

    public synchronized long createWorld(long runtime) {
        checkOpen();
        try { return (long) worldCreate.invokeExact(runtime); }
        catch (Throwable failure) { throw propagate("failed to create Topology world", failure); }
    }

    public synchronized long createDimension(long runtime, long world) {
        checkOpen();
        try { return (long) dimensionCreate.invokeExact(runtime, world); }
        catch (Throwable failure) { throw propagate("failed to create Topology dimension", failure); }
    }

    public synchronized int loadChunk(long runtime, long dimension, int x, int z) {
        checkOpen();
        try { return (int) chunkLoad.invokeExact(runtime, dimension, x, z); }
        catch (Throwable failure) { throw propagate("failed to load Topology chunk", failure); }
    }

    public synchronized int unloadChunk(long runtime, long dimension, int x, int z) {
        checkOpen();
        try { return (int) chunkUnload.invokeExact(runtime, dimension, x, z); }
        catch (Throwable failure) { throw propagate("failed to unload Topology chunk", failure); }
    }

    public synchronized int destroyDimension(long runtime, long world, long dimension) {
        checkOpen();
        try { return (int) dimensionDestroy.invokeExact(runtime, world, dimension); }
        catch (Throwable failure) { throw propagate("failed to destroy Topology dimension", failure); }
    }

    public synchronized int destroyWorld(long runtime, long world) {
        checkOpen();
        try { return (int) worldDestroy.invokeExact(runtime, world); }
        catch (Throwable failure) { throw propagate("failed to destroy Topology world", failure); }
    }


    /**
     * Transfers a dense snapshot in one synchronous downcall and returns
     * fixed-layout per-column summaries. Caller arrays never escape this call.
     */
    public ChunkColumnSummary[] summarizeChunk(
            int[] blockStateIds, int width, int depth, int height, int minY
    ) {
        checkOpen();
        if (blockStateIds == null) throw new IllegalArgumentException("blockStateIds must not be null");
        if (width <= 0 || depth <= 0 || height <= 0) throw new IllegalArgumentException("snapshot dimensions must be positive");
        long expected = (long) width * depth * height;
        long columns = (long) width * depth;
        if (expected > 131_072L || expected != blockStateIds.length || columns > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("snapshot dimensions or block count are invalid");
        }

        try (Arena callArena = Arena.ofConfined()) {
            MemorySegment input = callArena.allocate((long) blockStateIds.length * Integer.BYTES, Integer.BYTES);
            MemorySegment.copy(blockStateIds, 0, input, ValueLayout.JAVA_INT, 0L, blockStateIds.length);
            MemorySegment output = callArena.allocate(columns * 16L, 8);
            int status = (int) chunkSummarize.invokeExact(
                    input, blockStateIds.length, width, depth, height, minY, output, (int) columns
            );
            if (status != 0) {
                throw new NativeRuntimeStatusException("chunk summarize", status);
            }

            ChunkColumnSummary[] summaries = new ChunkColumnSummary[(int) columns];
            for (int i = 0; i < summaries.length; i++) {
                long offset = (long) i * 16L;
                short x = output.get(ValueLayout.JAVA_SHORT, offset);
                short z = output.get(ValueLayout.JAVA_SHORT, offset + 2);
                int topY = output.get(ValueLayout.JAVA_INT, offset + 4);
                int hasTop = output.get(ValueLayout.JAVA_INT, offset + 8);
                int nonAir = output.get(ValueLayout.JAVA_INT, offset + 12);
                if (hasTop != 0 && hasTop != 1) {
                    throw new IllegalStateException("native ABI returned invalid has_top flag: " + hasTop);
                }
                summaries[i] = new ChunkColumnSummary(
                        Short.toUnsignedInt(x), Short.toUnsignedInt(z),
                        hasTop == 1, topY, Integer.toUnsignedLong(nonAir)
                );
            }
            return summaries;
        } catch (Throwable failure) {
            if (failure instanceof RuntimeException runtimeException) throw runtimeException;
            if (failure instanceof Error error) throw error;
            throw propagate("failed to summarize chunk snapshot", failure);
        }
    }

    /**
     * Runs a copied chunk snapshot through the persistent native scheduler.
     * The native chunk context rejects work invalidated by unload/epoch advance.
     */
    public ChunkColumnSummary[] summarizeChunkScheduled(
            long runtime, long dimension, int chunkX, int chunkZ,
            int[] blockStateIds, int width, int depth, int height, int minY
    ) {
        checkOpen();
        if (blockStateIds == null) throw new IllegalArgumentException("blockStateIds must not be null");
        if (runtime == 0 || dimension == 0) throw new IllegalArgumentException("runtime and dimension handles must be non-zero");
        if (width <= 0 || depth <= 0 || height <= 0) throw new IllegalArgumentException("snapshot dimensions must be positive");
        long expected = (long) width * depth * height;
        long columns = (long) width * depth;
        if (expected > 131_072L || expected != blockStateIds.length || columns > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("snapshot dimensions or block count are invalid");
        }

        try (Arena callArena = Arena.ofConfined()) {
            MemorySegment input = callArena.allocate((long) blockStateIds.length * Integer.BYTES, Integer.BYTES);
            MemorySegment.copy(blockStateIds, 0, input, ValueLayout.JAVA_INT, 0L, blockStateIds.length);
            MemorySegment output = callArena.allocate(columns * 16L, 8);
            int status = (int) chunkSummarizeScheduled.invokeExact(
                    runtime, dimension, chunkX, chunkZ, input, blockStateIds.length,
                    width, depth, height, minY, output, (int) columns
            );
            if (status != 0) {
                throw new NativeRuntimeStatusException("scheduled chunk summarize", status);
            }
            return readSummaries(output, (int) columns);
        } catch (Throwable failure) {
            if (failure instanceof RuntimeException runtimeException) throw runtimeException;
            if (failure instanceof Error error) throw error;
            throw propagate("failed to schedule chunk snapshot", failure);
        }
    }

    /**
     * Transfers a bounded collection of equally-shaped chunk snapshots and
     * schedules one region-level native computation over their loaded lifecycle scopes.
     * Coordinates are interleaved signed chunk X/Z pairs.
     */
    public RegionColumnSummary[] summarizeRegionScheduled(
            long runtime, long dimension, int regionX, int regionZ,
            int[] chunkCoordinates, int[] blockStateIds,
            int width, int depth, int height, int minY
    ) {
        checkOpen();
        if (chunkCoordinates == null || blockStateIds == null || chunkCoordinates.length == 0
                || (chunkCoordinates.length & 1) != 0) {
            throw new IllegalArgumentException("region coordinates and block IDs must be non-empty");
        }
        if (runtime == 0 || dimension == 0 || width <= 0 || depth <= 0 || height <= 0) {
            throw new IllegalArgumentException("runtime, dimension, and snapshot dimensions must be valid");
        }
        int chunkCount = chunkCoordinates.length / 2;
        long cellsPerChunk = (long) width * depth * height;
        long totalCells = cellsPerChunk * chunkCount;
        long columns = (long) width * depth * chunkCount;
        if (chunkCount > 256 || cellsPerChunk <= 0 || totalCells > 4_194_304L
                || totalCells != blockStateIds.length || columns > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("region snapshot dimensions or aggregate block count are invalid");
        }

        try (Arena callArena = Arena.ofConfined()) {
            MemorySegment coordinates = callArena.allocate((long) chunkCoordinates.length * Integer.BYTES, Integer.BYTES);
            MemorySegment.copy(chunkCoordinates, 0, coordinates, ValueLayout.JAVA_INT, 0L, chunkCoordinates.length);
            MemorySegment input = callArena.allocate((long) blockStateIds.length * Integer.BYTES, Integer.BYTES);
            MemorySegment.copy(blockStateIds, 0, input, ValueLayout.JAVA_INT, 0L, blockStateIds.length);
            MemorySegment output = callArena.allocate(columns * 24L, 4);
            int status = (int) regionSummarizeScheduled.invokeExact(
                    runtime, dimension, regionX, regionZ, coordinates, chunkCount,
                    input, blockStateIds.length, width, depth, height, minY,
                    output, (int) columns
            );
            if (status != 0) {
                throw new NativeRuntimeStatusException("scheduled region summarize", status);
            }
            RegionColumnSummary[] summaries = new RegionColumnSummary[(int) columns];
            for (int i = 0; i < summaries.length; i++) {
                long offset = (long) i * 24L;
                int chunkX = output.get(ValueLayout.JAVA_INT, offset);
                int chunkZ = output.get(ValueLayout.JAVA_INT, offset + 4);
                int x = Short.toUnsignedInt(output.get(ValueLayout.JAVA_SHORT, offset + 8));
                int z = Short.toUnsignedInt(output.get(ValueLayout.JAVA_SHORT, offset + 10));
                int topY = output.get(ValueLayout.JAVA_INT, offset + 12);
                int hasTop = output.get(ValueLayout.JAVA_INT, offset + 16);
                int nonAir = output.get(ValueLayout.JAVA_INT, offset + 20);
                if (hasTop != 0 && hasTop != 1) {
                    throw new IllegalStateException("native ABI returned invalid has_top flag: " + hasTop);
                }
                summaries[i] = new RegionColumnSummary(
                        chunkX, chunkZ, x, z, hasTop == 1 ? topY : null,
                        Integer.toUnsignedLong(nonAir)
                );
            }
            return summaries;
        } catch (Throwable failure) {
            if (failure instanceof RuntimeException runtimeException) throw runtimeException;
            if (failure instanceof Error error) throw error;
            throw propagate("failed to schedule region snapshot", failure);
        }
    }

    public record RegionColumnSummary(
            int chunkX, int chunkZ, int x, int z, Integer topNonAirY, long nonAirBlocks
    ) {}

    private static ChunkColumnSummary[] readSummaries(MemorySegment output, int columns) {
        ChunkColumnSummary[] summaries = new ChunkColumnSummary[columns];
        for (int i = 0; i < summaries.length; i++) {
            long offset = (long) i * 16L;
            short x = output.get(ValueLayout.JAVA_SHORT, offset);
            short z = output.get(ValueLayout.JAVA_SHORT, offset + 2);
            int topY = output.get(ValueLayout.JAVA_INT, offset + 4);
            int hasTop = output.get(ValueLayout.JAVA_INT, offset + 8);
            int nonAir = output.get(ValueLayout.JAVA_INT, offset + 12);
            if (hasTop != 0 && hasTop != 1) {
                throw new IllegalStateException("native ABI returned invalid has_top flag: " + hasTop);
            }
            summaries[i] = new ChunkColumnSummary(
                    Short.toUnsignedInt(x), Short.toUnsignedInt(z),
                    hasTop == 1, topY, Integer.toUnsignedLong(nonAir)
            );
        }
        return summaries;
    }

    public record ChunkColumnSummary(
            int x, int z, boolean hasTop, int topY, long nonAirBlocks
    ) {}

    public synchronized int cancel(long handle) {
        checkOpen();
        try {
            return (int) cancel.invokeExact(handle);
        } catch (Throwable failure) {
            throw propagate("failed to cancel Topology runtime", failure);
        }
    }

    public synchronized int destroy(long handle) {
        checkOpen();
        try {
            return (int) destroy.invokeExact(handle);
        } catch (Throwable failure) {
            throw propagate("failed to destroy Topology runtime", failure);
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        arena.close();
        closed = true;
    }

    private static MethodHandle bind(
            Linker linker,
            SymbolLookup symbols,
            String name,
            FunctionDescriptor descriptor
    ) {
        MemorySegment symbol = symbols.find(name)
                .orElseThrow(() -> new IllegalStateException("missing native symbol: " + name));
        return linker.downcallHandle(symbol, descriptor);
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("Topology FFM bindings are closed");
    }

    private static RuntimeException propagate(String message, Throwable failure) {
        if (failure instanceof RuntimeException runtimeException) return runtimeException;
        if (failure instanceof Error error) throw error;
        return new IllegalStateException(message, failure);
    }
}
