plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "dev.questshelf"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.questshelf"
        minSdk = 29
        // Horizon OS on Quest 3 is based on Android 14.
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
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

    buildFeatures {
        compose = true
    }

    testOptions {
        // Robolectric (screenshot tests) needs the app's merged manifest and resources.
        unitTests.isIncludeAndroidResources = true
    }
}

// The screenshot tests in dev.questshelf.screenshots render the real screens with Robolectric
// and write PNGs here. Declared as an output so deleted or edited images are rendered again.
val screenshotDir = rootProject.layout.projectDirectory.dir("docs/screenshots").asFile
tasks.withType<Test>().configureEach {
    systemProperty("questshelf.screenshotDir", screenshotDir.absolutePath)
    outputs.dir(screenshotDir)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    // Archive helper: an ADB client that connects to the headset's own adbd on 127.0.0.1:5555
    // (Apache-2.0). Built with Kotlin 1.9.20, so its metadata is readable by Kotlin 2.2.10.
    // Its Kotlin BOM and stdlib-jdk8 are left out: they would move the stdlib-jdk7/jdk8 shims this
    // project already gets (1.8.21) to 1.9.20. The project's own Kotlin 2.2.10 stdlib covers them.
    implementation("dev.mobile:dadb:2.0.0") {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-bom")
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
    }
    // The Rookie (VRP) mirror keeps its own list, and every release, in a password-protected 7z, so
    // reading the library means opening 7z: LZMA2 with a 64 MB dictionary, AES-256, an encrypted
    // header, split volumes. commons-compress reads the container, tukaani's xz decodes LZMA2, and
    // both are pure Java at Java 8 bytecode - no native library to build for arm64, no .so in the APK.
    // Measured before choosing (Gate 0, docs/plan-vrp-catalog.md section 1): the mirror's worst case
    // decodes at about 73 MB of heap with no temp file. 1.21 rather than a newer commons-compress
    // because it pulls nothing else in: 1.26.2 also needs commons-io and 1.28 also commons-lang3
    // (Apache-2.0 and public domain). Declaring it matters more than it looks: Android's own platform
    // jar carries a partial `org.apache.commons.compress`, so without this the import resolves and the
    // methods do not - the error says "unresolved reference 'read'", not "no such library".
    implementation("org.apache.commons:commons-compress:1.21")
    implementation("org.tukaani:xz:1.10")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")

    // Screenshot tests: render the real Compose screens on the JVM and save them as PNG.
    testImplementation(platform("androidx.compose:compose-bom:2025.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.82.0")
}
