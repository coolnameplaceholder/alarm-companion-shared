import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Each privately deployed instance has immutable identity pins. The starter kit
// replaces the owner defaults with empty values; it cannot silently target the owner.
val instanceConfig = Properties().apply {
    rootProject.file("config/instance.defaults.properties").inputStream().use { load(it) }
    val local = rootProject.file("instance.properties")
    if (local.exists()) local.inputStream().use { load(it) }
}
fun instanceString(key: String): String {
    val value = instanceConfig.getProperty(key, "")
    require(value.all { it.code in 32..126 } && !value.contains('"') && !value.contains('\\')) { "Invalid instance setting: $key" }
    return "\"$value\""
}

if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "com.openai.alarmcompanion"
    compileSdk = 35
    buildFeatures { buildConfig = true }
    testOptions { unitTests.isIncludeAndroidResources = true }

    defaultConfig {
        applicationId = "com.openai.alarmcompanion"
        minSdk = 26
        targetSdk = 35
        versionCode = 42
        versionName = "1.9.21"
        buildConfigField("String", "INSTANCE_BRIDGE_URL", instanceString("bridgeUrl"))
        buildConfigField("String", "INSTANCE_GOOGLE_EMAIL", instanceString("googleEmail"))
        buildConfigField("String", "INSTANCE_LABEL", instanceString("label"))
        buildConfigField("boolean", "QUIET_TEST_MODE", "false")
        buildConfigField("boolean", "CONTEXT_OUTPUT_ENABLED", "false")
        val walkingOutput = providers.environmentVariable("ALARM_WALKING_OUTPUT_ENABLED").orNull ?: "false"
        require(walkingOutput in setOf("false", "true")) { "ALARM_WALKING_OUTPUT_ENABLED must be false or true" }
        buildConfigField("boolean", "CONTEXT_WALKING_OUTPUT_ENABLED", walkingOutput)
        val placeIds = providers.environmentVariable("ALARM_PLACE_OUTPUT_IDS").orNull ?: ""
        require(placeIds.isEmpty() || placeIds.split(',').all { it.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-5][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}")) }) { "ALARM_PLACE_OUTPUT_IDS must contain only comma-separated UUIDs" }
        buildConfigField("String", "CONTEXT_PLACE_OUTPUT_IDS", "\"${placeIds}\"")
        buildConfigField("String", "SOURCE_COMMIT", "\"${providers.environmentVariable("ALARM_SOURCE_COMMIT").orNull?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: "unknown"}\"")

        testInstrumentationRunner = "android.app.InstrumentationTestRunner"
    }

    sourceSets {
        getByName("main").java.srcDir("../common/src/main/kotlin")
    }

    signingConfigs {
        val releaseStore = providers.environmentVariable("ALARM_RELEASE_KEYSTORE").orNull
        val releaseStorePassword = providers.environmentVariable("ALARM_RELEASE_STORE_PASSWORD").orNull
        val releaseAlias = providers.environmentVariable("ALARM_RELEASE_KEY_ALIAS").orNull
        val releaseKeyPassword = providers.environmentVariable("ALARM_RELEASE_KEY_PASSWORD").orNull
        if (listOf(releaseStore, releaseStorePassword, releaseAlias, releaseKeyPassword).all { !it.isNullOrBlank() }) {
            create("release") {
                storeFile = file(releaseStore!!)
                storePassword = releaseStorePassword
                keyAlias = releaseAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "QUIET_TEST_MODE", "true")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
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
    implementation("androidx.work:work-runtime:2.12.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation(platform("com.google.firebase:firebase-bom:34.19.0"))
    implementation("com.google.firebase:firebase-messaging")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
