plugins {
    id("com.android.application")
    id("com.chaquo.python")
}
android {
    namespace = "com.eandab0t.eanhost.pythonprobe"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.eandab0t.eanhost.pythonprobe"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0-experimental"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // Select one ABI with -PprobeAbi=armeabi-v7a (etc.) to avoid
            // shipping three copies of the interpreter to low-storage devices.
            val abi = providers.gradleProperty("probeAbi").orNull
            val supported = listOf("armeabi-v7a", "arm64-v8a", "x86_64")
            require(abi == null || abi in supported) { "Unsupported probeAbi" }
            abiFilters += if (abi == null) supported else listOf(abi)
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
chaquopy {
    defaultConfig { version = "3.11" }
}
dependencies {
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
