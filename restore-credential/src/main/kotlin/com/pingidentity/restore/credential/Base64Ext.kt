/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential

import kotlin.io.encoding.Base64.Default.UrlSafe
import kotlin.io.encoding.Base64.PaddingOption

private val base64UrlSafeNoPadding by lazy {
    UrlSafe.withPadding(PaddingOption.ABSENT)
}

internal fun ByteArray.toBase64(): String = base64UrlSafeNoPadding.encode(this)

internal fun String.base64ToStr(): String =
    base64UrlSafeNoPadding.decode(this).toString(Charsets.UTF_8)

internal fun String.base64ToIntStr(): String =
    base64UrlSafeNoPadding.decode(this).joinToString(",") { it.toInt().toString() }

internal fun String.toBase64Str(): String = toByteArray(Charsets.UTF_8).toBase64()

internal fun String.base64DefaultToUrlSafe(): String =
    base64UrlSafeNoPadding.encode(kotlin.io.encoding.Base64.decode(this))
