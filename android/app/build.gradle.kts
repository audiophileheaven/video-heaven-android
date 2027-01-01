// SPDX-License-Identifier: GPL-3.0-or-later
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The mpv core's libraries, when native/build.sh has made them (native/out/<abi>/*.so). Without them the app plays with
// Android's own decoders.
val nativeOut = rootProject.layout.projectDirectory.dir("../native/out")

// Two switches (our own tools/gradle.sh adds what stands in the file .build-switches, which is in no repository):
//   motion   smooth motion is in the build: native/motion, GPL code of others with it. On since 0.6.0; -Pmotion=false leaves it out, and the app is whole without.
//   trial    a build to try something on a phone: a name and a package of its own, so it stands beside the app from the store. Never bundled.
val motion = providers.gradleProperty("motion").orNull != "false"
val trial = providers.gradleProperty("trial").orNull == "true"

android {
    namespace = "com.audiophileheaven.video"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "36.1.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.audiophileheaven.video"
        if (trial) { applicationIdSuffix = ".trial"; versionNameSuffix = "-trial6" }
        manifestPlaceholders["appShort"] = if (trial) "Video Heaven trial" else "@string/app_short"
        buildConfigField("boolean", "MOTION", "$motion")
        buildConfigField("boolean", "TRIAL", "$trial")
        minSdk = 29
        targetSdk = 36
        versionCode = 17
        versionName = "0.7.0"
        // one kind of phone only:  -Pabi=arm64-v8a
        providers.gradleProperty("abi").orNull?.let { ndk { abiFilters += it.split(",") } }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // (which commit it was built from would be the one file that is different in a copy of the source without our history)
            vcsInfo.include = false
        }
    }
    androidResources {
        // (our own texts, res/values…/strings.xml, and of the libraries' only those languages: both ways of writing Chinese, and the made-up one of the test builds)
        localeFilters += listOf("en", "de", "es", "fr", "it", "pt-rBR", "ro", "ja", "ko", "b+zh+Hans", "b+zh+Hant", "zh-rCN", "zh-rTW", "en-rXA")
    }
    // (each language can be chosen in the app's own settings: so each phone gets all of them, not only the one it speaks)
    bundle { language { enableSplit = false } }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    if (nativeOut.asFile.isDirectory) sourceSets["main"].jniLibs.directories.add(nativeOut.asFile.path)
    if (motion) {
        sourceSets["main"].kotlin.directories.add(rootProject.file("../native/motion/java").path)
        sourceSets["main"].jniLibs.directories.add(rootProject.file("../native/motion/out").path)
        buildTypes["release"].proguardFile(rootProject.file("../native/motion/keep.pro"))
    }
    // MpvCoreTest runs the core on this PC against its own libmpv (native/host-test.sh makes the bridge; without it, skipped).
    testOptions.unitTests {
        isReturnDefaultValues = true
        all {
            // (the tests read the language files themselves: another word in one of them, and they run again)
            it.inputs.dir("src/main/res").withPropertyName("texts").withPathSensitivity(PathSensitivity.RELATIVE)
            it.systemProperty("java.library.path", rootProject.file("../native/work/host").path)
            it.systemProperty("ahv.media", rootProject.file("../.tmp/media").path)
            // (mpv insists on plain numbers, file names need UTF-8)
            it.environment.remove("LC_ALL")
            it.environment("LC_CTYPE", "C.UTF-8")
            it.environment("LC_NUMERIC", "C")
        }
    }
    packaging { resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/*.kotlin_module") }
}

// (a bundle is for Google Play, and the trial must never get there)
if (trial) tasks.configureEach { if (name == "bundleRelease" || name == "bundleDebug") doFirst { throw GradleException("The trial is never bundled") } }

dependencies {
    // Not below 1.2.0: 1.1.0 throws when a menu's window closes under a back swipe.
    constraints {
        implementation(libs.androidx.navigationevent)
        implementation(libs.androidx.navigationevent.compose)
    }
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation("junit:junit:4.13.2")
}
