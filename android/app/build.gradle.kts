import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.penny.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.penny.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        // Backend slice 1: blank = all-fake demo world (CI, e2e); set
        // `penny.apiUrl` in local.properties or -Ppenny.apiUrl=… to connect
        // a DEBUG build's expenses + income to backend/penny_api. Release
        // builds never pick up a developer's local URL.
        debug {
            buildConfigField("String", "PENNY_API_URL", "\"${pennyApiUrl()}\"")
        }
        release {
            isMinifyEnabled = false
            buildConfigField("String", "PENNY_API_URL", "\"\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        // Existing warnings are baselined; new lint errors fail lintDebug.
        baseline = file("lint-baseline.xml")
    }
}

// CI's android-unit job runs `./gradlew test assembleDebug` (ci.yml); attaching
// lintDebug to assembleDebug keeps local, run.sh and CI verification identical.
tasks.matching { it.name == "assembleDebug" }.configureEach {
    dependsOn("lintDebug")
}

fun pennyApiUrl(): String {
    val local = Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { local.load(it) }
    val url = ((findProperty("penny.apiUrl") as String?) ?: local.getProperty("penny.apiUrl", "")).trim()
    require(url.isEmpty() || Regex("""https?://[^\s"\\]+""").matches(url)) {
        "penny.apiUrl must be blank or an http(s) URL without spaces, quotes or backslashes, got '$url'"
    }
    return url
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended") // 007: Flutter icon set stand-ins
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    // Slice 008: network images (news carousel, profile picture).
    implementation("io.coil-kt:coil-compose:2.7.0")
    // Slice 010: lesson markdown (flutter_markdown stand-in).
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.27.0")
    // Slice 006: app shell navigation (Flutter named routes).
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // Slice 002: API client stack (orchestrator decision, ledger 2026-11-17).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")

    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    // Backend slice 1: main-safety of ExpenseService on a real device.
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
