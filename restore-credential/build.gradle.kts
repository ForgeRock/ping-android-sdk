/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

description = "Restore Credential library"

plugins {
    id("com.pingidentity.convention.android.library")
    id("com.pingidentity.convention.centralPublish")
    id("com.pingidentity.convention.jacoco")
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinSerialization)
}

// RestoreCredentialClientTest runs under Robolectric, which loads classes through its own
// classloader. JaCoCo skips classes without a code source unless this is enabled, which leaves
// the client at 0% coverage.
android {
    testOptions {
        unitTests.all { test ->
            test.extensions.configure(org.gradle.testing.jacoco.plugins.JacocoTaskExtension::class.java) {
                isIncludeNoLocationClasses = true
                excludes = listOf("jdk.internal.*")
            }
        }
    }
}

dependencies {
    implementation(projects.foundation.android)
    implementation(projects.foundation.journeyPlugin)
    implementation(projects.foundation.logger)
    implementation(projects.foundation.utils)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.startup.runtime)
    // Restore request customizers expose AndroidX Credential Manager types.
    api(libs.androidx.credentials)
    implementation(libs.play.services.auth)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.robolectric)
}
