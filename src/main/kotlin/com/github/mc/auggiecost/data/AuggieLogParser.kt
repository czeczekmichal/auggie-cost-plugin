package com.github.mc.auggiecost.data

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * Parses Auggie session files (`.jsonl` or concatenated multi-line JSON objects) incrementally
 * using [JsonObjectStreamReader] and IntelliJ's bundled `com.google.gson.JsonParser`.
 */
class AuggieLogParser(
    private val streamReader: JsonObjectStreamReader = JsonObjectStreamReader(),
) {
    /**
     * Parses [path] starting at [startOffset], carrying forward [initialSessionCwd] and
     * [initialSessionId] when reading incrementally from mid-file.
     */
    fun parseFile(
        path: Path,
        startOffset: Long = 0L,
        initialSessionCwd: String? = null,
        initialSessionId: String? = null,
    ): ParsedFileResult {
        val turns = mutableListOf<AuggieTurnRecord>()
        var sessionCwd = initialSessionCwd?.trim()?.takeIf { it.isNotEmpty() }
        var sessionId = initialSessionId?.trim()?.takeIf { it.isNotEmpty() }
        var skippedMalformedObjects = 0
        val normalizedFilePath = canonicalOrNormalizedPathString(path)

        val scanResult = streamReader.forEachObject(path, startOffset) { streamedObj ->
            val root = parseJsonObjectOrNull(streamedObj, path)
            if (root == null) {
                skippedMalformedObjects++
                return@forEachObject
            }

            when (root.optNonBlankString("type")) {
                TYPE_SESSION -> {
                    root.optNonBlankString("id")?.let { sessionId = it }
                    root.optNonBlankString("cwd")?.let { sessionCwd = it }
                }

                TYPE_MESSAGE -> {
                    val turn = parseAssistantMessage(
                        root = root,
                        streamedObj = streamedObj,
                        sessionId = sessionId,
                        sessionCwd = sessionCwd,
                        filePath = path,
                        normalizedFilePath = normalizedFilePath,
                    )
                    if (turn != null) {
                        turns.add(turn)
                    }
                }
            }
        }

        if (scanResult.isNonJson) {
            return ParsedFileResult(
                turns = emptyList(),
                sessionCwd = sessionCwd,
                sessionId = sessionId,
                nextByteOffset = 0L,
                isNonJson = true,
                skippedMalformedObjects = 0,
            )
        }

        return ParsedFileResult(
            turns = turns,
            sessionCwd = sessionCwd,
            sessionId = sessionId,
            nextByteOffset = scanResult.nextByteOffset,
            isNonJson = false,
            skippedMalformedObjects = skippedMalformedObjects,
        )
    }

    private fun parseJsonObjectOrNull(streamedObj: StreamedJsonObject, path: Path): JsonObject? {
        if (streamedObj.rawJson.indexOf('\u0000') >= 0) {
            LOG.warn("Skipping JSON object containing NUL byte in $path at offset ${streamedObj.startOffset}")
            return null
        }
        return try {
            val parsed = JsonParser.parseString(streamedObj.rawJson)
            if (!parsed.isJsonObject) {
                LOG.warn("Skipping non-object JSON element in $path at offset ${streamedObj.startOffset}")
                null
            } else {
                parsed.asJsonObject
            }
        } catch (ex: JsonParseException) {
            LOG.warn(
                "Skipping malformed JSON object in $path at offset ${streamedObj.startOffset}: ${ex.message}",
                ex,
            )
            null
        } catch (ex: IllegalStateException) {
            LOG.warn(
                "Skipping unexpected JSON structure in $path at offset ${streamedObj.startOffset}: ${ex.message}",
                ex,
            )
            null
        }
    }

    private fun parseAssistantMessage(
        root: JsonObject,
        streamedObj: StreamedJsonObject,
        sessionId: String?,
        sessionCwd: String?,
        filePath: Path,
        normalizedFilePath: String,
    ): AuggieTurnRecord? {
        val messageObj = root.optObject("message") ?: return null
        if (messageObj.optNonBlankString("role") != ROLE_ASSISTANT) {
            return null
        }

        val timestamp = parseTurnTimestamp(root, messageObj)
        if (timestamp == null) {
            LOG.warn("Skipping assistant turn without parseable timestamp in $filePath at offset ${streamedObj.startOffset}")
            return null
        }

        val billingMetadata = messageObj.optObject("billingMetadata")
        val usage = messageObj.optObject("usage")
        val usageCost = usage?.optObject("cost")

        val costUsd = parseBigDecimal(billingMetadata?.get("cost_usd"), "billingMetadata.cost_usd")
            ?: parseBigDecimal(usageCost?.get("total"), "usage.cost.total")
            ?: BigDecimal.ZERO

        val creditsConsumed = parseBigDecimal(
            billingMetadata?.get("credits_consumed"),
            "billingMetadata.credits_consumed",
        ) ?: BigDecimal.ZERO

        val totalTokens = parseLong(usage?.get("totalTokens"), "usage.totalTokens") ?: 0L

        val entryId = root.optNonBlankString("id")
        val dedupKey = billingMetadata?.optNonBlankString("transaction_id")
            ?: messageObj.optNonBlankString("requestId")
            ?: "${sessionId ?: normalizedFilePath}:${entryId ?: streamedObj.startOffset}"

        val model = messageObj.optNonBlankString("model")
            ?: messageObj.optNonBlankString("responseModel")
            ?: billingMetadata?.optNonBlankString("effective_model_name")
            ?: UNKNOWN_MODEL

        val projectKey = resolveProjectKey(sessionCwd, filePath)

        return AuggieTurnRecord(
            dedupKey = dedupKey,
            timestamp = timestamp,
            costUsd = costUsd,
            creditsConsumed = creditsConsumed,
            totalTokens = totalTokens,
            model = model,
            projectKey = projectKey,
            sessionId = sessionId,
        )
    }

    private fun parseTurnTimestamp(root: JsonObject, messageObj: JsonObject): Instant? {
        return parseIsoTimestamp(root.get("timestamp"))
            ?: parseEpochOrIsoTimestamp(messageObj.get("timestamp"))
    }

    private fun parseIsoTimestamp(element: JsonElement?): Instant? {
        if (element == null || element.isJsonNull || !element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (!primitive.isString) return null
        val raw = primitive.asString.trim()
        if (raw.isEmpty()) return null
        return try {
            Instant.parse(raw)
        } catch (_: DateTimeParseException) {
            try {
                OffsetDateTime.parse(raw).toInstant()
            } catch (ex: DateTimeParseException) {
                LOG.debug("Failed to parse ISO timestamp '$raw'", ex)
                null
            }
        }
    }

    private fun parseEpochOrIsoTimestamp(element: JsonElement?): Instant? {
        if (element == null || element.isJsonNull || !element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (primitive.isNumber) {
            val epochMs = parseLong(primitive, "message.timestamp") ?: return null
            return Instant.ofEpochMilli(epochMs)
        }
        if (primitive.isString) {
            val raw = primitive.asString.trim()
            if (raw.isEmpty()) return null
            raw.toLongOrNull()?.let { return Instant.ofEpochMilli(it) }
            return parseIsoTimestamp(primitive)
        }
        return null
    }

    private fun parseBigDecimal(element: JsonElement?, fieldName: String): BigDecimal? {
        if (element == null || element.isJsonNull || !element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (!primitive.isString && !primitive.isNumber) return null
        val raw = primitive.asString.trim()
        if (raw.isEmpty()) return null
        return try {
            BigDecimal(raw)
        } catch (ex: NumberFormatException) {
            LOG.debug("Ignoring malformed BigDecimal in $fieldName: '$raw'", ex)
            null
        }
    }

    private fun parseLong(element: JsonElement?, fieldName: String): Long? {
        if (element == null || element.isJsonNull || !element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (!primitive.isString && !primitive.isNumber) return null
        val raw = primitive.asString.trim()
        if (raw.isEmpty()) return null
        raw.toLongOrNull()?.let { return it }
        return try {
            BigDecimal(raw).longValueExact()
        } catch (ex: RuntimeException) {
            LOG.debug("Ignoring malformed Long in $fieldName: '$raw'", ex)
            null
        }
    }

    companion object {
        private val LOG = Logger.getInstance(AuggieLogParser::class.java)
        private val MULTIPLE_SLASHES_REGEX = Regex("/+")

        private const val TYPE_SESSION = "session"
        private const val TYPE_MESSAGE = "message"
        private const val ROLE_ASSISTANT = "assistant"
        private const val UNKNOWN_MODEL = "unknown"
        private const val SESSIONS_V2_DIR_NAME = "sessions-v2"

        /**
         * Normalizes project paths across Windows and Unix separators so identical projects
         * match consistently in aggregation and filtering.
         */
        fun normalizeProjectPath(rawPath: String): String {
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty()) return ""
            val forward = trimmed.replace('\\', '/')
            val isUnc = forward.startsWith("//")
            val collapsed = if (isUnc) {
                "//" + forward.substring(2).replace(MULTIPLE_SLASHES_REGEX, "/")
            } else {
                forward.replace(MULTIPLE_SLASHES_REGEX, "/")
            }
            val stripped = when {
                collapsed == "/" || collapsed == "//" -> collapsed
                collapsed.length == 3 && collapsed[0].isLetter() && collapsed[1] == ':' && collapsed[2] == '/' -> collapsed
                else -> collapsed.trimEnd('/')
            }
            return if (stripped.length >= 2 && stripped[0].isLetter() && stripped[1] == ':') {
                stripped[0].uppercaseChar() + stripped.substring(1)
            } else {
                stripped
            }
        }

        /**
         * Resolves a normalized project key from [sessionCwd] if present, or falls back to
         * decoding the session parent folder under `sessions-v2`.
         */
        fun resolveProjectKey(sessionCwd: String?, filePath: Path): String {
            val normalizedCwd = sessionCwd?.let { normalizeProjectPath(it) }
            if (!normalizedCwd.isNullOrEmpty()) {
                return normalizedCwd
            }
            val projectDirName = findProjectDirName(filePath) ?: return "unknown"
            return decodeSessionDirName(projectDirName)
        }

        /**
         * Decodes an encoded `sessions-v2` directory name such as `--C--Users--IdeaProjects-v1---`
         * into a normalized readable path, or preserves the raw label if not `--`-delimited.
         */
        fun decodeSessionDirName(rawDirName: String): String {
            val trimmedOuter = rawDirName.trim()
            if (trimmedOuter.isEmpty()) return "unknown"
            if (!trimmedOuter.startsWith("--") || !trimmedOuter.endsWith("--")) {
                return trimmedOuter
            }
            val inner = trimmedOuter.trim('-')
            if (inner.isEmpty()) return trimmedOuter

            if (inner.contains("--")) {
                val parts = inner.split("--").filter { it.isNotEmpty() }
                if (parts.isEmpty()) return trimmedOuter
                val first = parts[0]
                return if (first.length == 1 && first[0].isLetter()) {
                    val drive = first[0].uppercaseChar()
                    if (parts.size == 1) {
                        "$drive:/"
                    } else {
                        "$drive:/${parts.drop(1).joinToString("/")}"
                    }
                } else {
                    "/${parts.joinToString("/")}"
                }
            }
            return inner
        }

        /**
         * Extracts a short human-readable folder name from a normalized [projectKey].
         */
        fun extractDisplayName(projectKey: String): String {
            val normalized = normalizeProjectPath(projectKey)
            if (normalized.isEmpty()) return "unknown"
            if (normalized == "/" || normalized == "//") return normalized
            if (normalized.length == 3 && normalized[0].isLetter() && normalized[1] == ':' && normalized[2] == '/') {
                return normalized
            }
            val slashIdx = normalized.lastIndexOf('/')
            return if (slashIdx in 0 until normalized.length - 1) {
                normalized.substring(slashIdx + 1)
            } else {
                normalized
            }
        }

        private fun findProjectDirName(filePath: Path): String? {
            val normalized = filePath.toAbsolutePath().normalize()
            val nameCount = normalized.nameCount
            for (i in (nameCount - 2) downTo 0) {
                if (normalized.getName(i).toString() == SESSIONS_V2_DIR_NAME && i + 1 < nameCount - 1) {
                    return normalized.getName(i + 1).toString()
                }
            }
            return normalized.parent?.fileName?.toString()
        }

        private fun canonicalOrNormalizedPathString(path: Path): String {
            return try {
                path.toRealPath().toString()
            } catch (_: Exception) {
                path.toAbsolutePath().normalize().toString()
            }
        }

        private fun JsonObject.optObject(key: String): JsonObject? {
            val elem = get(key) ?: return null
            return if (elem.isJsonObject) elem.asJsonObject else null
        }

        private fun JsonObject.optNonBlankString(key: String): String? {
            val elem = get(key) ?: return null
            if (elem.isJsonNull || !elem.isJsonPrimitive) return null
            val primitive = elem.asJsonPrimitive
            if (!primitive.isString) return null
            return primitive.asString.trim().takeIf { it.isNotEmpty() }
        }
    }
}
