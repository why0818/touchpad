val APP_VERSION = "1.2.10"

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.qoder.touchpad.phone"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.qoder.touchpad.phone"
        minSdk = 26
        targetSdk = 33
        versionCode = 22
        versionName = APP_VERSION
    }

    signingConfigs {
        create("touchpad") {
            storeFile = rootProject.file("keystore/touchpad.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("touchpad")
        }
        release {
            signingConfig = signingConfigs.getByName("touchpad")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val fileName = if (variant.buildType == "debug") "TouchpadPhone-v${APP_VERSION}.apk" else "TouchpadPhone-v${APP_VERSION}-release.apk"
            (output as com.android.build.api.variant.impl.VariantOutputImpl).outputFileName.set(fileName)
        }
    }
}
