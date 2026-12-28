import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use(::load)
}

fun signingValue(property: String, env: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() }
        ?: keystoreProperties.getProperty(property)?.takeIf { it.isNotBlank() }

android {
    namespace = "eu.nosini.unifiedshim"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "eu.nosini.unifiedshim"
        // Private space is API 35; the owner side runs fine lower. 29 keeps the
        // owner side broadly compatible while loopback TCP + FGS are available.
        minSdk = 29
        targetSdk = 35
        versionCode = 8
        versionName = "0.7.0"
    }

    signingConfigs {
        // Self-signed key for sideloading. Both profiles must run the same
        // release-signed APK — the cross-profile auth handshake includes the
        // signing certificate, so debug- and release-signed copies won't pair.
        // CI builds the APK unsigned and signs it in a separate job. Local builds
        // read the gitignored keystore.properties, with SIGNING_* environment
        // variables taking precedence. With no storeFile at all, the release APK
        // is left unsigned. Once a storeFile is given, the remaining values and
        // the file itself are required, and a missing one fails the build.
        val storeFile = signingValue("storeFile", "SIGNING_STORE_FILE")
        if (storeFile != null) {
            val file = rootProject.file(storeFile)
            if (!file.exists()) {
                throw GradleException(
                    "keystore.properties / SIGNING_* incomplete: storeFile not found: ${file.path}",
                )
            }
            val storePassword = signingValue("storePassword", "SIGNING_STORE_PASSWORD")
                ?: throw GradleException(
                    "keystore.properties / SIGNING_* incomplete: storePassword not set",
                )
            val keyAlias = signingValue("keyAlias", "SIGNING_KEY_ALIAS")
                ?: throw GradleException(
                    "keystore.properties / SIGNING_* incomplete: keyAlias not set",
                )
            create("release") {
                this.storeFile = file
                this.storePassword = storePassword
                this.keyAlias = keyAlias
                keyPassword = signingValue("keyPassword", "SIGNING_KEY_PASSWORD") ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    testOptions.unitTests.isIncludeAndroidResources = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")

    implementation("androidx.core:core-ktx:1.15.0")
    // Owner side is a UnifiedPush *connector* registered with the ntfy app —
    // we never open our own ntfy connection.
    implementation("org.unifiedpush.android:connector:2.5.0")
}
