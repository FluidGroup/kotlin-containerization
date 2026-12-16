plugins {
    `maven-publish`
    id("com.android.library") version "9.1.1"
}

group = "io.vergegroup"
version = "0.1.0"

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
        }
    }
}
