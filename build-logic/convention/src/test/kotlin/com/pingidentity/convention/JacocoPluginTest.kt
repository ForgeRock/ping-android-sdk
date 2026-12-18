/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.convention

import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test as JUnitTest

class JacocoPluginTest {
    @JUnitTest
    fun `test tasks instrument Robolectric SDK classes without instrumenting JDK classes`() {
        val project: Project = ProjectBuilder.builder().build()
        project.pluginManager.apply(JacocoPlugin::class.java)

        val testTask = project.tasks.register("unitTest", Test::class.java).get()
        val jacoco = testTask.extensions.getByType(JacocoTaskExtension::class.java)

        assertTrue(jacoco.isIncludeNoLocationClasses)
        assertEquals(listOf("com.pingidentity.*"), jacoco.includes)
    }
}
