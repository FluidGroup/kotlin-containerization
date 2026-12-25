plugins {
    `maven-publish`
    signing
    id("com.android.library") version "9.1.1"
    id("org.jetbrains.dokka") version "2.3.0"
}

group = "io.vergegroup"
version = "0.1.1"

val projectUrl = "https://github.com/FluidGroup/kotlin-containerization"

android {
    namespace = "io.vergegroup.containerization"
    compileSdk = 36
    publishing { singleVariant("release") { withSourcesJar() } }
    defaultConfig { minSdk = 26 }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}

dokka {
    dokkaPublications.html { offlineMode.set(true) }
}

val javadocJar by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
    from(tasks.dokkaGeneratePublicationHtml.flatMap { it.outputDirectory })
}

// Include the MIT notice in each distributed archive, outside the compiled classes.
tasks.withType<Zip>().configureEach {
    if (this is Jar || name == "bundleReleaseAar") {
        from(rootProject.file("LICENSE")) { into("META-INF") }
    }
}

publishing {
    repositories {
        maven {
            name = "build"
            url = uri(layout.buildDirectory.dir("repository"))
        }
    }
    publications {
        register<MavenPublication>("release") {
            afterEvaluate { from(components["release"]) }
            artifact(javadocJar)
            pom {
                name.set("Containerization for Android")
                description.set("Isolated Android sessions with per-session storage and coroutine lifecycles.")
                url.set(projectUrl)
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/license/mit/")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("FluidGroup")
                        name.set("Fluid Group")
                        url.set("https://github.com/FluidGroup")
                    }
                }
                scm {
                    url.set(projectUrl)
                    connection.set("scm:git:$projectUrl.git")
                    developerConnection.set("scm:git:ssh://git@github.com/FluidGroup/kotlin-containerization.git")
                    tag.set(project.version.toString())
                }
            }
        }
    }
}

// Sign only the selected version's Maven files. Local publication never needs a key.
val releasePath = "${group.toString().replace('.', '/')}/$name/$version"
val coordinates = "$name-$version"
val releaseFiles = listOf(".aar", ".pom", ".module", "-sources.jar", "-javadoc.jar")
    .map { "$releasePath/$coordinates$it" }
val repository = layout.buildDirectory.dir("repository")

signing {
    useInMemoryPgpKeys(
        providers.environmentVariable("CENTRAL_SIGNING_KEY").orNull,
        providers.environmentVariable("CENTRAL_SIGNING_PASSWORD").orNull,
    )
}

val signCentral by tasks.registering(Sign::class) {
    dependsOn("publishReleasePublicationToBuildRepository")
    sign(*releaseFiles.map { repository.get().file(it).asFile }.toTypedArray())
}

tasks.register<Zip>("centralBundle") {
    group = "publishing"
    description = "Build a signed bundle for manual upload to the Central Portal."
    dependsOn(signCentral)
    archiveFileName.set("$coordinates-central.zip")
    destinationDirectory.set(layout.buildDirectory.dir("central"))
    from(repository) {
        val suffixes = listOf("", ".asc", ".md5", ".sha1", ".sha256", ".sha512")
        include(releaseFiles.flatMap { file -> suffixes.map { file + it } })
    }
}
