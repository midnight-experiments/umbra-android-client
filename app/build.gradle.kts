// The app: the screens (Jetpack Compose) and the app's model over the `wallet` library. The default servers are a build's
// (`UMBRA_DEFAULT_SERVER`, `UMBRA_DEFAULT_NODE` in the environment or as Gradle properties), as the iOS app's come from
// its build settings; by default the public Preprod servers over TLS, as there.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
}

fun setting(name: String, default: String): String =
    (project.findProperty(name) as String?) ?: System.getenv(name) ?: default

android {
    namespace = "umbra.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "local.umbradb.pirwallet"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The Rust library is built for these two; JNA's archive brings 32-bit and other ABIs it would otherwise package.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        buildConfigField("String", "UMBRA_DEFAULT_SERVER", "\"${setting("UMBRA_DEFAULT_SERVER", "https://preprod-umbradb.zkdojo.com")}\"")
        buildConfigField("String", "UMBRA_DEFAULT_NODE", "\"${setting("UMBRA_DEFAULT_NODE", "wss://preprod-rpc.zkdojo.com")}\"")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        // The JNA archive's own copies of its licence files.
        resources.excludes += listOf("META-INF/AL2.0", "META-INF/LGPL2.1")
    }
    // The screens' tests on the JVM: Robolectric runs the activity and Compose's test rule drives it
    // (`src/test/kotlin/umbra/app/`), on SDK 34 (its SDK 35 needs Java 21) at an iPhone 13's size
    // (`src/test/resources/robolectric.properties`), with its native graphics so text is measured as on a device. The
    // host build of the Rust library and JNA's desktop jar are on their classpath, as the wallet's tests have them
    // (`wallet/src/test/resources/darwin-aarch64/`): the fixture wallets derive their keys with it.
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "3g"
            it.systemProperty("robolectric.graphicsMode", "NATIVE")
            it.testLogging {
                events("failed", "skipped")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }
    sourceSets { getByName("test").resources.srcDir("../wallet/src/test/resources") }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":wallet"))
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("net.java.dev.jna:jna:5.15.0@aar")
    // The Test buttons' requests (`AddressTests`) and the local-address check read addresses as OkHttp does.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // The dApp modal's WebView: the connector's script at each document's start and its message listener (spec 00104,
    // Part 4), which the platform's `WebView` gives no API for.
    implementation("androidx.webkit:webkit:1.12.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    // JNA's desktop jar, for the host build of the Rust library in the screens' tests.
    testImplementation("net.java.dev.jna:jna:5.15.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
}
