// alpaca-print-bridge — Android print bridge for the iDPRT SP310 thermal label printer.
// Developer: Visha Thakur

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.alpacabos.printbridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.alpacabos.printbridge"
        // minSdk 26 (Android 8.0) — covers ~98% of retail POS tablets and lets
        // us use adaptive icons natively without bitmap fallbacks. Going lower
        // would require shipping 5 PNG densities for the launcher icon, which
        // is not worth the headache for the long tail.
        minSdk = 26
        targetSdk = 34        // Required by Play for new uploads as of Aug 2024
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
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
        viewBinding = false
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
            )
        }
    }
}

dependencies {
    // AndroidX core
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    // RecyclerView for the print queue list screen.
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Material widgets — Switch / Spinner styling and Theme.MaterialComponents
    implementation("com.google.android.material:material:1.12.0")

    // Embedded HTTP server. NanoHTTPD is mature, ~80KB, zero deps, and
    // lets us bind to 127.0.0.1 with one line. The web-sockets and
    // websockets-deps subprojects are deliberately excluded — we don't need them.
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // JSON parsing — Android ships org.json so no extra dep needed.
    // (Don't pull in Moshi/Gson unless we hit a real reason; they'd
    // double the APK size for two endpoints.)

    // Tests
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
