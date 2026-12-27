plugins {
    id("com.android.application")
}

android {
    namespace = "com.rideledger"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "com.rideledger"
        minSdk = 26
        targetSdk = 35
        versionCode = 40
        versionName = "0.2.22"
    }

    signingConfigs {
        create("testing") {
            storeFile = rootProject.file("signing/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            if (rootProject.file("signing/debug.keystore").isFile) {
                signingConfig = signingConfigs.getByName("testing")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Match scripts/android-qr-core.ps1. Keep the full library off the app classpath.
val zxingCore by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val zxingQrJar by tasks.registering(Jar::class) {
    archiveFileName.set("zxing-qr-3.5.4.jar")
    from(zxingCore.elements.map { zipTree(it.single().asFile) })
    include("com/google/zxing/*.class", "com/google/zxing/common/**/*.class", "com/google/zxing/qrcode/**/*.class")
    exclude("com/google/zxing/MultiFormat*.class")
}

dependencies {
    zxingCore("com.google.zxing:core:3.5.4")
    implementation(files(zxingQrJar))
}

