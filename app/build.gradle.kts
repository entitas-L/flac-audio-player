import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.flacromaji"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.flacromaji"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildFeatures {
        compose = true
    }

    signingConfigs {
        create("release") {
            val keystorePropertiesFile = rootProject.file("release.properties")
            val properties = Properties()
            if (keystorePropertiesFile.isFile) {
                FileInputStream(keystorePropertiesFile).use { properties.load(it) }
            }
            val storePath = properties.getProperty("storeFile")?.trim()
            val password = properties.getProperty("storePassword")?.trim()
            val alias = properties.getProperty("keyAlias")?.trim()
            val keyPass = properties.getProperty("keyPassword")?.trim()
            val keystore = storePath?.takeIf { it.isNotEmpty() }?.let { rootProject.file(it) }

            if (keystore?.isFile == true &&
                !password.isNullOrEmpty() &&
                !alias.isNullOrEmpty() &&
                !keyPass.isNullOrEmpty()
            ) {
                storeFile = keystore
                storePassword = password
                keyAlias = alias
                keyPassword = keyPass
            } else {
                initWith(getByName("debug"))
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.session)

    implementation(libs.androidx.palette.ktx)
    implementation(libs.androidx.collection.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json)
}
