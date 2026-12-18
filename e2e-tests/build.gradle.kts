import com.android.build.api.variant.BuildConfigField

plugins {
    alias(libs.plugins.android.test)
}

android {
    namespace = "com.nutomic.syncthingandroid.e2e"
    compileSdk = libs.versions.compile.sdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.min.sdk.get().toInt()
        targetSdk = libs.versions.target.sdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        create("autotest") {
            initWith(getByName("debug"))
            matchingFallbacks += listOf("debug")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.buildConfigFields?.put(
            "TARGET_PACKAGE",
            variant.testedApplicationId.map { id ->
                BuildConfigField("String", "\"$id\"", "Target app package")
            }
        )
    }
}
dependencies {
    implementation(libs.bundles.e2e.testing)
    implementation(project(":test-support"))
}
