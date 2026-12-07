/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.journey.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the user-name grammar that `.github/scripts/tenant-user.mjs` sweeps by. If this regex and
 * the one in the script drift apart, test users silently stop being cleaned up.
 */
class E2eUserNameTest {
    // Keep in sync with UNIVERSAL_NAME in .github/scripts/tenant-user.mjs
    private val grammar = Regex("^e2e-(android|ios|js)-([a-z0-9]+)-(local|\\d+-\\d+)-(\\d{13})-([a-z0-9]{6,32})$")

    @Test
    fun ciRunNameFollowsTheConvention() {
        val name = E2eUserName.create("journey", runId = "123456789", runAttempt = "2", epochMillis = 1_800_000_000_000)
        val match = grammar.matchEntire(name)
        assertNotNull("'$name' violates the convention", match)
        assertEquals("android", match!!.groupValues[1])
        assertEquals("journey", match.groupValues[2])
        assertEquals("123456789-2", match.groupValues[3])
        assertEquals("1800000000000", match.groupValues[4])
    }

    @Test
    fun localRunUsesTheLocalTag() {
        for (runId in listOf("", "local", "abc", "12x")) {
            val name = E2eUserName.create("journey", runId = runId, runAttempt = "1")
            assertTrue("'$name'", grammar.matches(name))
            assertEquals("local", grammar.matchEntire(name)!!.groupValues[3])
        }
    }

    @Test
    fun missingOrMalformedAttemptDefaultsToOne() {
        assertEquals("42-1", E2eUserName.runTag("42", ""))
        assertEquals("42-1", E2eUserName.runTag("42", "x"))
    }

    @Test
    fun namesAreUniqueWithinTheSameMillisecond() {
        val names = List(200) { E2eUserName.create("journey", "1", "1", epochMillis = 1_800_000_000_000) }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun mailUsesTheDisposableDomain() {
        val name = E2eUserName.create("journey", "1", "1")
        assertEquals("$name@example.invalid", E2eUserName.mail(name))
    }

    @Test(expected = IllegalArgumentException::class)
    fun suiteWithHyphenIsRejected() {
        E2eUserName.create("my-suite", "1", "1")
    }
}
