plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.utter.voice"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.utter.voice"
        minSdk = 28
        targetSdk = 35
        // On GitHub, every build gets the next number automatically, so the app can
        // tell when a newer version is available.
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "0").toInt()
        versionCode = 100 + run
        versionName = "1.$run"

        // Whisper's native code is built for 64-bit ARM phones (practically all phones since ~2017).
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    // One fixed key, kept in the repo (the owner chose this), so every build installs
    // as an update over the previous one.
    signingConfigs {
        create("utter") {
            storeFile = file("utter-release.jks")
            storePassword = "utterkeystore"
            keyAlias = "utter"
            keyPassword = "utterkeystore"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("utter")
        }
        debug {
            signingConfig = signingConfigs.getByName("utter")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = true
    }
}
