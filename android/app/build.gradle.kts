plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.eandab0t.eanhost"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.eandab0t.eanhost"
        // Android 7.0 (API 24): the brief's "prioritize Android 7+" floor.
        // Legacy (5/6) support is a separate, smaller-surface build
        // evaluated in docs/v2/compatibility-matrix.md, not this module.
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "2.0.0-dev.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.fragment:fragment-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    // Encrypted-at-rest storage for the node's private key and saved
    // controller settings (correction #3/#12, phase2.1 review) — the
    // established AndroidX library, not a hand-rolled cipher.
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // Ed25519 is not available in java.security on API < 33 (Conscrypt
    // only added it there); BouncyCastle is the established, audited
    // provider used across API 24+ rather than reinventing the curve
    // arithmetic — matching EAN-Hub's own "prefer established crypto"
    // rule from the Phase 0 corrections.
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")

    testImplementation("junit:junit:4.13.2")
    // Android's stub jar throws "not mocked" for org.json in plain
    // JUnit; Robolectric is the usual fix but needs Maven artifacts
    // this offline/sandboxed build can't fetch, so pull in the real
    // org.json jar directly — it's the same org.json:json package,
    // just the actual implementation instead of the Android stub.
    testImplementation("org.json:json:20231013")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

tasks.withType<Test>().configureEach {
    // Passes eanhub.interop.required through from -D on the command
    // line (the CI workflow sets it) so InteropTest can fail the job
    // instead of silently skipping when its prerequisites are missing
    // — correction #10, phase2.1 review Part2.
    System.getProperty("eanhub.interop.required")?.let {
        systemProperty("eanhub.interop.required", it)
    }
}
