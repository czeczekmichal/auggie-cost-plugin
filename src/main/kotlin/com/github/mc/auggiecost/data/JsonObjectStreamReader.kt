package com.github.mc.auggiecost.data

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * A single complete JSON object slice extracted from a byte stream along with its file byte range.
 */
data class StreamedJsonObject(
    val rawJson: String,
    val startOffset: Long,
    val endOffset: Long,
)

/**
 * Result of streaming JSON objects from a file starting at a given byte offset.
 */
data class JsonStreamReadResult(
    val objects: List<StreamedJsonObject>,
    val nextByteOffset: Long,
    val isNonJson: Boolean,
)

/**
 * Metadata returned by [JsonObjectStreamReader.forEachObject].
 */
data class JsonStreamScanResult(
    val nextByteOffset: Long,
    val isNonJson: Boolean,
)

/**
 * Streaming UTF-8 JSON object splitter backed by [FileChannel].
 *
 * Supports both single-line `.jsonl` logs and concatenated multi-line JSON objects, optional UTF-8 BOM
 * at offset 0, fast non-JSON rejection, multi-byte UTF-8 sequences split across buffer boundaries,
 * and incomplete trailing writes.
 */
class JsonObjectStreamReader(
    private val defaultBufferSize: Int = DEFAULT_BUFFER_SIZE,
) {
    init {
        require(defaultBufferSize > 0) { "defaultBufferSize must be positive, got $defaultBufferSize" }
    }

    private enum class BomState {
        PENDING,
        MATCHED_EF,
        MATCHED_EF_BB,
        DONE,
    }

    /**
     * Reads all complete JSON objects from [path] starting at [startByteOffset].
     */
    fun read(
        path: Path,
        startByteOffset: Long = 0L,
        bufferSize: Int = defaultBufferSize,
    ): JsonStreamReadResult {
        val objects = mutableListOf<StreamedJsonObject>()
        val scanResult = forEachObject(path, startByteOffset, bufferSize) { obj ->
            objects.add(obj)
        }
        return JsonStreamReadResult(
            objects = if (scanResult.isNonJson) emptyList() else objects,
            nextByteOffset = scanResult.nextByteOffset,
            isNonJson = scanResult.isNonJson,
        )
    }

    /**
     * Streams each complete JSON object from [path] starting at [startByteOffset] in O(1) memory
     * relative to the file size (buffering only the current object being parsed).
     */
    fun forEachObject(
        path: Path,
        startByteOffset: Long = 0L,
        bufferSize: Int = defaultBufferSize,
        onObject: (StreamedJsonObject) -> Unit,
    ): JsonStreamScanResult {
        require(startByteOffset >= 0L) { "startByteOffset must be non-negative, got $startByteOffset" }
        require(bufferSize > 0) { "bufferSize must be positive, got $bufferSize" }

        FileChannel.open(path, StandardOpenOption.READ).use { channel ->
            val fileSize = channel.size()
            if (startByteOffset >= fileSize) {
                return JsonStreamScanResult(nextByteOffset = startByteOffset, isNonJson = false)
            }

            channel.position(startByteOffset)
            val byteBuffer = ByteBuffer.allocate(bufferSize)
            val backingArray = byteBuffer.array()

            var fileOffset = startByteOffset
            var lastCompleteEndOffset = startByteOffset
            var bomState = if (startByteOffset == 0L) BomState.PENDING else BomState.DONE

            var seenFirstObjectStart = false

            var depth = 0
            var inString = false
            var escaped = false
            var currentObjectStartOffset = -1L
            var objectBytes = ByteArrayOutputStream(INITIAL_OBJECT_BUFFER_BYTES)

            while (true) {
                byteBuffer.clear()
                val bytesRead = channel.read(byteBuffer)
                if (bytesRead < 0) break
                if (bytesRead == 0) continue

                for (i in 0 until bytesRead) {
                    val b = backingArray[i]
                    val currentPos = fileOffset
                    fileOffset++

                    when (bomState) {
                        BomState.PENDING -> {
                            if (b == BOM_0) {
                                bomState = BomState.MATCHED_EF
                                continue
                            } else {
                                bomState = BomState.DONE
                            }
                        }

                        BomState.MATCHED_EF -> {
                            if (b == BOM_1) {
                                bomState = BomState.MATCHED_EF_BB
                                continue
                            } else {
                                return JsonStreamScanResult(nextByteOffset = 0L, isNonJson = true)
                            }
                        }

                        BomState.MATCHED_EF_BB -> {
                            if (b == BOM_2) {
                                bomState = BomState.DONE
                                continue
                            } else {
                                return JsonStreamScanResult(nextByteOffset = 0L, isNonJson = true)
                            }
                        }

                        BomState.DONE -> Unit
                    }

                    // Raw NUL bytes are illegal in JSON; treat binary headers/files as non-JSON when scanning from offset 0.
                    if (b == NUL_BYTE && startByteOffset == 0L) {
                        return JsonStreamScanResult(nextByteOffset = 0L, isNonJson = true)
                    }

                    if (depth == 0) {
                        if (isJsonWhitespace(b)) {
                            continue
                        }
                        if (b == OPEN_BRACE) {
                            seenFirstObjectStart = true
                            depth = 1
                            inString = false
                            escaped = false
                            currentObjectStartOffset = currentPos
                            objectBytes.reset()
                            objectBytes.write(b.toInt() and 0xFF)
                        } else if (startByteOffset == 0L && !seenFirstObjectStart) {
                            return JsonStreamScanResult(nextByteOffset = 0L, isNonJson = true)
                        }
                        // Otherwise ignore stray non-whitespace bytes outside objects so later records can still recover.
                    } else {
                        objectBytes.write(b.toInt() and 0xFF)
                        if (inString) {
                            if (escaped) {
                                escaped = false
                            } else if (b == BACKSLASH) {
                                escaped = true
                            } else if (b == QUOTE) {
                                inString = false
                            }
                        } else {
                            when (b) {
                                QUOTE -> inString = true
                                OPEN_BRACE -> depth++
                                CLOSE_BRACE -> {
                                    depth--
                                    if (depth == 0) {
                                        val endOffset = fileOffset
                                        val rawJson = objectBytes.toString(StandardCharsets.UTF_8)
                                        onObject(
                                            StreamedJsonObject(
                                                rawJson = rawJson,
                                                startOffset = currentObjectStartOffset,
                                                endOffset = endOffset,
                                            ),
                                        )
                                        lastCompleteEndOffset = endOffset
                                        if (objectBytes.size() > MAX_RETAINED_OBJECT_BUFFER_BYTES) {
                                            objectBytes = ByteArrayOutputStream(INITIAL_OBJECT_BUFFER_BYTES)
                                        } else {
                                            objectBytes.reset()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (bomState == BomState.MATCHED_EF || bomState == BomState.MATCHED_EF_BB) {
                return JsonStreamScanResult(nextByteOffset = 0L, isNonJson = true)
            }

            return JsonStreamScanResult(nextByteOffset = lastCompleteEndOffset, isNonJson = false)
        }
    }

    private companion object {
        const val DEFAULT_BUFFER_SIZE = 16 * 1024
        const val INITIAL_OBJECT_BUFFER_BYTES = 1024
        const val MAX_RETAINED_OBJECT_BUFFER_BYTES = 64 * 1024

        const val NUL_BYTE: Byte = 0
        const val OPEN_BRACE: Byte = '{'.code.toByte()
        const val CLOSE_BRACE: Byte = '}'.code.toByte()
        const val QUOTE: Byte = '"'.code.toByte()
        const val BACKSLASH: Byte = '\\'.code.toByte()

        const val BOM_0: Byte = 0xEF.toByte()
        const val BOM_1: Byte = 0xBB.toByte()
        const val BOM_2: Byte = 0xBF.toByte()

        fun isJsonWhitespace(b: Byte): Boolean =
            b == ' '.code.toByte() ||
                b == '\t'.code.toByte() ||
                b == '\n'.code.toByte() ||
                b == '\r'.code.toByte()
    }
}
