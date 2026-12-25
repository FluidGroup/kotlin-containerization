package io.vergegroup.containerization

import android.content.SharedPreferences
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Lifecycle callbacks for a session created by [ContainerRuntime]. */
interface ContainerInstance {
    /** Runs before the instance is made available to callers. */
    suspend fun start() {}
    /** Releases external resources after tasks drain. Must tolerate retries. */
    suspend fun shutdown() {}
}

/** Encodes configuration for storage on disk. Keep secrets out of the encoded bytes. */
interface ConfigurationCodec<C> {
    fun encode(configuration: C): ByteArray
    fun decode(bytes: ByteArray): C
}

/** How [ContainerContext.task] handles a running task with the same key. */
enum class TaskMode { CancelExisting, DiscardIfBusy }

/** Storage and coroutine lifetime scoped to a single container ID. */
class ContainerContext<C> internal constructor(
    val id: UUID,
    val configuration: C,
    val directory: File,
    val resourceName: String,
    preferencesFactory: (String) -> SharedPreferences,
    private val dispatcher: CoroutineDispatcher,
) {
    val preferences by lazy { preferencesFactory(resourceName) }

    enum class Phase { Active, Closing, ShutdownFailed, Closed }
    private val state = MutableStateFlow(Phase.Active)
    val phase = state.asStateFlow()

    private val lock = Any()
    private var parent = SupervisorJob()
    private val tasks = mutableMapOf<Any, Job>()

    /** Runs a short update under the lifecycle lock, or returns null if the context is inactive. */
    fun <T> ifActive(block: () -> T): T? = synchronized(lock) {
        if (state.value == Phase.Active) block() else null
    }

    /**
     * Starts work owned by this context. Await the result to observe failures.
     * Returns null if the context is inactive or [TaskMode.DiscardIfBusy] rejects the key.
     */
    fun <T> task(
        key: Any = Any(),
        mode: TaskMode = TaskMode.CancelExisting,
        block: suspend CoroutineScope.() -> T,
    ): Deferred<T>? {
        val (previous, next) = synchronized(lock) {
            if (state.value != Phase.Active) return null
            val old = tasks[key]
            if (mode == TaskMode.DiscardIfBusy && old != null && !old.isCompleted) return null
            val work = CoroutineScope(parent + dispatcher).async(start = CoroutineStart.LAZY, block = block)
            tasks[key] = work
            work.invokeOnCompletion {
                synchronized(lock) { if (tasks[key] === work) tasks.remove(key) }
            }
            old to work
        }
        previous?.cancel()
        next.start()
        return next
    }

    internal suspend fun drain() {
        val job = synchronized(lock) {
            state.value = Phase.Closing
            parent
        }
        withContext(NonCancellable) { job.cancelAndJoin() }
    }

    internal fun transition(phase: Phase) = synchronized(lock) {
        if (phase == Phase.Active) parent = SupervisorJob()
        state.value = phase
    }
}
