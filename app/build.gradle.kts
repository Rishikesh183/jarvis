import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.jarvis.mobile"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.jarvis.mobile"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1-spike"

        buildConfigField(
            "String", "GROQ_API_KEY",
            "\"${localProps.getProperty("groq.api.key", "")}\""
        )
        buildConfigField(
            "String", "GROQ_API_KEY_FALLBACK",
            "\"${localProps.getProperty("groq.api.key.fallback", "")}\""
        )
        buildConfigField(
            "String", "UNLOCK_PIN",
            "\"${localProps.getProperty("android.unlock.pin", "")}\""
        )
        // Swap this endpoint for the self-hosted one once OmniParser is on
        // modal.com — VlmFallback only needs the URL and key to change.
        buildConfigField(
            "String", "REPLICATE_API_KEY",
            "\"${localProps.getProperty("replicate.api.key", "")}\""
        )
        buildConfigField(
            "double", "REPLICATE_USD_PER_SECOND",
            localProps.getProperty("replicate.usd.per.second", "0.001")
        )
        buildConfigField(
            "double", "REPLICATE_BUDGET_USD",
            localProps.getProperty("replicate.budget.usd", "10")
        )
        // The laptop agent: full URL including port, e.g.
        // http://192.168.1.14:8765 — and the same token as its config file.
        // Swapping the URL for a Tailscale or tunnel address is all that's
        // needed to make this work away from home.
        buildConfigField(
            "String", "LAPTOP_AGENT_URL",
            "\"${localProps.getProperty("laptop.agent.url", "")}\""
        )
        buildConfigField(
            "String", "LAPTOP_AGENT_TOKEN",
            "\"${localProps.getProperty("laptop.agent.token", "")}\""
        )
    }

    buildTypes {
        release {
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

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
