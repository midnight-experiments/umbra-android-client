// The wallet's library: the Rust library's UniFFI Kotlin bindings and `libps_client.so` (copied in by
// scripts/build-library.sh, not committed), UmbraDB's private-sync client (`umbra.client`) and the wallet
// (`umbra.wallet`). The tests on the JVM load the host build of the Rust library through JNA
// (`src/test/resources/darwin-aarch64/`, copied in too) and read UmbraDB's client vectors from `vendor/umbradb/`.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "umbra.wallet"
    compileSdk = 35
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // `src/sharedTest/` holds the tests that run both on the JVM (the host library) and on a device (the library of its
    // ABI); each test source set gives its own `VectorFiles`. A device reads the vectors from the test package's assets.
    sourceSets {
        getByName("test").java.srcDir("src/sharedTest/kotlin")
        getByName("androidTest").java.srcDir("src/sharedTest/kotlin")
        getByName("androidTest").assets.srcDir(rootProject.file("vendor/umbradb/test/private-sync/vectors"))
    }
    testOptions {
        unitTests.all {
            it.systemProperty("umbradb.vectors", rootProject.file("vendor/umbradb/test/private-sync/vectors").path)
            it.maxHeapSize = "2g"
            it.systemProperty("umbra.material", System.getenv("UMBRA_MATERIAL") ?: "")
            it.testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
        }
    }
}

kotlin { jvmToolchain(17) }

// JNA: the Android archive (its native dispatch for the ABIs) in the library; the desktop jar (the host's dispatch)
// in the tests on the JVM.
val jna = "5.15.0"
dependencies {
    implementation("net.java.dev.jna:jna:$jna@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("net.java.dev.jna:jna:$jna")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

// The command-line sync (`umbra.sync`, in the test sources: a port of the iOS wallet's `umbra-sync`) runs on this
// Mac's JVM with the host library. This task compiles it and writes its classpath, which scripts/umbra-sync.sh hands
// to `java`, so the program, not Gradle, reads the wallet's secret from the environment.
tasks.register("umbraSyncClasspath") {
    val classpath = tasks.named<Test>("testDebugUnitTest").map { it.classpath }
    val out = layout.buildDirectory.file("umbra-sync.classpath")
    dependsOn(classpath)
    outputs.file(out)
    outputs.upToDateWhen { false }
    doLast { out.get().asFile.writeText(classpath.get().files.joinToString(File.pathSeparator)) }
}
