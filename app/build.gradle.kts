import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val gitShortHash: String = providers.exec {
    commandLine("git", "rev-parse", "--short", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim() }.orElse("unknown").get().ifBlank { "unknown" }

// Release version comes from the git tag (vMAJOR.MINOR.PATCH, optionally with a -suffix).
// Local/CI builds off a tag fall back to a dev marker so Gradle still configures.
val tagRef: String = (System.getenv("GITHUB_REF_NAME") ?: providers.exec {
    commandLine("git", "describe", "--tags", "--exact-match")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim() }.orElse("").get()).trim()

val semverRegex = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-[0-9A-Za-z.-]+)?$""")
val semverMatch = semverRegex.matchEntire(tagRef)

val resolvedVersionName: String = semverMatch?.value?.removePrefix("v") ?: "0.1.0-dev"
// Encode as MAJOR*10000 + MINOR*100 + PATCH so semver order matches numeric order.
// Caps at 99.99.99 per field, which is more than enough for a Fire TV sideload app.
val resolvedVersionCode: Int = semverMatch?.let {
    val (major, minor, patch) = it.destructured
    major.toInt() * 10_000 + minor.toInt() * 100 + patch.toInt()
} ?: 1

// UTC so builds from different timezones still produce a comparable string. Read once at
// configuration time so the APK bakes in the actual build moment, not the run moment.
val buildDate: String = SimpleDateFormat("yyyy-MM-dd").apply {
    timeZone = TimeZone.getTimeZone("UTC")
}.format(Date())

android {
    namespace = "com.intec.immichfire"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.intec.immichfire"
        minSdk = 24
        targetSdk = 35
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
        buildConfigField("String", "GIT_COMMIT", "\"$gitShortHash\"")
        buildConfigField("String", "BUILD_DATE", "\"$buildDate\"")
    }

    val keystoreFile = System.getenv("SIGNING_KEYSTORE_PATH")?.let { file(it) }
    val keystorePassword = System.getenv("SIGNING_KEYSTORE_PASSWORD")
    val keyAlias = System.getenv("SIGNING_KEY_ALIAS")
    val keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
    val hasSigningConfig = keystoreFile?.exists() == true &&
        !keystorePassword.isNullOrBlank() &&
        !keyAlias.isNullOrBlank() &&
        !keyPassword.isNullOrBlank()

    if (hasSigningConfig) {
        signingConfigs {
            create("release") {
                storeFile = keystoreFile
                storePassword = keystorePassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasSigningConfig) {
                signingConfig = signingConfigs.getByName("release")
            }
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
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    lint {
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.tv.foundation)
    implementation(libs.androidx.tv.material)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.retrofit.core)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp.core)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    implementation(libs.androidx.datastore.preferences)

    implementation(libs.nanohttpd)
    implementation(libs.zxing.core)
    implementation(libs.jmdns)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
