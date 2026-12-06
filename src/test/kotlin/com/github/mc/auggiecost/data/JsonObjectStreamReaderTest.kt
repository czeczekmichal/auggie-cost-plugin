package com.github.mc.auggiecost.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class JsonObjectStreamReaderTest {
    private val reader = JsonObjectStreamReader()

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `splits all 23 pretty-printed objects from sample fixture`() {
        val bytes = javaClass.getResourceAsStream("/fixtures/gemini-code-1796134754155.json")!!.use {
            it.readAllBytes()
        }
        val file = tempDir.resolve("gemini-code.json")
        Files.write(file, bytes)

        val result = reader.read(file)
        assertFalse(result.isNonJson)
        assertEquals(23, result.objects.size)
        assertEquals(bytes.size.toLong(), result.nextByteOffset)
        assertTrue(result.objects.first().rawJson.contains("\"type\": \"session\""))
        assertTrue(result.objects.last().rawJson.contains("\"type\": \"session_info\""))
    }

    @Test
    fun `handles single-line jsonl with LF and CRLF without trailing newline`() {
        val file = tempDir.resolve("mixed-newlines.jsonl")
        val content = "{\"id\":1}\r\n{\"id\":2}\n{\"id\":3}"
        Files.writeString(file, content, StandardCharsets.UTF_8)

        val result = reader.read(file)
        assertFalse(result.isNonJson)
        assertEquals(listOf("{\"id\":1}", "{\"id\":2}", "{\"id\":3}"), result.objects.map { it.rawJson })
        assertEquals(content.toByteArray(StandardCharsets.UTF_8).size.toLong(), result.nextByteOffset)
    }

    @Test
    fun `handles UTF-8 BOM across tiny buffer boundaries`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val jsonBytes = "{\"k\":\"ąęć\"}\n{\"k\":\"🚀\"}".toByteArray(StandardCharsets.UTF_8)
        val file = tempDir.resolve("bom.jsonl")
        Files.write(file, bom + jsonBytes)

        for (bufSize in listOf(1, 2, 3, 5, 64)) {
            val result = reader.read(file, startByteOffset = 0L, bufferSize = bufSize)
            assertFalse(result.isNonJson, "bufferSize=$bufSize")
            assertEquals(2, result.objects.size, "bufferSize=$bufSize")
            assertEquals("{\"k\":\"ąęć\"}", result.objects[0].rawJson)
            assertEquals("{\"k\":\"🚀\"}", result.objects[1].rawJson)
            assertEquals(3L, result.objects[0].startOffset)
            assertEquals((bom.size + jsonBytes.size).toLong(), result.nextByteOffset)
        }
    }

    @Test
    fun `rejects non-json files and binary files with null bytes immediately`() {
        val dsStore = tempDir.resolve(".DS_Store")
        Files.write(dsStore, byteArrayOf(0x00, 0x00, 0x00, 0x01, 'B'.code.toByte(), 'u'.code.toByte(), 'd'.code.toByte()))
        val dsResult = reader.read(dsStore)
        assertTrue(dsResult.isNonJson)
        assertTrue(dsResult.objects.isEmpty())
        assertEquals(0L, dsResult.nextByteOffset)

        val plainText = tempDir.resolve("notes.txt")
        Files.writeString(plainText, "   \n  hello world")
        val textResult = reader.read(plainText)
        assertTrue(textResult.isNonJson)
        assertTrue(textResult.objects.isEmpty())
        assertEquals(0L, textResult.nextByteOffset)

        val jsonArray = tempDir.resolve("array.json")
        Files.writeString(jsonArray, "[{\"type\":\"session\"}]")
        val arrayResult = reader.read(jsonArray)
        assertTrue(arrayResult.isNonJson)
        assertTrue(arrayResult.objects.isEmpty())
        assertEquals(0L, arrayResult.nextByteOffset)

        val nulInsideFirstObject = tempDir.resolve("binary-brace.bin")
        Files.write(nulInsideFirstObject, byteArrayOf('{'.code.toByte(), 0x00, '}'.code.toByte()))
        val nulResult = reader.read(nulInsideFirstObject)
        assertTrue(nulResult.isNonJson)
        assertTrue(nulResult.objects.isEmpty())
        assertEquals(0L, nulResult.nextByteOffset)

        val truncatedFakeBom = tempDir.resolve("fake-bom.bin")
        Files.write(truncatedFakeBom, byteArrayOf(0xEF.toByte(), 0xBB.toByte()))
        val fakeBomResult = reader.read(truncatedFakeBom)
        assertTrue(fakeBomResult.isNonJson)
        assertEquals(0L, fakeBomResult.nextByteOffset)

        val nulAfterFirstObject = tempDir.resolve("binary-later.bin")
        Files.write(nulAfterFirstObject, "{\"a\":1}\u0000".toByteArray(StandardCharsets.UTF_8))
        val nulLaterResult = reader.read(nulAfterFirstObject)
        assertTrue(nulLaterResult.isNonJson)
        assertTrue(nulLaterResult.objects.isEmpty())
        assertEquals(0L, nulLaterResult.nextByteOffset)
    }

    @Test
    fun `returns empty non-error result for empty or whitespace-only files`() {
        val empty = tempDir.resolve("empty.jsonl")
        Files.write(empty, byteArrayOf())
        val emptyRes = reader.read(empty)
        assertFalse(emptyRes.isNonJson)
        assertTrue(emptyRes.objects.isEmpty())
        assertEquals(0L, emptyRes.nextByteOffset)

        val spaces = tempDir.resolve("spaces.jsonl")
        Files.writeString(spaces, "  \n\t  ")
        val spaceRes = reader.read(spaces)
        assertFalse(spaceRes.isNonJson)
        assertTrue(spaceRes.objects.isEmpty())
        assertEquals(0L, spaceRes.nextByteOffset)
    }

    @Test
    fun `respects braces inside escaped strings and multi-byte UTF-8 across 1-byte buffer boundaries`() {
        val obj1 = """{"text":"braces { } and quote \" and backslash \\\" }","nested":{"x":1}}"""
        val obj2 = """{"pl":"zażółć gęślą jaźń","jp":"日本語テスト","emoji":"🚀🎉"}"""
        val file = tempDir.resolve("escapes-utf8.jsonl")
        Files.writeString(file, "$obj1\n$obj2\n", StandardCharsets.UTF_8)

        for (bufSize in listOf(1, 2, 3, 7)) {
            val result = reader.read(file, startByteOffset = 0L, bufferSize = bufSize)
            assertFalse(result.isNonJson, "bufferSize=$bufSize")
            assertEquals(listOf(obj1, obj2), result.objects.map { it.rawJson }, "bufferSize=$bufSize")
        }
    }

    @Test
    fun `handles incremental tailing and incomplete trailing object recovery`() {
        val file = tempDir.resolve("tailing.jsonl")
        val firstLine = """{"id":"1","text":"ok"}"""
        val partialSecond = """{"id":"2","text":"in-flight """
        Files.writeString(file, "$firstLine\n$partialSecond", StandardCharsets.UTF_8)

        val pass1 = reader.read(file)
        assertFalse(pass1.isNonJson)
        assertEquals(listOf(firstLine), pass1.objects.map { it.rawJson })
        assertEquals(firstLine.toByteArray(StandardCharsets.UTF_8).size.toLong(), pass1.nextByteOffset)

        val restOfSecond = """write"}"""
        val thirdLine = """{"id":"3","text":"done"}"""
        Files.writeString(
            file,
            "$restOfSecond\n$thirdLine\n",
            StandardCharsets.UTF_8,
            StandardOpenOption.APPEND,
        )

        val pass2 = reader.read(file, startByteOffset = pass1.nextByteOffset)
        assertFalse(pass2.isNonJson)
        assertEquals(
            listOf("""{"id":"2","text":"in-flight write"}""", thirdLine),
            pass2.objects.map { it.rawJson },
        )

        val pass3 = reader.read(file, startByteOffset = pass2.nextByteOffset)
        assertFalse(pass3.isNonJson)
        assertTrue(pass3.objects.isEmpty())
        assertEquals(pass2.nextByteOffset, pass3.nextByteOffset)
    }
}
