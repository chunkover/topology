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
 * Small Java 25 FFM downcall layer for the scalar Topology C ABI.
 *
 * Keeping signature-polymorphic MethodHandle.invokeExact calls in Java avoids
 * Kotlin interop ambiguity. No pointer or native-memory view escapes this class.
 */
public final class NativeFfmBindings implements AutoCloseable {
    private final Arena arena;
    private final MethodHandle abiVersion;
    private final MethodHandle create;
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
            this.create = bind(linker, symbols, "topology_runtime_create",
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));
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
