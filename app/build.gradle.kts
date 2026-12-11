import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "jiannlee22.funnytool"
    compileSdk = 35
    ndkVersion = "29.0.14206865"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }

    defaultConfig {
        applicationId = "jiannlee22.funnytool"
        minSdk = 26
        targetSdk = 35
        versionCode = providers.gradleProperty("releaseVersionCode").orElse("1020").get().toInt()
        versionName = providers.gradleProperty("releaseVersion").orElse("0.2.9").get()
    }
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = false
        }
    }
    val signingValues = listOf("ANDROID_KEYSTORE_PATH", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")
        .map { System.getenv(it) }
    val suppliedSigningValues = signingValues.count { !it.isNullOrBlank() }
    require(suppliedSigningValues == 0 || suppliedSigningValues == 4) { "Provide all four ANDROID signing variables, or none." }
    val localSigningFile = rootProject.file(".signing/signing.properties")
    val resolvedSigning = if (suppliedSigningValues == 4) {
        val rawPath = signingValues[0]!!.trim()
        val resolvedPath = if (file(rawPath).isAbsolute) rawPath else rootProject.file(rawPath).path
        listOf(resolvedPath, signingValues[1]!!, signingValues[2]!!.trim(), signingValues[3]!!)
    } else if (localSigningFile.isFile) {
        val props = Properties().apply { localSigningFile.inputStream().use(::load) }
        val values = listOf("storeFile", "storePassword", "keyAlias", "keyPassword").map { props.getProperty(it)?.trim().orEmpty() }
        require(values.all { it.isNotEmpty() }) { ".signing/signing.properties must define storeFile, storePassword, keyAlias, and keyPassword." }
        listOf(rootProject.file(values[0]).path, values[1], values[2], values[3])
    } else null
    val hasReleaseSigning = resolvedSigning != null && file(resolvedSigning[0]).isFile
    signingConfigs {
        create("release") {
            if (resolvedSigning != null) {
                storeFile = file(resolvedSigning[0])
                storePassword = resolvedSigning[1]
                keyAlias = resolvedSigning[2]
                keyPassword = resolvedSigning[3]
                if (resolvedSigning[0].endsWith(".p12", ignoreCase = true)) storeType = "PKCS12"
            }
        }
    }
    gradle.taskGraph.whenReady {
        val releasing = allTasks.any { it.project == project && it.name in setOf("packageRelease", "assembleRelease", "bundleRelease") }
        if (releasing && !hasReleaseSigning) {
            throw GradleException("Private release signing is required: configure ANDROID_* env vars or .signing/signing.properties.")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }
    buildFeatures { compose = true; buildConfig = true; aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.savedstate:savedstate-ktx:1.3.0")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
