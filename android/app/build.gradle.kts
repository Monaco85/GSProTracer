plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val cameraVersion = providers.gradleProperty("connectorVersionCode").orElse("2").get().toInt()
val unsignedBuild = providers.gradleProperty("connectorUnsignedBuild").orNull == "true"

val keystorePath = System.getenv("GOLF_CAMERA_KEYSTORE")
val keystorePassword = System.getenv("GOLF_CAMERA_KEYSTORE_PASSWORD")
val hasReleaseKey = !keystorePath.isNullOrBlank() && file(keystorePath).exists() && !keystorePassword.isNullOrBlank()

android {
    namespace = "de.gsprotracer.cam"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.gsprotracer.cam.connector"
        minSdk = 29
        targetSdk = 35
        versionCode = cameraVersion
        versionName = "1.0.$cameraVersion"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keystorePath!!)
                storeType = "pkcs12"
                storePassword = keystorePassword
                keyAlias = "connector-camera"
                keyPassword = keystorePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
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

tasks.matching { it.name == "packageRelease" }.configureEach {
    doFirst {
        check(hasReleaseKey || unsignedBuild) {
            "Set the existing camera signing key or explicitly request an unsigned build for external signing."
        }
    }
}

dependencies {
    // Kamera/Netz nur mit Android-Framework; core nur fuer FileProvider (In-App-Update)
    implementation("androidx.core:core-ktx:1.13.1")
}
