package io.vergegroup.containerization

import android.content.SharedPreferences
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

interface ContainerInstance {
    suspend fun start() {}
    suspend fun shutdown() {}
}

interface ConfigurationCodec<C> {
    fun encode(configuration: C): ByteArray
    fun decode(bytes: ByteArray): C
}

enum class TaskMode { CancelExisting, DiscardIfBusy }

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

    fun <T> ifActive(block: () -> T): T? = synchronized(lock) {
        if (state.value == Phase.Active) block() else null
    }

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
