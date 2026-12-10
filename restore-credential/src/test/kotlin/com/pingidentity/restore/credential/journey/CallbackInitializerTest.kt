/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import com.pingidentity.journey.plugin.CallbackRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CallbackInitializerTest {
    @BeforeTest
    fun setUp() {
        mockkObject(CallbackRegistry)
        every { CallbackRegistry.register(any(), any()) } returns Unit
    }

    @AfterTest
    fun tearDown() = unmockkObject(CallbackRegistry)

    @Test
    fun `create registers exactly the two dedicated callbacks`() {
        val registry = CallbackInitializer().create(mockk())

        assertEquals(CallbackRegistry, registry)
        verify(exactly = 1) {
            CallbackRegistry.register(
                "RestoreCredentialRegistrationCallback",
                ::RestoreCredentialRegistrationCallback,
            )
            CallbackRegistry.register(
                "RestoreCredentialAuthenticationCallback",
                ::RestoreCredentialAuthenticationCallback,
            )
        }
        verify(exactly = 2) { CallbackRegistry.register(any(), any()) }
    }

    @Test
    fun `dependencies are empty`() {
        assertTrue(CallbackInitializer().dependencies().isEmpty())
    }
}
