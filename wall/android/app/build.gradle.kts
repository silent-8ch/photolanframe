plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dd.p4u1.photowall"
    compileSdk = 35

    defaultConfig {
        applicationId = "dd.p4u1.photowall"
        minSdk = 19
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
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
