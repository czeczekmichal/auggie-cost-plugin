package com.github.mc.auggiecost.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

class AuggieLogParserTest {
    private val parser = AuggieLogParser()

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `parses sample gemini-code fixture into exact 7 turns summing to 0_077397376`() {
        val bytes = javaClass.getResourceAsStream("/fixtures/gemini-code-1796134754155.json")!!.use {
            it.readAllBytes()
        }
        val file = tempDir.resolve("gemini-code-1796134754155.json")
        Files.write(file, bytes)

        val result = parser.parseFile(file)
        assertFalse(result.isNonJson)
        assertEquals(0, result.skippedMalformedObjects)
        assertEquals("ca1bbca4-fceb-44d8-ba75-598953b06cd7", result.sessionId)
        assertEquals("C:/Users/...", result.sessionCwd)
        assertEquals(7, result.turns.size)
        assertEquals(bytes.size.toLong(), result.nextByteOffset)

        val totalCost = result.turns.fold(BigDecimal.ZERO) { acc, turn -> acc.add(turn.costUsd) }
        assertEquals(0, BigDecimal("0.077397376").compareTo(totalCost))
        assertEquals("$0.08", MonthlyCostAggregator.formatUsd(totalCost, 2))
        assertEquals("$0.0774", MonthlyCostAggregator.formatUsd(totalCost, 4))

        val firstTurn = result.turns.first()
        assertEquals("Q8P37PXrVFNongr0cc05BIB5NAAN1TVx6uBV5fCaOoY", firstTurn.dedupKey)
        assertEquals("gpt-6-2-sol", firstTurn.model)
        assertEquals(8590L, firstTurn.totalTokens)
        assertEquals("C:/Users/...", firstTurn.projectKey)
        assertEquals(0, BigDecimal.ZERO.compareTo(firstTurn.creditsConsumed))
        assertEquals(Instant.parse("2026-12-01T13:07:44.516Z"), firstTurn.timestamp)
    }

    @Test
    fun `supports incremental parsing carrying sessionCwd and sessionId across incomplete writes`() {
        val file = tempDir.resolve("sessions-v2").resolve("--C--Users--Proj---").resolve("session.jsonl")
        Files.createDirectories(file.parent)

        val sessionLine = """{"type":"session","version":3,"id":"sess-42","timestamp":"2026-12-01T10:00:00Z","cwd":"C:\\Users\\demo\\my-app\\"}"""
        val turn1 = """{"type":"message","id":"m1","timestamp":"2026-12-01T10:01:00Z","message":{"role":"assistant","model":"claude-sonnet-4","requestId":"req-1","usage":{"totalTokens":100},"billingMetadata":{"transaction_id":"tx-1","cost_usd":"0.015","credits_consumed":1.5}}}"""
        val partialTurn2 = """{"type":"message","id":"m2","timestamp":"2026-12-01T10:02:00Z","message":{"role":"assistant","""

        Files.writeString(file, "$sessionLine\n$turn1\n$partialTurn2", StandardCharsets.UTF_8)

        val pass1 = parser.parseFile(file)
        assertEquals("sess-42", pass1.sessionId)
        assertEquals("""C:\Users\demo\my-app\""", pass1.sessionCwd)
        assertEquals(1, pass1.turns.size)
        assertEquals("C:/Users/demo/my-app", pass1.turns[0].projectKey)

        val remainderTurn2 = """"model":"claude-sonnet-4","usage":{"totalTokens":250},"billingMetadata":{"transaction_id":"tx-2","cost_usd":"0.025","credits_consumed":2.5}}}"""
        Files.writeString(file, "$remainderTurn2\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND)

        val pass2 = parser.parseFile(
            path = file,
            startOffset = pass1.nextByteOffset,
            initialSessionCwd = pass1.sessionCwd,
            initialSessionId = pass1.sessionId,
        )
        assertEquals(1, pass2.turns.size)
        val t2 = pass2.turns[0]
        assertEquals("tx-2", t2.dedupKey)
        assertEquals("sess-42", t2.sessionId)
        assertEquals("C:/Users/demo/my-app", t2.projectKey)
        assertEquals(0, BigDecimal("0.025").compareTo(t2.costUsd))
        assertEquals(0, BigDecimal("2.5").compareTo(t2.creditsConsumed))
        assertEquals(250L, t2.totalTokens)
    }

    @Test
    fun `skips malformed middle objects and continues parsing valid turns`() {
        val file = tempDir.resolve("corrupted-middle.jsonl")
        val content = listOf(
            """{"type":"session","id":"s1","cwd":"/tmp/proj"}""",
            """{"type":"message","id":"1","timestamp":"2026-12-01T10:00:00Z","message":{"role":"assistant","billingMetadata":{"transaction_id":"t1","cost_usd":"0.10"}}}""",
            """{"type":"message","broken": }""",
            """{corrupted_object_without_colon}""",
            """{"type":"message","id":"2","timestamp":"2026-12-01T10:05:00Z","message":{"role":"assistant","billingMetadata":{"transaction_id":"t2","cost_usd":"0.20"}}}""",
        ).joinToString("\n")
        Files.writeString(file, content, StandardCharsets.UTF_8)

        val result = parser.parseFile(file)
        assertFalse(result.isNonJson)
        assertEquals(2, result.skippedMalformedObjects)
        assertEquals(listOf("t1", "t2"), result.turns.map { it.dedupKey })
        assertEquals(0, BigDecimal("0.30").compareTo(result.turns.fold(BigDecimal.ZERO) { a, b -> a + b.costUsd }))
    }

    @Test
    fun `handles cost fallbacks malformed cost strings credits timestamp and model fallbacks`() {
        val file = tempDir.resolve("sessions-v2").resolve("--C--Users--IdeaProjects-v1---").resolve("variants.jsonl")
        Files.createDirectories(file.parent)

        val lines = listOf(
            // 1. Trimmed cost_usd + credits_consumed string + responseModel fallback + message.timestamp fallback
            """{"type":"message","id":"e1","message":{"role":"assistant","model":"","responseModel":"gemini-pro-preview","timestamp":1796130460647,"usage":{"totalTokens":"500","cost":{"total":0.99}},"billingMetadata":{"transaction_id":"","cost_usd":"  0.05  ","credits_consumed":"3.25"}}}""",
            // 2. Malformed cost_usd -> fallback to usage.cost.total + effective_model_name fallback + dedupKey requestId fallback
            """{"type":"message","id":"e2","timestamp":"2026-12-01T12:00:00Z","message":{"role":"assistant","requestId":"req-2","usage":{"totalTokens":700,"cost":{"total":0.042}},"billingMetadata":{"cost_usd":"NaN","credits_consumed":"bad","effective_model_name":"effective-model"}}}""",
            // 3. Both cost_usd and usage.cost.total malformed/missing -> BigDecimal.ZERO + unknown model + fallback dedupKey
            """{"type":"message","id":"e3","timestamp":"2026-12-01T12:05:00+02:00","message":{"role":"assistant","usage":{"cost":{"total":"not-a-num"}},"billingMetadata":{"cost_usd":true}}}""",
            // 4. Both timestamps missing/unparseable -> skipped
            """{"type":"message","id":"e4","timestamp":"not-a-date","message":{"role":"assistant","timestamp":"bad-epoch","billingMetadata":{"transaction_id":"tx-skip","cost_usd":"99.00"}}}""",
            // 5. User and toolResult messages -> ignored
            """{"type":"message","id":"e5","timestamp":"2026-12-01T12:10:00Z","message":{"role":"user"}}""",
        )
        Files.writeString(file, lines.joinToString("\n"), StandardCharsets.UTF_8)

        val result = parser.parseFile(file)
        assertFalse(result.isNonJson)
        assertEquals(0, result.skippedMalformedObjects)
        assertNull(result.sessionCwd)
        assertNull(result.sessionId)
        assertEquals(3, result.turns.size)

        val t1 = result.turns[0]
        assertEquals(0, BigDecimal("0.05").compareTo(t1.costUsd))
        assertEquals(0, BigDecimal("3.25").compareTo(t1.creditsConsumed))
        assertEquals(500L, t1.totalTokens)
        assertEquals("gemini-pro-preview", t1.model)
        assertEquals(Instant.ofEpochMilli(1796130460647L), t1.timestamp)
        assertEquals("C:/Users/IdeaProjects-v1", t1.projectKey)
        assertTrue(t1.dedupKey.endsWith(":e1"))

        val t2 = result.turns[1]
        assertEquals("req-2", t2.dedupKey)
        assertEquals(0, BigDecimal("0.042").compareTo(t2.costUsd))
        assertEquals(0, BigDecimal.ZERO.compareTo(t2.creditsConsumed))
        assertEquals(700L, t2.totalTokens)
        assertEquals("effective-model", t2.model)

        val t3 = result.turns[2]
        assertEquals(0, BigDecimal.ZERO.compareTo(t3.costUsd))
        assertEquals("unknown", t3.model)
        assertEquals(Instant.parse("2026-12-01T10:05:00Z"), t3.timestamp)
        assertTrue(t3.dedupKey.endsWith(":e3"))
    }

    @Test
    fun `returns isNonJson true for binary file`() {
        val binary = tempDir.resolve("blob.bin")
        Files.write(binary, byteArrayOf(0x00, 0x01, 0x02, 0x03))

        val result = parser.parseFile(binary)
        assertTrue(result.isNonJson)
        assertTrue(result.turns.isEmpty())
        assertEquals(0L, result.nextByteOffset)
    }

    @Test
    fun `decodes project directory names cleanly for nested subagent paths`() {
        val subagentFile = tempDir
            .resolve("sessions-v2")
            .resolve("--Users--michal--my-repo--")
            .resolve("subagents")
            .resolve("child.jsonl")
        Files.createDirectories(subagentFile.parent)
        Files.writeString(
            subagentFile,
            """{"type":"message","id":"sub1","timestamp":"2026-12-01T12:00:00Z","message":{"role":"assistant","billingMetadata":{"transaction_id":"sub-tx","cost_usd":"0.01"}}}""",
        )

        val result = parser.parseFile(subagentFile)
        assertEquals(1, result.turns.size)
        assertEquals("/Users/michal/my-repo", result.turns[0].projectKey)
    }

    @Test
    fun `falls back dedupKey to startOffset when transaction_id requestId and entry id are missing`() {
        val file = tempDir.resolve("missing-ids.jsonl")
        val line1 = """{"type":"message","timestamp":"2026-12-01T10:00:00Z","message":{"role":"assistant","usage":{"totalTokens":"12.5"},"billingMetadata":{"cost_usd":"0.01"}}}"""
        val line2 = """{"type":"message","timestamp":"2026-12-01T10:01:00Z","message":{"role":"assistant","billingMetadata":{"cost_usd":"0.02"}}}"""
        Files.writeString(file, "$line1\n$line2\n", StandardCharsets.UTF_8)

        val result = parser.parseFile(file)
        assertEquals(2, result.turns.size)
        assertTrue(result.turns[0].dedupKey.endsWith(":0"))
        assertEquals(0L, result.turns[0].totalTokens)
        val expectedSecondOffset = line1.toByteArray(StandardCharsets.UTF_8).size + 1
        assertTrue(result.turns[1].dedupKey.endsWith(":$expectedSecondOffset"))
    }
}
