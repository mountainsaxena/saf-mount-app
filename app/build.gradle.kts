plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mountfs.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mountfs.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            // jcifs-ng / bouncycastle ship duplicate metadata; keep first
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt"
            )
            pickFirsts += setOf("META-INF/*.kotlin_module")
        }
    }
}

dependencies {
    // NOTE: UI is framework-only (no AppCompat/Material) so the app can also
    // be built manually with aapt2/kotlinc/d8. See README.

    // SMB2/SMB3 client (network shares)
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.9")
    // USB mass storage via Android USB Host API (FAT32)
    implementation("me.jahnen.libaums:core:0.10.0")
}
