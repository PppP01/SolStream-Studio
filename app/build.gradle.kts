/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 */

import java.io.File
import java.util.Base64
import org.gradle.api.GradleException
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreBase64 = System.getenv("SIGNING_KEY_BASE64")?.trim()
val keystoreStorePass = System.getenv("SIGNING_STORE_PASSWORD")?.trim()
val keystoreKeyAlias = System.getenv("SIGNING_KEY_ALIAS")?.trim()
val keystoreKeyPass = System.getenv("SIGNING_KEY_PASSWORD")?.trim()
val requestedNdkVersion = System.getenv("SOL_NDK_VERSION")?.trim().orEmpty().ifBlank { "28.2.13676358" }
val isPullRequestEvent = System.getenv("GITHUB_EVENT_NAME")?.trim() == "pull_request"
val requireXiphRnnoise = System.getenv("SOL_REQUIRE_XIPH_RNNOISE")?.equals("true", ignoreCase = true) == true ||
    System.getenv("GITHUB_ACTIONS")?.equals("true", ignoreCase = true) == true

val hasReleaseKeystore = !keystoreBase64.isNullOrBlank() &&
    !keystoreStorePass.isNullOrBlank() &&
    !keystoreKeyAlias.isNullOrBlank() &&
    !keystoreKeyPass.isNullOrBlank()

gradle.taskGraph.whenReady {
    val requestsReleaseApk = allTasks.any { task ->
        task.name.contains("Release") &&
            (task.name.startsWith("assemble") ||
                task.name.startsWith("bundle") ||
                task.name.startsWith("package"))
    }
    if (requestsReleaseApk && !hasReleaseKeystore && !isPullRequestEvent) {
        throw GradleException(
            "Release signing credentials are missing! Set SIGNING_KEY_BASE64, " +
                "SIGNING_STORE_PASSWORD, SIGNING_KEY_ALIAS, and SIGNING_KEY_PASSWORD in GitHub Secrets."
        )
    }
}

android {
    namespace = "com.solgaming.solstreamstudio"
    compileSdk = 37
    ndkVersion = requestedNdkVersion

    defaultConfig {
        applicationId = "com.solgaming.solstreamstudio"
        minSdk = 29
        targetSdk = 36
        versionCode = 25
        versionName = "1.7.1"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=none",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DSOL_REQUIRE_XIPH_RNNOISE=${if (requireXiphRnnoise) "ON" else "OFF"}"
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                val ksFile = File(
                    System.getProperty("java.io.tmpdir"),
                    "solstream-release-signing.jks"
                )
                ksFile.parentFile?.mkdirs()
                ksFile.writeBytes(Base64.getMimeDecoder().decode(keystoreBase64))
                ksFile.deleteOnExit()
                storeFile = ksFile
                storePassword = keystoreStorePass
                keyAlias = keystoreKeyAlias
                keyPassword = keystoreKeyPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                // Packages lightweight symbol table into Play Store .aab for native crash reports
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                signingConfig = signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    lint {
        checkReleaseBuilds = true
        abortOnError = true
        warningsAsErrors = false
        disable += setOf(
            "SetTextI18n",
            "HardcodedText",
            "ClickableViewAccessibility",
            "UseCompoundDrawables",
            "Overdraw",
            "GradleDependency",
            "NewerVersionAvailable",
            "OldTargetApi"
        )
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { test ->
            test.testLogging {
                exceptionFormat = TestExceptionFormat.FULL
                showExceptions = true
                showCauses = true
                showStackTraces = true
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.github.pedroSG94.RootEncoder:library:2.8.2")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.biometric:biometric:1.4.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
}
