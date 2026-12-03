plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.aovisual.tether"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.aovisual.tether"
        minSdk = 29
        targetSdk = 34
        versionCode = 9
        versionName = "2.2.0"
    }

    // Clé de signature fixe : les mises à jour s'installent par-dessus l'ancienne version.
    signingConfigs {
        create("shared") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("shared")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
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

dependencies {
    // Envoi vers le client : FTP / FTPS (commons-net) et SFTP (JSch)
    implementation("commons-net:commons-net:3.10.0")
    implementation("com.github.mwiede:jsch:0.2.20")
}
