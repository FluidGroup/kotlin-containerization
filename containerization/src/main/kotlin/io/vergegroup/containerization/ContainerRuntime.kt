package io.vergegroup.containerization

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A persisted session's metadata. [instance] is available only while the session is running. */
class Entry<C, I : ContainerInstance> internal constructor(
    val id: UUID,
    val configuration: C,
    val createdAtMillis: Long,
) {
    enum class Phase { Idle, Starting, Running, Failed, Retiring, ShutdownFailed, Closed }
    internal val state = MutableStateFlow(Phase.Idle)
    val phase = state.asStateFlow()
    internal val lifecycle = Mutex()
    internal var retirement: CompletableDeferred<Unit>? = null
    internal var context: ContainerContext<C>? = null
    @Volatile internal var current: I? = null
    val instance: I? get() = if (state.value == Phase.Running) current else null
}

/**
 * Manages sessions in a single Android process. Keep one runtime per namespace and
 * storage root. Call [bootstrap] at launch before choosing or creating a session.
 */
class ContainerRuntime<C, I : ContainerInstance> internal constructor(
    rootDirectory: File,
    private val namespace: String,
    codec: ConfigurationCodec<C>,
    private val preferences: (String) -> SharedPreferences,
    clearPreferences: (String) -> Unit,
    private val dispatcher: CoroutineDispatcher,
    private val factory: (ContainerContext<C>) -> I,
) {
    constructor(
        context: Context,
        namespace: String,
        codec: ConfigurationCodec<C>,
        rootDirectory: File = File(context.filesDir, namespace),
        factory: (ContainerContext<C>) -> I,
    ) : this(
        rootDirectory, namespace, codec,
        context.applicationContext.let { app -> { name -> app.getSharedPreferences(name, Context.MODE_PRIVATE) } },
        context.applicationContext.let { app -> { name -> check(app.deleteSharedPreferences(name)) } },
        Dispatchers.Main.immediate, factory,
    )

    init {
        require(namespace.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*")))
    }

    private val store = ContainerStore(rootDirectory, codec) { clearPreferences("$namespace+$it") }
    private val catalog = Mutex()
    private val used = mutableSetOf<UUID>()
    private val retained = MutableStateFlow<List<Entry<C, I>>>(emptyList())
    val entries = retained.asStateFlow()

    fun entry(id: UUID) = entries.value.find { it.id == id }

    /**
     * Restores entries without starting them. For interrupted creations and retirements,
     * [beforeRemoving] runs on IO before local deletion and should be safe to repeat.
     */
    suspend fun bootstrap(beforeRemoving: suspend (UUID) -> Unit = {}): BootstrapReport = catalog.withLock {
        val restored = mutableListOf<Entry<C, I>>()
        val report = withContext(Dispatchers.IO) {
            store.restore(used, beforeRemoving) { id, configuration, time ->
                restored.add(Entry(id, configuration, time))
            }
        }
        used.addAll(restored.map { it.id })
        retained.update { (it + restored).sortedBy { item -> item.createdAtMillis } }
        report
    }

    /** Starts a new session and adds its entry once startup succeeds. */
    suspend fun create(configuration: C): Entry<C, I> = withContext(dispatcher) {
        val item = Entry<C, I>(UUID.randomUUID(), configuration, System.currentTimeMillis())
        catalog.withLock {
            used.add(item.id)
            withContext(Dispatchers.IO) { store.prepare(item.id, configuration, item.createdAtMillis) }
        }
        start(item, creating = true)
        retained.update { it + item }
        item
    }

    /** Returns the shared instance for [id], starting it on first access after restoration. */
    suspend fun instance(id: UUID): I = withContext(dispatcher) {
        val item = requireNotNull(entry(id)) { "Unknown container $id" }
        check(item.state.value != Entry.Phase.Retiring) { "Container $id is retiring" }
        item.lifecycle.withLock {
            check(entry(id) === item && item.state.value != Entry.Phase.ShutdownFailed) {
                "Container $id is retired or awaiting shutdown retry"
            }
            item.current ?: start(item, creating = false)
        }
    }

    private suspend fun start(item: Entry<C, I>, creating: Boolean): I {
        item.state.value = Entry.Phase.Starting
        val context = ContainerContext(
            item.id, item.configuration, store.data(item.id), "$namespace+${item.id}", preferences, dispatcher,
        )
        try {
            val instance = factory(context)
            instance.start()
            currentCoroutineContext().ensureActive()
            if (creating) withContext(NonCancellable) {
                withContext(Dispatchers.IO) { store.commitCreation(item.id) }
            }
            item.context = context
            item.current = instance
            item.state.value = Entry.Phase.Running
            return instance
        } catch (error: Throwable) {
            context.drain()
            context.transition(ContainerContext.Phase.Closed)
            item.state.value = Entry.Phase.Failed
            throw error
        }
    }

    /**
     * Drains session tasks and marks storage for removal on a later launch.
     * Call from outside the session's tasks. Retry if shutdown fails.
     */
    suspend fun retire(id: UUID): Unit = withContext(dispatcher) {
        val item = requireNotNull(entry(id)) { "Unknown container $id" }
        val attempt = CompletableDeferred<Unit>()
        val existing = synchronized(item) {
            item.retirement.also { if (it == null) item.retirement = attempt }
        }
        if (existing != null) return@withContext existing.await()
        try {
            item.lifecycle.withLock { close(item) }
            attempt.complete(Unit)
        } catch (error: Throwable) {
            attempt.completeExceptionally(error)
            throw error
        } finally {
            synchronized(item) { item.retirement = null }
        }
    }

    private suspend fun close(item: Entry<C, I>) {
        val previous = item.state.value
        val context = item.context
        var committed = previous == Entry.Phase.ShutdownFailed
        item.state.value = Entry.Phase.Retiring
        try {
            context?.drain()
            currentCoroutineContext().ensureActive()
            if (!committed) {
                // Record success even if the caller is cancelled on the return dispatch.
                withContext(Dispatchers.IO) {
                    store.mark(item.id)
                    committed = true
                }
            }
            item.current?.shutdown()
        } catch (error: Throwable) {
            context?.transition(if (committed) ContainerContext.Phase.ShutdownFailed else ContainerContext.Phase.Active)
            item.state.value = if (committed) Entry.Phase.ShutdownFailed else previous
            throw error
        }
        context?.transition(ContainerContext.Phase.Closed)
        item.state.value = Entry.Phase.Closed
        item.current = null
        item.context = null
        retained.update { it - item }
    }

    /** Retires [id], then starts a new session with the same configuration and a fresh UUID. */
    suspend fun replace(id: UUID): Entry<C, I> {
        val configuration = requireNotNull(entry(id)).configuration
        retire(id)
        return create(configuration)
    }
}
