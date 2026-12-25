package io.vergegroup.containerization

import java.io.*
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.*

/** Cleanup and configuration failures by container ID from [ContainerRuntime.bootstrap]. */
data class BootstrapReport(
    val removalFailures: Map<UUID, Exception>,
    val unreadable: Map<UUID, Exception>,
)

internal class ContainerStore<C>(
    private val root: File,
    private val codec: ConfigurationCodec<C>,
    private val clearPreferences: (UUID) -> Unit,
) {
    fun data(id: UUID) = root.resolve(id.toString()).resolve("data")
    private fun marker(id: UUID) = root.resolve(id.toString()).resolve("pending")

    // The same marker covers interrupted creations and committed retirements.
    fun prepare(id: UUID, configuration: C, createdAt: Long) {
        Files.createDirectories(root.toPath())
        val dir = root.resolve(id.toString())
        Files.createDirectory(dir.toPath())
        mark(id)
        Files.createDirectory(data(id).toPath())
        FileOutputStream(dir.resolve("metadata")).use { file ->
            val output = DataOutputStream(file)
            output.writeLong(createdAt)
            output.write(codec.encode(configuration))
            file.fd.sync()
        }
    }

    fun commitCreation(id: UUID) = Files.delete(marker(id).toPath())
    fun mark(id: UUID) {
        Files.createFile(marker(id).toPath())
    }

    suspend fun restore(
        used: Set<UUID>,
        beforeRemoving: suspend (UUID) -> Unit,
        load: (UUID, C, Long) -> Unit,
    ): BootstrapReport {
        val failures = mutableMapOf<UUID, Exception>()
        val unreadable = mutableMapOf<UUID, Exception>()
        Files.createDirectories(root.toPath())
        for (dir in root.listFiles() ?: throw IOException("Cannot list $root")) {
            currentCoroutineContext().ensureActive()
            val id = runCatching { UUID.fromString(dir.name) }.getOrNull() ?: continue
            if (id.toString() != dir.name || id in used || !dir.isDirectory || Files.isSymbolicLink(dir.toPath())) continue
            val pending = marker(id)
            if (pending.exists()) {
                try {
                    beforeRemoving(id)
                    clearPreferences(id)
                    // Never follow links in app data. Keep the marker until deletion succeeds.
                    Files.walk(dir.toPath()).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach {
                            if (it != dir.toPath() && it != pending.toPath()) Files.delete(it)
                        }
                    }
                    Files.delete(pending.toPath())
                    Files.delete(dir.toPath())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures[id] = e
                }
            } else {
                try {
                    if (dir.list()?.isEmpty() == true) {
                        Files.delete(dir.toPath())
                        continue
                    }
                    DataInputStream(dir.resolve("metadata").inputStream()).use {
                        val createdAt = it.readLong()
                        val config = codec.decode(it.readBytes())
                        Files.createDirectories(data(id).toPath())
                        load(id, config, createdAt)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    unreadable[id] = e
                }
            }
        }
        return BootstrapReport(failures, unreadable)
    }
}
