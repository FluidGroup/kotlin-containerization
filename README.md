# Containerization for Android

Run multiple sessions in one Android app. Each session has its own directory,
SharedPreferences and coroutine jobs. Activities can share the same instance
by asking the application runtime for its UUID.

See also [swift-containerization](https://github.com/FluidGroup/swift-containerization).

## Install from Maven Central

The first Central release is in preparation. Use [the Git tag](#install-from-git)
until the version is listed on [Maven Central](https://central.sonatype.com/artifact/io.vergegroup/containerization).
Once published, use `google()` and `mavenCentral()` in your repository settings
and add the binary dependency to your Android module:

```kotlin
dependencies {
    implementation("io.vergegroup:containerization:0.1.1")
}
```

Remove any `sourceControl` mapping for this module when switching to the AAR.
The Android minimum is API 26 for both installation methods.

## Install from Git

The library requires Android 8.0 (API 26) or later. Add this block to the
app's `settings.gradle.kts`. Keep Google and Maven Central configured for
Android and Kotlin dependencies.

```kotlin
sourceControl {
    gitRepository(uri("https://github.com/FluidGroup/kotlin-containerization.git")) {
        producesModule("io.vergegroup:containerization")
    }
}
```

Gradle checks out the matching Git tag and builds the library from source.
Gradle 9.3.1 disables the configuration cache when using source dependencies.

In the app module's build.gradle.kts:

```kotlin
dependencies {
    implementation("io.vergegroup:containerization:0.1.0")
}
```

## Build from a checkout

Use JDK 21 and Android SDK 36. Set ANDROID_HOME or add sdk.dir to local.properties.

```sh
./gradlew test lintDebug assembleRelease
```

To use a local Maven repository instead, run
`./gradlew publishReleasePublicationToBuildRepository` and add
`containerization/build/repository` to your app's repositories using its
absolute path. Omit the sourceControl block in this case.

See [Publishing a release](RELEASING.md) to sign, validate and stage a Central bundle.

## Usage

```kotlin
import android.content.Context
import io.vergegroup.containerization.*

object EnvironmentCodec : ConfigurationCodec<String> {
    override fun encode(configuration: String) = configuration.encodeToByteArray()
    override fun decode(bytes: ByteArray) = bytes.decodeToString()
}

class Session(val context: ContainerContext<String>) : ContainerInstance {
    override suspend fun start() {
        // Restore the account. Use context.directory for private files.
    }

    fun checkIn() = context.task("check-in", TaskMode.DiscardIfBusy) {
        context.ifActive {
            context.preferences.edit().putLong("lastVisit", System.currentTimeMillis()).apply()
        }
    }

    override suspend fun shutdown() {
        // Close databases and erase external credentials. Allow retries.
    }
}

fun makeRuntime(app: Context) =
    ContainerRuntime(app, "com.example.sessions", EnvironmentCodec, factory = ::Session)

suspend fun example(runtime: ContainerRuntime<String, Session>) {
    val report = runtime.bootstrap { id ->
        // Erase any remaining external credentials for id, even after a crash.
    }
    check(report.unreadable.isEmpty() && report.removalFailures.isEmpty())
    val entry = runtime.entries.value.firstOrNull() ?: runtime.create("production")
    val session = runtime.instance(entry.id)
    session.checkIn()?.await()
    val fresh = runtime.replace(entry.id)
    runtime.retire(fresh.id)
}
```

Keep one runtime per namespace and private root directory in a single app process.
Call bootstrap at launch. It restores metadata and defers instance creation until
first use. Observe entries and each entry's phase as StateFlows. Configuration
is stored as supplied by the codec. Keep secrets out of it.

The factory, start, shutdown and task bodies run on the main dispatcher.
Move blocking work to Dispatchers.IO. The codec and bootstrap cleanup callback
run on IO. Avoid calling lifecycle methods recursively from callbacks.
Task returns a Deferred, or null when admission is closed or busy. Await it
to observe failures. The default key is unique and a repeated explicit key
cancels the previous task by default.

## Logout and recovery

Call retire or replace from outside the session's own jobs. Save changes first.
Retirement rejects new work, cancels and joins admitted tasks, writes a removal
marker and calls shutdown. Concurrent retirees share that attempt. Cancellation
before marking reopens the session with a fresh job. After marking, a shutdown
failure leaves the entry in ShutdownFailed. Retry retire or replace to run
shutdown again. Replacement creates a new UUID with the previous configuration.

The next launch processes marked directories, including interrupted creations.
Cleanup runs before preferences and files are deleted. Make external cleanup
idempotent. Failures appear in removalFailures and are retried on a later
bootstrap. Unreadable configurations remain on disk. A runtime never removes
files for an ID it already used. Android and Swift use separate storage formats.

## License

[MIT License](LICENSE), copyright 2026 Fluid Group.
