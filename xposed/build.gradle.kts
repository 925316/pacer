plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.jetbrains.kotlin.android)
}

android {
    namespace = "org.pacer.hook"
    compileSdk = 36

    // Native global-sensor injector (libpacer_sensor.so). Built per-ABI; only arm64-v8a ships
    // (the device pool + this build target). shadowhook is vendored under
    // src/main/jniLibs/arm64-v8a and dlopen'd at runtime.
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 26
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
    implementation(project(":core-motion"))
    testImplementation(libs.junit)
}

// The contract test prints the platform surface it probes; without this Gradle
// swallows it and the report never reaches the CI log.
tasks.withType<Test> {
    testLogging {
        showStandardStreams = true
    }
}
