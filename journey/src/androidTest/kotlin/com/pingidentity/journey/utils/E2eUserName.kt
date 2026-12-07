/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.journey.utils

import com.pingidentity.journey.IntegrationTestConfig
import java.security.SecureRandom

/**
 * Builds the user names of disposable e2e users on the shared test tenant, following the
 * universal naming convention shared by all SDK repos (SDKS-5506):
 *
 * ```
 * e2e-<sdk>-<suite>-<run-id>-<attempt>-<epoch-millis>-<secure-random>
 * ```
 *
 * - `e2e-` is the single key the tenant-wide sweep (`.github/scripts/tenant-user.mjs sweep`) uses
 *   to find disposable users, so **never create a test user with any other prefix**.
 * - `<run-id>-<attempt>` is the GitHub run (from `runId` / `runAttempt` in `test_config.properties`,
 *   written by the CI workflows) or the literal `local` for developer runs.
 * - `<epoch-millis>` is what the sweep's age check reads; `<secure-random>` makes names unique.
 *
 * The sweep only deletes names that match this exact grammar **and** whose mail ends with
 * [MAIL_DOMAIN], so build the mail with [mail]. The grammar is mirrored by `tenant-user.mjs`.
 */
object E2eUserName {
    /** Attribution only; the sweep never trusts it for deletion safety. */
    const val SDK = "android"

    /** Mail domain every disposable user must use. */
    const val MAIL_DOMAIN = "example.invalid"

    private val DIGITS = Regex("\\d+")
    private val SUITE = Regex("[a-z0-9]+")
    private val secureRandom = SecureRandom()

    /**
     * @param suite flow token, lowercase alphanumerics only (no hyphen), e.g. `journey`
     * @param runId GitHub run id, or blank/non-numeric for a local run
     * @param runAttempt GitHub run attempt (defaults to 1 when [runId] is numeric but this is not)
     * @param epochMillis creation time; injectable for tests
     */
    fun create(
        suite: String,
        runId: String = IntegrationTestConfig.runId,
        runAttempt: String = IntegrationTestConfig.runAttempt,
        epochMillis: Long = System.currentTimeMillis(),
    ): String {
        require(SUITE.matches(suite)) { "suite must match [a-z0-9]+ (no hyphens): '$suite'" }
        val tag = runTag(runId, runAttempt)
        val random = ByteArray(RANDOM_BYTES).also { secureRandom.nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        return "e2e-$SDK-$suite-$tag-$epochMillis-$random"
    }

    /** The mail address for [userName]; the sweep refuses users that do not use [MAIL_DOMAIN]. */
    fun mail(userName: String): String = "$userName@$MAIL_DOMAIN"

    /** `<run-id>-<attempt>` for CI runs, `local` otherwise (also for malformed values). */
    internal fun runTag(runId: String, runAttempt: String): String =
        if (DIGITS.matches(runId)) {
            "$runId-${if (DIGITS.matches(runAttempt)) runAttempt else "1"}"
        } else {
            "local"
        }

    private const val RANDOM_BYTES = 6
}
