plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dd.p4u1.photowall"
    compileSdk = 35

    defaultConfig {
        applicationId = "dd.p4u1.photowall"
        minSdk = 21
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }

    lint {
        abortOnError = true
        checkDependencies = true
    }

    testOptions {
        unitTests.all {
            it.testLogging {
                events("failed")
                showStandardStreams = false
            }
        }
    }
}

dependencies {
    // Camera sensing (PROTOCOL.md): CameraX front-camera analysis + ML Kit's bundled (offline) face model.
    // 1.4.x is the last CameraX line that supports minSdk 21 (newer lines raise it).
    val camerax = "1.4.2"
    //noinspection GradleDependency
    implementation("androidx.camera:camera-core:$camerax")
    //noinspection GradleDependency
    implementation("androidx.camera:camera-camera2:$camerax")
    //noinspection GradleDependency
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("com.google.mlkit:face-detection:16.1.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
