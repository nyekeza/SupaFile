// Configures the Android app, release builds, and runtime dependencies.
import java.util.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android.application)
}

val keystorePropsFile = rootProject.file("release.properties")
val keystoreProps = Properties()

if (keystorePropsFile.exists()) {
    keystoreProps.load(FileInputStream(keystorePropsFile))
}

val abiSplitsEnabled = providers.gradleProperty("abiSplits").isPresent

val hasValidSigningProps = keystorePropsFile.exists().also { exists ->
    if (exists) {
        FileInputStream(keystorePropsFile).use { keystoreProps.load(it) }
    }
}.let {
    listOf("storeFile", "storePassword",
            "keyAlias", "keyPassword").all { key ->
        keystoreProps[key] != null
    }
}

android {
    namespace = "com.supafile.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    signingConfigs {
        if (hasValidSigningProps) {
            create("release") {
                storeFile = rootProject.file(keystoreProps["storeFile"] as String)
                storePassword = keystoreProps["storePassword"] as String
                keyAlias = keystoreProps["keyAlias"] as String
                keyPassword = keystoreProps["keyPassword"] as String
            }
        }
    }

    defaultConfig {
        applicationId = "com.supafile.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 7
        versionName = "1.5.0"

        vectorDrawables {
            useSupportLibrary = true
        }

        // ARM only, for every build type. No shipping phone or tablet is x86, and
        // emulators are not a supported install path, so x86 and x86_64 are dropped
        // here rather than in each consuming task.
        //
        // This filter must apply to debug too: the bundled ML Kit OCR payload is a
        // single libmlkit_google_ocr_pipeline.so per ABI - 11.1 MB for arm64-v8a and
        // 6.8 MB for armeabi-v7a, versus 23.2 MB for the two x86 ABIs that no target
        // device can load. None of it is compressible or shrinkable.
        //
        // AGP rejects abiFilters and splits.abi together ("Conflicting configuration
        // ... cannot be present when splits abi filters are set"), so the two are
        // mutually exclusive by design: splits take over ABI selection when they are
        // enabled, and the filter only carries the ARM restriction for the single-APK
        // debug build. Both paths restrict output to the same two ABIs.
        if (!abiSplitsEnabled) {
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    // Per-ABI release APKs, built only when -PabiSplits is passed, which the
    // release workflow does. Debug stays a single APK so the IDE has one
    // unambiguous artifact to install.
    splits {
        abi {
            isEnable = abiSplitsEnabled
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            if (hasValidSigningProps) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        viewBinding = false
        compose = false
    }

    packaging {
        resources {
            resources.excludes.add("/META-INF/{AL2.0,LGPL2.1}")
            resources.excludes.add("META-INF/kotlinx_coroutines_core.version")

            resources.pickFirsts.add("nonJvmMain/default/linkdata/package_androidx/0_androidx.knm")
            resources.pickFirsts.add("nonJvmMain/default/linkdata/root_package/0_.knm")
            resources.pickFirsts.add("nonJvmMain/default/linkdata/module")

            resources.pickFirsts.add("nativeMain/default/linkdata/root_package/0_.knm")
            resources.pickFirsts.add("nativeMain/default/linkdata/module")

            resources.pickFirsts.add("commonMain/default/linkdata/root_package/0_.knm")
            resources.pickFirsts.add("commonMain/default/linkdata/module")
            resources.pickFirsts.add("commonMain/default/linkdata/package_androidx/0_androidx.knm")

            resources.pickFirsts.add("META-INF/kotlin-project-structure-metadata.json")

            resources.merges.add("commonMain/default/manifest")
            resources.merges.add("nonJvmMain/default/manifest")
            resources.merges.add("nativeMain/default/manifest")
        }
    }

    configurations.all {
        resolutionStrategy {
            force("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
            force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.3.21")
            force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.3.21")
        }
    }
}

tasks.withType<JavaCompile> {
    options.compilerArgs.add("-Xlint:deprecation")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget("17"))
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.android.material)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.transition)
    implementation(libs.androidx.startup.runtime)
    implementation(libs.androidx.interpolator)
    implementation(libs.libarchive) {
        exclude(group = "androidx.annotation")
    }
    implementation(libs.mlkit.text.recognition)

    testImplementation(libs.junit)

    constraints {
        implementation("androidx.core:core:1.20.0")
        implementation("androidx.activity:activity:1.14.0-alpha03")
        implementation("androidx.fragment:fragment:1.9.2")
        implementation("androidx.emoji2:emoji2:1.7.0")
        implementation("androidx.emoji2:emoji2-views-helper:1.7.0")
        implementation("androidx.lifecycle:lifecycle-common:2.10.0")
        implementation("androidx.lifecycle:lifecycle-common-java8:2.10.0")
        implementation("androidx.lifecycle:lifecycle-livedata:2.10.0")
        implementation("androidx.lifecycle:lifecycle-livedata-core:2.10.0")
        implementation("androidx.lifecycle:lifecycle-livedata-core-ktx:2.10.0")
        implementation("androidx.lifecycle:lifecycle-process:2.10.0")
        implementation("androidx.lifecycle:lifecycle-runtime:2.10.0")
        implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
        implementation("androidx.lifecycle:lifecycle-viewmodel:2.10.0")
        implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
        implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.10.0")
        implementation("androidx.savedstate:savedstate:1.4.0")
        implementation("androidx.savedstate:savedstate-ktx:1.4.0")
        implementation("androidx.collection:collection:1.7.0")
        implementation("androidx.collection:collection-ktx:1.7.0")
        implementation("androidx.annotation:annotation:1.11.0")
        implementation("androidx.customview:customview:1.2.0")
        implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")
        implementation("androidx.window:window:1.5.0")
    }
}

