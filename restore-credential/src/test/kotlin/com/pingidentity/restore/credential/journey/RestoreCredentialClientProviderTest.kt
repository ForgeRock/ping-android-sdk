/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import com.pingidentity.logger.Logger
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertNotNull

internal class RestoreCredentialClientProviderTest {
    @Test
    fun `default factory creates a client for the given logger`() {
        assertNotNull(RestoreCredentialClientProvider.factory(mockk<Logger>(relaxed = true)))
    }
}
