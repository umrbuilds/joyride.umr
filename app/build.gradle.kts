plugins { id("com.android.application") }

android {
    namespace = "inc.fun.joyride"
    compileSdk = 37
    // F-Droid requires the APK signature block to omit Play dependency metadata.
    dependenciesInfo { includeInApk = false }
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        applicationId = "inc.fun.joyride"
        minSdk = 29
        targetSdk = 37
        versionCode = 22
        versionName = "0.1.21"
        ndk { abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a")) }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val geminiKey = providers.environmentVariable("GEMINI_API_KEY").orNull ?: ""
        buildConfigField("String", "GEMINI_API_KEY", "\"$geminiKey\"")
    }
    sourceSets.named("main") {
        java.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/service/src")
        assets.directories.add("../kernel/runtime")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    val releaseStore = providers.environmentVariable("SKYDROID_STORE").orNull
    if (releaseStore != null) {
        signingConfigs.create("prototype") {
            storeFile = file(releaseStore)
            storePassword = providers.environmentVariable("SKYDROID_PASSWORD").get()
            keyAlias = "skydroid"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("prototype")
        }
        debug { applicationIdSuffix = ".debug" }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
