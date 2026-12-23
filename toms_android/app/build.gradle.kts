plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "ph.toms.conductor"
    compileSdk = 35

    defaultConfig {
        applicationId = "ph.toms.conductor"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            // `./gradlew assembleDebug -PtestFares=true` starts with placeholder fares, for trying the app with no server.
            buildConfigField("boolean", "TEST_FARES", (findProperty("testFares") == "true").toString())
            // The survey's layout switch and usability log: debug builds only.
            buildConfigField("boolean", "LAYOUT_TEST", "true")
            // Debug builds start pointing at the local backend (adb reverse tcp:3000 tcp:3000), which they may reach over plain HTTP.
            buildConfigField("String", "DEFAULT_SERVER_URL", "\"http://127.0.0.1:3000\"")
            // Development phones have no work profile, so debug builds run without one. `-PrequireWorkProfile=true` turns the gate on to try it.
            buildConfigField("boolean", "REQUIRE_WORK_PROFILE", (findProperty("requireWorkProfile") == "true").toString())
        }
        release {
            // Never: a release build charges only fares the server published.
            buildConfigField("boolean", "TEST_FARES", "false")
            // No layout switch and no usability log: a release always shows layout A.
            buildConfigField("boolean", "LAYOUT_TEST", "false")
            // Release has no server address until the owner sets one on More. It is a setting, not built in, and a
            // release build only talks HTTPS, so there is no local default that could work.
            buildConfigField("String", "DEFAULT_SERVER_URL", "\"\"")
            // A release build runs only as the owner of its own work profile; the first-run check explains what is missing.
            buildConfigField("boolean", "REQUIRE_WORK_PROFILE", "true")
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        compose = true
        buildConfig = true
    }
    sourceSets {
        // Exported Room schemas, so migrations can be tested against the real older versions.
        // Robolectric reads the debug variant's merged assets, so they go in the debug source set only;
        // release builds never contain them.
        getByName("debug").assets.srcDir("$projectDir/schemas")
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            // Migration tests read the exported schemas, which only the debug variant carries.
            if (test.name.contains("Release")) test.exclude("**/MigrationTest*")
            // -PuiPictures=true draws the survey layouts into documentation/ui_variants (VariantPictures).
            test.systemProperty("uiPictures", (findProperty("uiPictures") == "true").toString())
            // The pictures and the button tests compose the debug screens; release has no layout switch.
            if (test.name.contains("Release")) test.exclude("**/VariantPictures*", "**/LayoutActionsTest*")
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    implementation("com.google.dagger:hilt-android:2.53.1")
    ksp("com.google.dagger:hilt-android-compiler:2.53.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    testImplementation("androidx.room:room-testing:2.6.1")
    implementation("net.zetetic:sqlcipher-android:4.6.1@aar")
    implementation("androidx.sqlite:sqlite-ktx:2.4.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.hilt:hilt-work:1.2.0")
    ksp("androidx.hilt:hilt-compiler:1.2.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-kotlinx-serialization:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // QR scanner for the enrol screen. Apache-2.0, decodes with ZXing core 3.4.1; no Google Play services or ML Kit.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")

    testImplementation("junit:junit:4.13.2")
    // Test only: pressing the real screens' buttons in the layout tests. Version from the Compose BOM.
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.work:work-testing:2.10.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
