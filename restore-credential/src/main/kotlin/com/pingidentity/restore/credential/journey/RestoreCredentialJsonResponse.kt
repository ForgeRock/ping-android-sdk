/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import kotlinx.serialization.Serializable

/**
 * Wraps a legacy Journey WebAuthn response with its authenticator attachment.
 *
 * @property authenticatorAttachment The authenticator attachment reported by Credential Manager.
 * @property legacyData The Journey legacy double-colon-delimited response.
 */
@Serializable
data class RestoreCredentialJsonResponse(
    val authenticatorAttachment: String,
    val legacyData: String,
)
