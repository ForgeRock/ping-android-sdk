/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential

internal object Constants {
    const val ACTION = "_action"
    const val ACTION_REGISTRATION = "android_restore_credentials_registration"
    const val ACTION_AUTHENTICATION = "android_restore_credentials_sign_in"
    const val ALLOW_CREDENTIALS = "allowCredentials"
    const val ATTESTATION = "attestation"
    const val ATTESTATION_OBJECT = "attestationObject"
    const val ATTESTATION_PREFERENCE = "attestationPreference"
    const val AUTHENTICATOR_ATTACHMENT = "authenticatorAttachment"
    const val AUTHENTICATOR_DATA = "authenticatorData"
    const val AUTHENTICATOR_PLATFORM = "platform"
    const val AUTHENTICATOR_SELECTION = "authenticatorSelection"
    const val CHALLENGE = "challenge"
    const val CLIENT_DATA_JSON = "clientDataJSON"
    const val CREDENTIAL_INTENT = "credentialIntent"
    const val CREDENTIAL_INTENT_RESTORE = "RESTORE_CREDENTIAL"
    const val DATA = "data"
    const val DATA_SEPARATOR = "::"
    const val DEFAULT_ATTESTATION = "none"
    const val DEFAULT_TIMEOUT = 60000
    const val DEFAULT_USER_VERIFICATION = "discouraged"
    const val DISPLAY_NAME = "displayName"
    const val ERROR_NOT_ALLOWED = "NotAllowedError"
    const val ERROR_NOT_FOUND = "NotFoundError"
    const val ERROR_PREFIX = "ERROR::"
    const val ERROR_UNKNOWN = "UnknownError"
    const val ERROR_UNSUPPORTED = "unsupported"
    const val EXCLUDE_CREDENTIALS = "excludeCredentials"
    const val EXTENSIONS = "extensions"
    const val ID = "id"
    const val NAME = "name"
    const val PUB_KEY_CRED_PARAMS = "pubKeyCredParams"
    const val RAW_ID = "rawId"
    const val RELYING_PARTY_ID = "relyingPartyId"
    const val RELYING_PARTY_NAME = "relyingPartyName"
    const val RESPONSE = "response"
    const val RP = "rp"
    const val RP_ID = "rpId"
    const val SIGNATURE = "signature"
    const val SUPPORTS_JSON_RESPONSE = "supportsJsonResponse"
    const val TIMEOUT = "timeout"
    const val TYPE = "type"
    const val ALG = "alg"
    const val USER = "user"
    const val USER_HANDLE = "userHandle"
    const val USER_ID = "userId"
    const val USER_NAME = "userName"
    const val USER_VERIFICATION = "userVerification"
    const val WEB_AUTHN_OUTCOME = "webAuthnOutcome"
}
