package dev.agenthub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonTest {

    // -- Writer: Json.str ----------------------------------------------------

    @Test
    fun strEscapesQuotesAndBackslashes() {
        assertEquals("\"say \\\"hi\\\"\"", Json.str("say \"hi\""))
        assertEquals("\"a\\\\b\"", Json.str("a\\b"))
    }

    @Test
    fun strEscapesControlChars() {
        assertEquals("\"a\\nb\\rc\\td\"", Json.str("a\nb\rc\td"))
        assertEquals("\"\\b\\f\"", Json.str("\b\u000C"))
        assertEquals("\"\\u0001\\u001f\"", Json.str("\u0001\u001F"))
    }

    @Test
    fun strNullAndEmpty() {
        assertEquals("null", Json.str(null))
        assertEquals("\"\"", Json.str(""))
        assertEquals("\"plain\"", Json.str("plain"))
    }

    @Test
    fun objAndArrRenderValues() {
        assertEquals(
            "{\"ok\":true,\"n\":3,\"s\":\"x\",\"z\":null}",
            Json.obj("ok" to true, "n" to 3, "s" to "x", "z" to null)
        )
        assertEquals("{}", Json.obj())
        assertEquals("[\"a\",\"b\"]", Json.arr(listOf("\"a\"", "\"b\"")))
        assertEquals("[]", Json.arr(emptyList()))
    }

    // -- Parser: round-trip ---------------------------------------------------

    @Test
    fun parseRoundTripsWrittenObject() {
        val text = Json.obj("action" to "tap", "x" to 100, "label" to "a\"b\nc")
        val m = Json.asObj(Json.parse(text))!!
        assertEquals("tap", m["action"])
        assertEquals(100, Json.asInt(m["x"]))
        assertEquals("a\"b\nc", m["label"])
    }

    @Test
    fun parseNestedTypes() {
        val root = Json.asObj(Json.parse("""{"a":{"b":[1,2.5,true,null,"s"]},"n":-7}"""))!!
        val inner = Json.asObj(root["a"])!!
        val list = Json.asList(inner["b"])!!
        assertEquals(5, list.size)
        assertEquals(1L, list[0])
        assertEquals(2.5, list[1])
        assertEquals(true, list[2])
        assertNull(list[3])
        assertEquals("s", list[4])
        assertEquals(-7, Json.asInt(root["n"]))
    }

    @Test
    fun parseScalarsAndEscapes() {
        assertEquals("hi", Json.parse("\"hi\""))
        assertEquals(true, Json.parse("true"))
        assertEquals(false, Json.parse("false"))
        assertNull(Json.parse("null"))
        assertEquals("aAb", Json.parse("\"a\\u0041b\""))
        assertEquals("a/b", Json.parse("\"a\\/b\""))
    }

    // -- Parser: tolerance promised in Json.kt header -------------------------

    @Test
    fun parseToleratesTrailingCommas() {
        val m = Json.asObj(Json.parse("""{"a":1,"b":2,}"""))!!
        assertEquals(1, Json.asInt(m["a"]))
        assertEquals(2, Json.asInt(m["b"]))
        assertEquals(listOf(1L, 2L, 3L), Json.asList(Json.parse("[1,2,3,]")))
    }

    @Test
    fun parseToleratesSingleQuotesAndTrailingJunk() {
        val m = Json.asObj(Json.parse("""{'action':'tap','x':5} // note"""))!!
        assertEquals("tap", m["action"])
        assertEquals(5, Json.asInt(m["x"]))
        assertEquals(1L, Json.asObj(Json.parse(""" {"a":1} trailing"""))!!["a"])
    }

    @Test
    fun parseSingleQuotedObjectWithTrailingComma() {
        val m = Json.asObj(Json.parse("{'action':'tap','x':7,}"))!!
        assertEquals("tap", m["action"])
        assertEquals(7, Json.asInt(m["x"]))
    }

    @Test
    fun parseEmptyContainers() {
        assertTrue(Json.asObj(Json.parse("{}"))!!.isEmpty())
        assertTrue(Json.asList(Json.parse("[ ]"))!!.isEmpty())
    }

    // -- Coercion helpers ------------------------------------------------------

    @Test
    fun asIntCoercesNumbersAndNumericStrings() {
        assertEquals(42, Json.asInt(42L))
        assertEquals(42, Json.asInt(42.9)) // truncates toward zero
        assertEquals(-3, Json.asInt("-3"))
        assertEquals(7, Json.asInt("nope", def = 7))
        assertEquals(7, Json.asInt(null, def = 7))
        assertEquals(0, Json.asInt(true))
    }

    @Test
    fun asLongAndAsFloatCoerce() {
        assertEquals(9_000_000_000L, Json.asLong(9_000_000_000L))
        assertEquals(12L, Json.asLong("12"))
        assertEquals(5L, Json.asLong("x", def = 5L))
        assertEquals(1.5f, Json.asFloat(1.5))
        assertEquals(2f, Json.asFloat("2"))
        assertEquals(0.25f, Json.asFloat(null, def = 0.25f))
    }

    @Test
    fun asBoolCoercesBooleansAndTrueString() {
        assertEquals(true, Json.asBool(true))
        assertEquals(false, Json.asBool(false))
        assertEquals(true, Json.asBool("true"))
        assertEquals(true, Json.asBool("TRUE"))
        // Any other string is false, even when the default is true.
        assertEquals(false, Json.asBool("false", def = true))
        assertEquals(false, Json.asBool("yes", def = true))
        // Non-string, non-boolean values fall back to the default.
        assertEquals(true, Json.asBool(null, def = true))
        assertEquals(true, Json.asBool(1, def = true))
    }

    @Test
    fun asStrAndCastsOnWrongTypes() {
        assertEquals("x", Json.asStr("x"))
        assertEquals("3", Json.asStr(3))
        assertNull(Json.asStr(null))
        assertNull(Json.asObj(Json.parse("[1]")))
        assertNull(Json.asList(Json.parse("""{"a":1}""")))
        assertNull(Json.asObj(null))
    }
}
