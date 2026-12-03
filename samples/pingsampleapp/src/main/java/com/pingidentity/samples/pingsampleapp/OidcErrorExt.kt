/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.samples.pingsampleapp

import com.pingidentity.exception.ApiException
import com.pingidentity.oidc.OidcError

/**
 * Human-readable rendering of an [OidcError]: the cause's message instead of the
 * data-class dump (`AuthorizeError(cause=...)`) that `toString()` produces.
 * An [ApiException] cause is rendered as `status: body` so the server's actual
 * rejection reason (e.g. AM's `display` validation error) is visible.
 */
internal fun OidcError.userMessage(): String = when (this) {
    is OidcError.ApiError -> message
    is OidcError.AuthorizeError -> cause.describe()
    is OidcError.NetworkError -> cause.message ?: "Network error"
    is OidcError.Unknown -> cause.describe()
}

private fun Throwable.describe(): String = when {
    // A directly-received ApiException carries its own status/content (its cause is null),
    // so check the receiver before falling through to the nested-cause handling below.
    this is ApiException -> "HTTP $status: $content"
    else -> when (val c = cause) {
        is ApiException -> "HTTP ${c.status}: ${c.content}"
        else -> c?.message ?: message ?: "Unexpected error"
    }
}
