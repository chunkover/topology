package dev.chunkover.topology.loader

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Observable lifecycle of one submitted workload. */
public enum class WorkloadTaskState {
    QUEUED,
    RUNNING,
    COMPLETED,
    PUBLISHED,
    STALE,
    FAILED,
    CANCELLED,
}

/** Owner-thread validation may finish now, reject the result, or request another bounded pass. */
public enum class WorkloadValidationResult {
    CURRENT,
    STALE,
    DEFERRED,
}

/** Result of attempting to submit a workload to a bounded coordinator. */
public sealed interface WorkloadSubmission<out R : Any> {
    public data class Accepted<R : Any>(
        public val task: WorkloadTask<R>,
    ) : WorkloadSubmission<R>

    public data class Ineligible(
        public val reason: WorkloadEligibility,
    ) : WorkloadSubmission<Nothing>

    public data object SATURATED : WorkloadSubmission<Nothing>
    public data object CLOSED : WorkloadSubmission<Nothing>
}

/** Timing snapshot for one workload task. Durations are monotonic-clock nanoseconds. */
public data class WorkloadTaskMetrics(
    public val state: WorkloadTaskState,
    public val captureDurationNanos: Long,
    public val queueWaitNanos: Long?,
    public val computeDurationNanos: Long?,
    public val completionQueueWaitNanos: Long?,
    public val completionHandlingNanos: Long?,
)

/**
 * A handle for a single typed workload execution.
 *
 * Queued tasks are skipped when dequeued. Running computations are not
 * interrupted by this handle; cancellation is observed after the computation
 * returns and prevents its result from being published. A workload that needs
 * prompt cancellation must use a separately designed cancellable compute contract.
 */
public class WorkloadTask<R : Any> internal constructor(
    private val captureDurationNanos: Long,
) {
    private val stateRef = AtomicReference(WorkloadTaskState.QUEUED)
    private val cancellationRequested = AtomicBoolean(false)
    private val submittedAtNanos = System.nanoTime()
    @Volatile private var startedAtNanos: Long = 0
    @Volatile private var computeFinishedAtNanos: Long = 0
    @Volatile private var completionStartedAtNanos: Long = 0
    @Volatile private var completionFinishedAtNanos: Long = 0
    @Volatile
    private var failureValue: Throwable? = null

    public val state: WorkloadTaskState
        get() = stateRef.get()

    public val failure: Throwable?
        get() = failureValue

    public fun requestCancellation(): Boolean {
        if (stateRef.get() in setOf(
                WorkloadTaskState.PUBLISHED,
                WorkloadTaskState.STALE,
                WorkloadTaskState.FAILED,
                WorkloadTaskState.CANCELLED,
            )
        ) return false
        cancellationRequested.set(true)
        return true
    }

    /** Returns an immutable timing snapshot; unavailable durations are null. */
    public fun metrics(): WorkloadTaskMetrics {
        val started = startedAtNanos
        val computed = computeFinishedAtNanos
        val completionStarted = completionStartedAtNanos
        val completed = completionFinishedAtNanos
        return WorkloadTaskMetrics(
            state = state,
            captureDurationNanos = captureDurationNanos,
            queueWaitNanos = if (started == 0L) null else (started - submittedAtNanos).coerceAtLeast(0),
            computeDurationNanos = if (started == 0L || computed == 0L) null else (computed - started).coerceAtLeast(0),
            completionQueueWaitNanos = if (computed == 0L || completionStarted == 0L) null else (completionStarted - computed).coerceAtLeast(0),
            completionHandlingNanos = if (completionStarted == 0L || completed == 0L) null else (completed - completionStarted).coerceAtLeast(0),
        )
    }

    internal fun isCancellationRequested(): Boolean = cancellationRequested.get()
    internal fun markStarted() {
        startedAtNanos = System.nanoTime()
        transition(WorkloadTaskState.QUEUED, WorkloadTaskState.RUNNING)
    }
    internal fun markComputeFinished() {
        computeFinishedAtNanos = System.nanoTime()
    }
    internal fun markCompletionStarted() {
        completionStartedAtNanos = System.nanoTime()
    }
    internal fun markCompletionFinished() {
        completionFinishedAtNanos = System.nanoTime()
    }
    internal fun transition(expect: WorkloadTaskState, update: WorkloadTaskState): Boolean =
        stateRef.compareAndSet(expect, update)

    internal fun forceState(update: WorkloadTaskState) {
        stateRef.set(update)
    }

    internal fun fail(error: Throwable) {
        failureValue = error
        stateRef.set(WorkloadTaskState.FAILED)
    }
}

/** Immutable snapshot of bounded coordinator admission pressure. */
public data class WorkloadCoordinatorLoad(
    public val inFlight: Int,
    public val capacity: Int,
    public val activeWorkers: Int,
    public val queuedWorkers: Int,
    public val pendingCompletions: Int,
    public val availableAdmissionPermits: Int,
) {
    public val utilization: Double
        get() = inFlight.toDouble() / capacity.toDouble()
}

/**
 * Bounded JVM-side execution coordinator for detached workloads.
 *
 * submit() must be called on the designated Minecraft owner thread. Snapshot
 * capture happens synchronously there; only the detached computer is run on
 * worker threads. Completed results are queued and may only be validated and
 * published by drainCompletions() on the same owner thread.
 *
 * This coordinator uses a bounded JVM executor. A workload computer may call
 * a separately owned native bridge; the coordinator itself does not expose
 * Rust-specific types or pass Minecraft objects across the boundary.
 */
public class WorkloadExecutionCoordinator(
    private val ownerThread: Thread,
    workerCount: Int,
    queueCapacity: Int,
) : AutoCloseable {
    private val executor: ThreadPoolExecutor
    private val completions: ArrayBlockingQueue<() -> Unit>
    private val deferredCompletions = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
    private val admissionCapacity = queueCapacity
    private val permits = java.util.concurrent.Semaphore(queueCapacity)
    private val closed = AtomicBoolean(false)

    init {
        require(workerCount > 0) { "workerCount must be positive" }
        require(queueCapacity > 0) { "queueCapacity must be positive" }
        executor = ThreadPoolExecutor(
            workerCount,
            workerCount,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(queueCapacity),
            { runnable ->
                Thread(runnable, "topology-workload").apply { isDaemon = true }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )
        completions = ArrayBlockingQueue(queueCapacity)
    }

    /** Returns a point-in-time view of worker and completion backpressure. */
    public fun loadSnapshot(): WorkloadCoordinatorLoad {
        val available = permits.availablePermits().coerceIn(0, admissionCapacity)
        return WorkloadCoordinatorLoad(
            inFlight = admissionCapacity - available,
            capacity = admissionCapacity,
            activeWorkers = executor.activeCount,
            queuedWorkers = executor.queue.size,
            pendingCompletions = completions.size + deferredCompletions.size,
            availableAdmissionPermits = available,
        )
    }

    /**
     * Captures input on the owner thread and submits detached computation.
     * The validator must re-read every declared input component on the owner
     * thread; returning false discards the result as stale.
     */
    public fun <C : Any, S : Any, R : Any> submit(
        definition: WorkloadDefinition<C, S, R>,
        context: C,
        isCurrent: (WorkloadCapture<S>) -> Boolean,
        publish: (R) -> Unit,
        onFailure: (Throwable) -> Unit = {},
    ): WorkloadSubmission<R> = submitWithDeferredValidation(
        definition,
        context,
        { capture ->
            if (isCurrent(capture)) WorkloadValidationResult.CURRENT
            else WorkloadValidationResult.STALE
        },
        publish,
        onFailure,
    )

    /**
     * Like [submit], but permits owner-thread validation to continue over
     * multiple drain passes. DEFERRED keeps the admission permit and requeues
     * the completion for a later drain call rather than monopolizing one tick.
     */
    public fun <C : Any, S : Any, R : Any> submitWithDeferredValidation(
        definition: WorkloadDefinition<C, S, R>,
        context: C,
        validate: (WorkloadCapture<S>) -> WorkloadValidationResult,
        publish: (R) -> Unit,
        onFailure: (Throwable) -> Unit = {},
    ): WorkloadSubmission<R> {
        check(Thread.currentThread() === ownerThread) {
            "workload capture must run on the designated owner thread"
        }
        if (closed.get()) return WorkloadSubmission.CLOSED
        if (!permits.tryAcquire()) return WorkloadSubmission.SATURATED

        val captureStartedAtNanos = System.nanoTime()
        val capture: WorkloadCapture<S>
        val captureDurationNanos: Long
        try {
            capture = definition.snapshotProvider.capture(context)
            val eligibility = definition.evaluate(capture)
            captureDurationNanos = (System.nanoTime() - captureStartedAtNanos).coerceAtLeast(0)
            if (eligibility != WorkloadEligibility.ELIGIBLE) {
                permits.release()
                return WorkloadSubmission.Ineligible(eligibility)
            }
        } catch (failure: Throwable) {
            permits.release()
            throw failure
        }

        val task = WorkloadTask<R>(captureDurationNanos)
        try {
            executor.execute {
                if (task.isCancellationRequested() || closed.get()) {
                    task.forceState(WorkloadTaskState.CANCELLED)
                    permits.release()
                    return@execute
                }
                task.markStarted()
                try {
                    val result = definition.computer.compute(capture.value)
                    task.markComputeFinished()
                    if (task.isCancellationRequested() || closed.get()) {
                        task.forceState(WorkloadTaskState.CANCELLED)
                        permits.release()
                        return@execute
                    }
                    task.forceState(WorkloadTaskState.COMPLETED)
                    lateinit var completion: () -> Unit
                    completion = {
                        task.markCompletionStarted()
                        var deferred = false
                        try {
                            if (task.isCancellationRequested() || closed.get()) {
                                task.forceState(WorkloadTaskState.CANCELLED)
                            } else {
                                when (validate(capture)) {
                                    WorkloadValidationResult.CURRENT -> {
                                        publish(result)
                                        task.forceState(WorkloadTaskState.PUBLISHED)
                                    }
                                    WorkloadValidationResult.STALE ->
                                        task.forceState(WorkloadTaskState.STALE)
                                    WorkloadValidationResult.DEFERRED -> deferred = true
                                }
                            }
                        } catch (failure: Throwable) {
                            task.fail(failure)
                            try {
                                onFailure(failure)
                            } catch (callbackFailure: Throwable) {
                                failure.addSuppressed(callbackFailure)
                            }
                        } finally {
                            task.markCompletionFinished()
                            if (!deferred) permits.release()
                        }
                        if (deferred) deferredCompletions.offer(completion)
                    }
                    check(completions.offer(completion)) {
                        "completion queue capacity invariant violated"
                    }
                } catch (failure: Throwable) {
                    task.markComputeFinished()
                    task.fail(failure)
                    if (closed.get()) {
                        permits.release()
                    } else {
                        val failureCompletion = {
                            task.markCompletionStarted()
                            try {
                                if (!closed.get()) onFailure(failure)
                            } catch (callbackFailure: Throwable) {
                                failure.addSuppressed(callbackFailure)
                            } finally {
                                task.markCompletionFinished()
                                permits.release()
                            }
                        }
                        check(completions.offer(failureCompletion)) {
                            "completion queue capacity invariant violated"
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            permits.release()
            return WorkloadSubmission.SATURATED
        }
        return WorkloadSubmission.Accepted(task)
    }

    /** Runs up to [maximum] completed result callbacks on the owner thread. */
    public fun drainCompletions(maximum: Int = Int.MAX_VALUE): Int =
        drainCompletions(maximum, Long.MAX_VALUE)

    /**
     * Drains callbacks until either the count or cooperative time budget is
     * exhausted. One callback is atomic with respect to this limit and may
     * itself take longer than [timeBudgetNanos].
     */
    public fun drainCompletions(maximum: Int, timeBudgetNanos: Long): Int {
        check(Thread.currentThread() === ownerThread) {
            "workload results must be published on the designated owner thread"
        }
        require(maximum >= 0) { "maximum must not be negative" }
        require(timeBudgetNanos >= 0L) { "timeBudgetNanos must not be negative" }
        val startedAtNanos = System.nanoTime()
        // Promote only the deferred callbacks that existed at the start of this
        // drain. A callback that defers again is therefore never retried in the
        // same owner tick.
        while (true) {
            val deferred = deferredCompletions.poll() ?: break
            if (!completions.offer(deferred)) {
                deferredCompletions.offer(deferred)
                break
            }
        }
        var drained = 0
        while (drained < maximum && System.nanoTime() - startedAtNanos < timeBudgetNanos) {
            val completion = completions.poll() ?: break
            completion()
            drained++
        }
        return drained
    }

    override fun close() {
        check(Thread.currentThread() === ownerThread) {
            "workload coordinator must be closed on its owner thread"
        }
        if (!closed.compareAndSet(false, true)) return
        executor.shutdown()
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow()
                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    throw IllegalStateException(
                        "workload workers did not terminate; native runtime must remain open",
                    )
                }
            }
        } catch (interrupted: InterruptedException) {
            executor.shutdownNow()
            Thread.currentThread().interrupt()
            throw IllegalStateException(
                "interrupted while waiting for workload workers; native runtime must remain open",
                interrupted,
            )
        }

        // Completion closures observe closed=true and transition to CANCELLED;
        // they cannot publish after shutdown. Run them here on the owner thread
        // so every accepted task releases its outstanding-work permit.
        while (true) {
            val completion = completions.poll() ?: deferredCompletions.poll() ?: break
            completion()
        }
    }
}
