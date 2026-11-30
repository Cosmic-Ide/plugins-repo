plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "org.cosmicide.plugins.dart"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "org.cosmicide.plugins.dart"
        minSdk = 28
        targetSdk = 37
        versionCode = 2
        versionName = "1.1.0"

        externalNativeBuild {
            cmake {
                abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            }
        }
    }

    externalNativeBuild {
        cmake {
            version = "4.1.2"
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    ndkVersion = "30.0.16248370"

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo.include = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions += "environment"
    productFlavors {
        create("dev") {
            dimension = "environment"
        }
        create("prod") {
            dimension = "environment"
            isDefault = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly("org.invokevirtual.cosmicide:ide-api:3.0.1-SNAPSHOT")
    compileOnly(files("../../../Cosmic-IDE/core/editor/build/outputs/aar/editor-debug.aar"))
    compileOnly(kotlin("stdlib"))
}

configurations.named("implementation") {
    withDependencies {
        removeIf {
            it.group == "org.jetbrains.kotlin" && it.name == "kotlin-stdlib"
        }
    }
}
