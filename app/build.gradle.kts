import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

/**
 * Where the signing key comes from.
 *
 * The key is deliberately NOT in this repository — it is public, and anyone
 * holding the key could sign an "update" for the installed app. It is supplied
 * at build time instead, from either:
 *   - environment variables (what CI uses, from repository secrets), or
 *   - local.properties on the machine doing the build.
 *
 *   NLIST_KEYSTORE           / nlist.keystore          absolute path to the .keystore
 *   NLIST_KEYSTORE_PASSWORD  / nlist.keystore.password
 *   NLIST_KEY_ALIAS          / nlist.key.alias         (default: nlist)
 *   NLIST_KEY_PASSWORD       / nlist.key.password
 *
 * With no key present the build still works, using the normal debug key, so a
 * fresh clone builds without any setup. That fallback APK cannot install over
 * an already-installed build though, which is the whole reason the release key
 * exists.
 */
val localProperties = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun signingValue(envName: String, propertyName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: localProperties.getProperty(propertyName)?.takeIf { it.isNotBlank() }

val releaseStoreFile: File? = signingValue("NLIST_KEYSTORE", "nlist.keystore")
    ?.let { File(it) }
    ?.takeIf { it.exists() }

android {
    namespace = "com.notesapp.offline"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.notesapp.offline"
        minSdk = 26
        targetSdk = 34
        // Bump versionCode by one for every build that gets installed — it is
        // what lets Android treat the new APK as an update instead of
        // refusing it or treating it as a downgrade.
        versionCode = 2
        versionName = "1.1"
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("nlist") {
                storeFile = releaseStoreFile
                storePassword = signingValue("NLIST_KEYSTORE_PASSWORD", "nlist.keystore.password")
                keyAlias = signingValue("NLIST_KEY_ALIAS", "nlist.key.alias") ?: "nlist"
                keyPassword = signingValue("NLIST_KEY_PASSWORD", "nlist.key.password")
            }
        }

        val rootDebugKeystore = file("${rootDir}/debug.keystore")
        if (rootDebugKeystore.exists()) {
            getByName("debug") {
                storeFile = rootDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseStoreFile != null) signingConfig = signingConfigs.getByName("nlist")
        }
        debug {
            // Signing debug builds with the same stable key is what makes the
            // APK the CI publishes install over the previous one. Without the
            // key this stays the ordinary debug key.
            if (releaseStoreFile != null) signingConfig = signingConfigs.getByName("nlist")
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
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

configurations.all {
    // Belt-and-suspenders: force every androidx.compose.* artifact onto the
    // BOM-managed version so nothing on the classpath can drag in a stale
    // Foundation/UI jar and cause ABI mismatches during compilation.
    resolutionStrategy.eachDependency {
        if (requested.group == "androidx.compose.foundation" || requested.group == "androidx.compose.ui") {
            useVersion("1.7.3")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.activity:activity-compose:1.9.2")

    implementation(platform("androidx.compose:compose-bom:2024.09.02"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    // Only needed for the drawing screen's undo/redo icons — the core set
    // bundled with material3 doesn't include them.
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
