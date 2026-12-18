plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.nutomic.syncthingandroid.test_support"
    compileSdk = libs.versions.compile.sdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.min.sdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    api(libs.androidx.uiautomator)
    api(libs.androidx.junit.ktx)
    api(libs.androidx.test.runner)
    api(libs.androidx.test.rules)
    api(libs.androidx.test.truth)
    api(libs.google.truth)

    implementation(libs.okhttp)
    implementation(libs.gson)
}