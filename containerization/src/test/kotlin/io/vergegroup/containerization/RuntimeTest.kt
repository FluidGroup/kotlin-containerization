package io.vergegroup.containerization

import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeTest {
    @get:Rule val folder = TemporaryFolder()
    private val cleared = mutableListOf<String>()
    private val codec = object : ConfigurationCodec<String> {
        override fun encode(configuration: String) = configuration.encodeToByteArray()
        override fun decode(bytes: ByteArray) = bytes.decodeToString()
    }

    private class Session(val context: ContainerContext<String>) : ContainerInstance {
        var stop: suspend () -> Unit = {}
        override suspend fun shutdown() = stop()
    }

    private fun runtime(build: (ContainerContext<String>) -> Session = ::Session) =
        ContainerRuntime(folder.root, "test", codec, { error("No Android preferences") },
            { cleared.add(it) }, Dispatchers.Unconfined, build)

    @Test fun restoreAndReplace() = runBlocking {
        val first = runtime().create("prod")
        val old = first.instance!!.context
        old.directory.resolve("token").writeText("secret")
        val next = runtime()
        next.bootstrap()
        assertNull(next.entry(first.id)!!.instance)
        val session = next.instance(first.id)
        assertSame(session, next.instance(first.id))
        val fresh = next.replace(first.id)
        assertEquals("prod", fresh.configuration)
        assertNotEquals(first.id, fresh.id)
        assertFalse(fresh.instance!!.context.directory.resolve("token").exists())
        next.bootstrap()
        assertTrue(old.directory.exists())
        val restart = runtime()
        assertTrue(restart.bootstrap { error("offline") }.removalFailures.containsKey(first.id))
        assertEquals(fresh.id, restart.entries.value.single().id)
        assertTrue(old.directory.exists())
        restart.bootstrap()
        assertEquals(listOf(old.resourceName), cleared)
        assertFalse(old.directory.exists())
    }

    @Test fun taskAdmissionAndShutdownRetry() = runBlocking {
        val runtime = runtime()
        val item = runtime.create("a")
        val session = item.instance!!
        val context = session.context
        val job = context.task("refresh") { awaitCancellation() }!!
        assertNull(context.task("refresh", TaskMode.DiscardIfBusy) { fail() })
        val replacement = context.task("refresh") { awaitCancellation() }!!
        assertTrue(job.isCancelled)
        var calls = 0
        session.stop = {
            assertTrue(replacement.isCompleted)
            if (++calls == 1) error("offline")
        }
        assertTrue(runCatching { runtime.retire(item.id) }.isFailure)
        assertEquals(Entry.Phase.ShutdownFailed, item.phase.value)
        assertNull(item.instance)
        assertNull(context.task { fail() })
        assertNull(context.ifActive { fail() })
        assertTrue(runCatching { runtime.instance(item.id) }.isFailure)
        runtime.retire(item.id)
        assertEquals(2, calls)
        assertEquals(ContainerContext.Phase.Closed, context.phase.value)
    }

    @Test fun concurrentRetirementSharesAttempt() = runBlocking {
        val runtime = runtime()
        val item = runtime.create("a")
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        var calls = 0
        item.instance!!.stop = { calls++; entered.complete(Unit); gate.await() }
        val first = async { runtime.retire(item.id) }
        entered.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { runtime.retire(item.id) }
        gate.complete(Unit)
        awaitAll(first, second)
        assertEquals(1, calls)
    }

    @Test fun failedCreationIsRemovedOnRestart() = runBlocking {
        val broken = runtime { error("build") }
        assertTrue(runCatching { broken.create("a") }.isFailure)
        assertTrue(broken.entries.value.isEmpty())
        runtime().bootstrap()
        assertEquals(1, cleared.size)
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun unreadableMetadataIsPreserved() = runBlocking {
        val id = UUID.randomUUID()
        val dir = folder.newFolder(id.toString())
        dir.resolve("file").writeText("important")
        assertTrue(runtime().bootstrap().unreadable.containsKey(id))
        assertTrue(dir.exists())
    }

    @Test fun failedMarkerWriteReopensContext() = runBlocking {
        val runtime = runtime()
        val item = runtime.create("a")
        val context = item.instance!!.context
        val marker = context.directory.parentFile!!.resolve("pending")
        marker.mkdir()
        assertTrue(runCatching { runtime.retire(item.id) }.isFailure)
        assertEquals(42, context.task { 42 }!!.await())
        marker.delete()
        runtime.retire(item.id)
    }

    @Test fun cancellationDuringDrainReopensContext() = runBlocking {
        val runtime = runtime()
        val item = runtime.create("a")
        val context = item.instance!!.context
        val draining = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        context.task {
            try {
                awaitCancellation()
            } finally {
                draining.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
        }
        val attempt = launch { runtime.retire(item.id) }
        draining.await()
        assertNull(context.task { fail() })
        attempt.cancel()
        release.complete(Unit)
        attempt.join()
        assertEquals(Entry.Phase.Running, item.phase.value)
        assertEquals(42, context.task { 42 }!!.await())
        runtime.retire(item.id)
    }

    @Test fun cancellationAfterMarkNeverRestoresSession() = runBlocking {
        val runtime = runtime()
        val item = runtime.create("a")
        item.instance!!.stop = { throw CancellationException() }
        assertTrue(runCatching { runtime.retire(item.id) }.isFailure)
        assertEquals(Entry.Phase.ShutdownFailed, item.phase.value)
        val restart = runtime()
        restart.bootstrap()
        assertTrue(restart.entries.value.isEmpty())
        assertEquals(listOf("test+${item.id}"), cleared)
    }
}
