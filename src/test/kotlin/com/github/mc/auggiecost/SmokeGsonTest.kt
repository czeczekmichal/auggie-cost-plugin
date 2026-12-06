package com.github.mc.auggiecost

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmokeGsonTest {

    @Test
    fun `bundled gson parses json snippet`() {
        val json = """
            {
              "type": "message",
              "message": {
                "role": "assistant",
                "billingMetadata": {
                  "cost_usd": "0.0287744"
                }
              }
            }
        """.trimIndent()

        val root = JsonParser.parseString(json).asJsonObject
        assertEquals("message", root.get("type").asString)

        val costUsd = root.getAsJsonObject("message")
            .getAsJsonObject("billingMetadata")
            .get("cost_usd")
            .asString
        assertEquals("0.0287744", costUsd)
    }

    @Test
    fun `sample session fixture is loadable from classpath`() {
        val stream = SmokeGsonTest::class.java.getResourceAsStream("/fixtures/gemini-code-1796134754155.json")
        assertNotNull(stream, "Expected test fixture on classpath at /fixtures/gemini-code-1796134754155.json")

        val content = stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertTrue(content.isNotBlank(), "Fixture content must not be blank")
        assertTrue(content.contains("\"type\": \"session\""), "Fixture should contain a session header record")
    }
}
