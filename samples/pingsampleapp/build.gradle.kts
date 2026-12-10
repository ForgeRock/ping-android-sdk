plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.googleServices)
}

val recognizeEnabled = (findProperty("cloudsmithTokenRecognize") as? String).orEmpty().isNotBlank()

android {
    namespace = "com.pingidentity.samples.pingsampleapp"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.pingidentity.samples.pingsampleapp"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        manifestPlaceholders["appRedirectUriScheme"] = "com.pingidentity.demo"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.jks")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.9"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            pickFirsts += "META-INF/LICENSE.md"
        }
        jniLibs {
            pickFirsts += "lib/*/libtool-file.so"
        }
    }

    sourceSets {
        named("main") {
            kotlin.directories.add(if (recognizeEnabled) "src/recognizeEnabled/kotlin" else "src/recognizeDisabled/kotlin")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

configurations.all {
    resolutionStrategy {
        // GMS platform artifacts must stay mutually consistent: play-services-identity-credentials
        // 16.0.0-alpha08 (transitive of credentials-play-services-auth 1.6.0) requires
        // basement >= 18.5.0, the first version shipping
        // com.google.android.gms.common.api.ComplianceOptions. Forcing an older basement crashes
        // FIDO registration with NoClassDefFoundError on API 33 emulators/devices.
        // Versions are managed centrally in gradle/libs.versions.toml.
        force(libs.play.services.basement)
        force(libs.play.services.tasks)
        force(libs.play.services.base)

        // The unreleased :restore-credential project compiles against the local foundation
        // modules, which are also pulled in transitively as released Maven artifacts by the
        // dependencies below. Resolve them to the local projects so each namespace/class is
        // supplied exactly once.
        dependencySubstitution {
            substitute(module("com.pingidentity.sdks:android")).using(project(":foundation:android"))
            substitute(module("com.pingidentity.sdks:journey-plugin")).using(project(":foundation:journey-plugin"))
            substitute(module("com.pingidentity.sdks:logger")).using(project(":foundation:logger"))
            substitute(module("com.pingidentity.sdks:network")).using(project(":foundation:network"))
            substitute(module("com.pingidentity.sdks:orchestrate")).using(project(":foundation:orchestrate"))
            substitute(module("com.pingidentity.sdks:storage")).using(project(":foundation:storage"))
            substitute(module("com.pingidentity.sdks:utils")).using(project(":foundation:utils"))
        }
    }
}

dependencies {
    // Ping SDK — official release artifacts from Maven Central (group com.pingidentity.sdks).
    // To develop against local SDK sources instead, swap these for project(":...") references.
    // Version lives in gradle/libs.versions.toml (com-pingidentity-sdks) per AGENTS.md —
    // no hardcoded versions in build scripts.
    val sdkVersion = libs.versions.com.pingidentity.sdks.get()
    implementation("com.pingidentity.sdks:android:$sdkVersion")
    implementation("com.pingidentity.sdks:device-id:$sdkVersion")
    implementation("com.pingidentity.sdks:device-profile:$sdkVersion")
    implementation("com.pingidentity.sdks:device-client:$sdkVersion")
    implementation("com.pingidentity.sdks:device-root:$sdkVersion")
    implementation("com.pingidentity.sdks:oidc:$sdkVersion")
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)

    implementation("com.pingidentity.sdks:davinci:$sdkVersion")
    implementation("com.pingidentity.sdks:journey:$sdkVersion")
    if (recognizeEnabled) implementation("com.pingidentity.sdks:recognize:$sdkVersion")
    //Protect
    implementation("com.pingidentity.sdks:protect:$sdkVersion")

    // MFA and Binding
    implementation("com.pingidentity.sdks:binding:$sdkVersion")
    implementation("com.pingidentity.sdks:binding-ui:$sdkVersion")
    implementation("com.pingidentity.sdks:binding-migration:$sdkVersion")
    implementation("com.pingidentity.sdks:fido:$sdkVersion")
    // Restore Credential is not yet released to Maven Central; build from local source.
    implementation(projects.restoreCredential)
    implementation("com.pingidentity.sdks:oath:$sdkVersion")
    implementation("com.pingidentity.sdks:push:$sdkVersion")
    implementation("com.pingidentity.sdks:auth-migration:$sdkVersion")
    implementation("com.pingidentity.sdks:migration:$sdkVersion")

    // PingOne MFA
    implementation("com.pingidentity.sdks:pingonemfa:$sdkVersion")

    //Application Pin
    implementation(libs.bcpkix.jdk18on)

    // Recaptcha
    implementation("com.pingidentity.sdks:recaptcha-enterprise:$sdkVersion")
    implementation(libs.androidx.datastore.preferences)

    //To enable Native Google Sign-In and Facebook Login
    implementation(libs.googleid)
    implementation(libs.facebook.login)

    // Social Login
    implementation("com.pingidentity.sdks:external-idp:$sdkVersion")

    // FIDO2
    //To Support nod-discoverable fido2 credential
    implementation(libs.play.services.fido)
    implementation(libs.play.services.auth)

    // Core dependencies
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.compose.material3)
    implementation(libs.material)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)

    // Android Studio Preview support
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.core.splashscreen)
    debugImplementation(libs.androidx.ui.tooling)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.material.icons.extended)

    implementation(libs.coil.compose)
    implementation(libs.coil.svg)
    // For fetching Device location
    implementation(libs.play.services.location)
    implementation(libs.kotlinx.coroutines.play.services)

    // CameraX dependencies for QR scanning
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.barcode.scanning)
    // QR code generation
    implementation(libs.zxing.qr.generator)

    // HTTP client for reverse geocoding API calls
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // Firebase Cloud Messaging for push notifications
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    // Maps for location display - using free OpenStreetMap
    implementation(libs.osmdroid.android)

    // Biometric
    implementation(libs.androidx.biometric)

    // Testing
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}