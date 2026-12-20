package com.aicove.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID

class HeaderPlaceholdersTest {

    @Test
    fun dynamicPlaceholders_shareOneValueWithinRequest() {
        val resolved = resolveCustomHeaders(
            mapOf(
                "x-client-request-id" to "{{UUID}}",
                "x-codex-window-id" to "{{UUID}}",
                "x-hex" to "{{UUID_HEX}}"
            ),
            sessionId = "sess-1",
            apiKey = "k"
        )

        val plain = resolved.getValue("x-client-request-id")
        assertEquals(plain, resolved.getValue("x-codex-window-id"))
        assertEquals(plain.replace("-", ""), resolved.getValue("x-hex"))
        assertEquals(plain, UUID.fromString(plain).toString())
    }

    @Test
    fun randomUuid_changesBetweenRequests() {
        val headers = mapOf("x-client-request-id" to "{{UUID}}")
        val first = resolveCustomHeaders(headers, "sess-1", "k").getValue("x-client-request-id")
        val second = resolveCustomHeaders(headers, "sess-1", "k").getValue("x-client-request-id")

        assertNotEquals(first, second)
    }

    @Test
    fun sessionUuid_isStableForSameSessionAndDiffersAcrossSessions() {
        val headers = mapOf("session-id" to "{{SESSION_UUID}}")
        val a1 = resolveCustomHeaders(headers, "sess-a", "k").getValue("session-id")
        val a2 = resolveCustomHeaders(headers, "sess-a", "k").getValue("session-id")
        val b = resolveCustomHeaders(headers, "sess-b", "k").getValue("session-id")

        assertEquals(a1, a2)
        assertNotEquals(a1, b)
        assertEquals(UUID.fromString(a1), UUID.nameUUIDFromBytes("sess-a".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun sessionUuid_isRandomButValidWhenNoSession() {
        val value = resolveCustomHeaders(
            mapOf("session-id" to "{{SESSION_UUID}}"),
            sessionId = null,
            apiKey = "k"
        ).getValue("session-id")

        assertTrue(value.isNotBlank())
        assertEquals(value, UUID.fromString(value).toString())
    }

    @Test
    fun sessionUuid_isReplacedBeforeSessionIdPrefix() {
        val resolved = resolveCustomHeaders(
            mapOf("x" to "{{SESSION_UUID}}|{{SESSION_ID}}"),
            sessionId = "sess-1",
            apiKey = "k"
        )

        val parts = resolved.getValue("x").split("|")
        assertEquals(2, parts.size)
        assertEquals(UUID.nameUUIDFromBytes("sess-1".toByteArray(Charsets.UTF_8)).toString(), parts[0])
        assertEquals("sess-1", parts[1])
    }

    @Test
    fun timestampAndIso8601_areDerivedFromSameInstant() {
        val before = System.currentTimeMillis()
        val resolved = resolveCustomHeaders(
            mapOf("ts" to "{{TIMESTAMP}}", "iso" to "{{ISO8601}}"),
            sessionId = "sess-1",
            apiKey = "k"
        )
        val after = System.currentTimeMillis()

        val millis = resolved.getValue("ts").toLong()
        assertTrue(millis in before..after)
        assertEquals(Instant.ofEpochMilli(millis).toString(), resolved.getValue("iso"))
    }

    @Test
    fun randomHex_hasRequestedLengthAndIsLowercaseHex() {
        val resolved = resolveCustomHeaders(
            mapOf("r8" to "{{RANDOM_8}}", "r16" to "{{RANDOM_16}}"),
            sessionId = "sess-1",
            apiKey = "k"
        )

        val hex = Regex("^[0-9a-f]+$")
        // randomHex(bytes) 产出 bytes*2 个十六进制字符
        assertEquals(16, resolved.getValue("r8").length)
        assertEquals(32, resolved.getValue("r16").length)
        assertTrue(hex.matches(resolved.getValue("r8")))
        assertTrue(hex.matches(resolved.getValue("r16")))
    }

    @Test
    fun staticPlaceholders_stillWorkThroughCore() {
        val resolved = resolveCustomHeaders(
            mapOf("X-Session" to "{{SESSION_ID}}", "X-Auth" to "Bearer {{API_KEY}}"),
            sessionId = "sess-123",
            apiKey = "sk-abc"
        )

        assertEquals(
            mapOf("X-Session" to "sess-123", "X-Auth" to "Bearer sk-abc"),
            resolved
        )
    }
}
