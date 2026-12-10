/*
 * Copyright (c) 2025 - 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

import com.pingidentity.davinci.collector.PasswordCollector
import com.pingidentity.davinci.collector.RegexError
import com.pingidentity.davinci.collector.Required
import com.pingidentity.davinci.collector.SingleSelectCollector
import com.pingidentity.davinci.collector.TextCollector
import com.pingidentity.davinci.collector.ValidatedCollector
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class ValidatedCollectorTest {

    @Test
    fun validatesSuccessfullyWhenNoErrors() {
        val input = buildJsonObject {
            put("validation", buildJsonObject {
                put("regex", ".*")
                put("errorMessage", "Invalid format")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = "validValue"
        assertEquals(emptyList(), collector.validate())
    }

    @Test
    fun addsRequiredErrorWhenValueIsEmpty() {
        val input = buildJsonObject {
            put("required", true)
            put("validation", buildJsonObject {
                put("regex", ".*")
                put("errorMessage", "Invalid format")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = ""
        assertEquals(listOf(Required), collector.validate())
    }

    @Test
    fun addsRegexErrorWhenValueDoesNotMatch() {
        val input = buildJsonObject {
            put("validation", buildJsonObject {
                put("regex", "^\\d+$")
                put("errorMessage", "Must be digits")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = "invalidValue"
        assertEquals(listOf(RegexError("Must be digits")), collector.validate())
    }

    @Test
    fun addsBothErrorsWhenValueIsEmptyAndDoesNotMatchRegex() {
        val input = buildJsonObject {
            put("required", true)
            put("validation", buildJsonObject {
                put("regex", "^\\d+$")
                put("errorMessage", "Must be digits")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = ""
        assertEquals(
            listOf(Required, RegexError("Must be digits")),
            collector.validate()
        )
    }

    @Test
    fun acceptsValueWhenUnanchoredPatternMatchesPartOfIt() {
        val input = buildJsonObject {
            put("validation", buildJsonObject {
                put("regex", "[0-9]+")
                put("errorMessage", "Must contain digits")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = "abc1"
        assertEquals(emptyList(), collector.validate())
    }

    @Test
    fun addsRegexErrorWhenUnanchoredPatternMatchesNothing() {
        val input = buildJsonObject {
            put("validation", buildJsonObject {
                put("regex", "[0-9]+")
                put("errorMessage", "Must contain digits")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = "abc"
        assertEquals(listOf(RegexError("Must contain digits")), collector.validate())
    }

    @Test
    fun acceptsValueWhenAnchoredPatternMatchesWholeValue() {
        val input = buildJsonObject {
            put("validation", buildJsonObject {
                put("regex", "^[0-9]+$")
                put("errorMessage", "Must be digits")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = "123"
        assertEquals(emptyList(), collector.validate())
    }

    @Test
    fun addsRegexErrorWhenAnchoredPatternDoesNotMatchWholeValue() {
        val input = buildJsonObject {
            put("validation", buildJsonObject {
                put("regex", "^[0-9]+$")
                put("errorMessage", "Must be digits")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = "abc1"
        assertEquals(listOf(RegexError("Must be digits")), collector.validate())
    }

    @Test
    fun acceptsValueWithTrailingNewlineWhenAnchoredPatternMatchesBeforeIt() {
        val input = buildJsonObject {
            put("validation", buildJsonObject {
                put("regex", "^[0-9]+$")
                put("errorMessage", "Must be digits")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = "123\n"
        assertEquals(emptyList(), collector.validate())
    }

    @Test
    fun acceptsValueWhenValidationHasNoRegex() {
        val input = buildJsonObject {
            put("validation", buildJsonObject {
                put("errorMessage", "Invalid format")
            })
        }
        val collector = object : ValidatedCollector() {}
        collector.init(input)
        collector.value = "anyValue"
        assertEquals(emptyList(), collector.validate())
    }

    @Test
    fun textCollectorSharesUnanchoredMatching() {
        val input = buildJsonObject {
            put("type", "TEXT")
            put("key", "text")
            put("label", "Text")
            put("validation", buildJsonObject {
                put("regex", "[0-9]+")
                put("errorMessage", "Must contain digits")
            })
        }
        val collector = TextCollector()
        collector.init(input)
        collector.value = "abc1"
        assertEquals(emptyList(), collector.validate())
    }

    @Test
    fun passwordCollectorSharesUnanchoredMatching() {
        val input = buildJsonObject {
            put("type", "PASSWORD")
            put("key", "password")
            put("label", "Password")
            put("validation", buildJsonObject {
                put("regex", "[0-9]+")
                put("errorMessage", "Must contain digits")
            })
            put("passwordPolicy", buildJsonObject { })
        }
        val collector = PasswordCollector()
        collector.init(input)
        collector.value = "abc1"
        assertEquals(emptyList(), collector.validate())
    }

    @Test
    fun singleSelectCollectorSharesUnanchoredMatching() {
        val input = buildJsonObject {
            put("type", "SINGLE_SELECT")
            put("key", "select")
            put("label", "Select")
            put("validation", buildJsonObject {
                put("regex", "[0-9]+")
                put("errorMessage", "Must contain digits")
            })
        }
        val collector = SingleSelectCollector()
        collector.init(input)
        collector.value = "abc1"
        assertEquals(emptyList(), collector.validate())
    }
}