/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import android.content.Context
import androidx.startup.Initializer
import com.pingidentity.journey.plugin.CallbackRegistry

/** Registers the dedicated Restore Credential Journey callbacks at application startup. */
class CallbackInitializer : Initializer<CallbackRegistry> {
    override fun create(context: Context): CallbackRegistry {
        CallbackRegistry.register(
            "RestoreCredentialRegistrationCallback",
            ::RestoreCredentialRegistrationCallback,
        )
        CallbackRegistry.register(
            "RestoreCredentialAuthenticationCallback",
            ::RestoreCredentialAuthenticationCallback,
        )
        return CallbackRegistry
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
