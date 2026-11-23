package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.*
import com.boz.platformdetector.extraction.facebook.facebookFailure
import com.boz.platformdetector.extraction.facebook.htmlDecode
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okio.Buffer
import okio.BufferedSource

/** Post-only streaming scanner. At most one bounded script plus a prefix and 64 KiB are retained. */
internal class FacebookSjsReader(private val target: FacebookPostTarget, private val status: Int = 200) {
    data class Found(val candidate: FacebookPostCandidate, val strategy: String)
    var bytesRead = 0L
        private set
    var skippedBlocks = 0
        private set
    private val story = StoryNodeStrategy(target)
    private val photo = PhotoRouteStrategy(target)
    private val strategies = if (target is FacebookPostTarget.Photo) listOf(photo, story) else listOf(story, photo)
    private var found: Found? = null
    private var nodes = 0
    private var graceEnd = Long.MAX_VALUE

    fun read(source: BufferedSource, readContext: CoroutineContext = EmptyCoroutineContext): Found {
        val chunk = Buffer()
        val prefix = Buffer()
        val content = Buffer()
        val tag = StringBuilder()
        var inScript = false
        var eligible = false
        var oversize = false
        var blockBytes = 0L
        var scripts = 0
        var consumed = 0L
        fun appendContent(value: String) {
            if (!eligible || oversize) return
            content.write(value.toByteArray(Charsets.ISO_8859_1))
            if (content.size > MAX_BLOCK_BYTES) { content.clear(); oversize = true }
        }
        while (true) {
            readContext.ensureActive()
            if (consumed >= graceEnd) break
            if (bytesRead >= MAX_POST_PAGE_BYTES) {
                if (found != null) break
                // Exactly-at-limit EOF is allowed; one sentinel byte distinguishes overflow.
                if (!source.exhausted()) facebookFailure(ErrorCategory.PARSE_DRIFT, "page-limit", status)
                break
            }
            val count = source.read(chunk, minOf(64L * 1024, MAX_POST_PAGE_BYTES - bytesRead))
            if (count < 0) break
            bytesRead += count
            if (prefix.size < PREFIX_BYTES) chunk.copyTo(prefix, 0, minOf(count, PREFIX_BYTES - prefix.size))
            while (!chunk.exhausted() && consumed < graceEnd) {
                val byte = chunk.readByte().toInt() and 255
                consumed++
                if (inScript && ++blockBytes > MAX_BLOCK_BYTES && !oversize) {
                    oversize = true; content.clear()
                }
                if (tag.isNotEmpty() || byte == 60) {
                    if (byte == 60 && tag.isNotEmpty()) {
                        if (inScript) appendContent(tag.toString())
                        tag.setLength(0)
                    }
                    tag.append(byte.toChar())
                    if (byte == 62 || tag.length >= 8192) {
                        val text = tag.toString()
                        tag.setLength(0)
                        if (!inScript && SCRIPT_OPEN.containsMatchIn(text)) {
                            if (++scripts > MAX_SCRIPTS) {
                                if (found != null) return found!!
                                facebookFailure(ErrorCategory.PARSE_DRIFT, "script-limit", status)
                            }
                            inScript = true; blockBytes = 0; oversize = false; content.clear()
                            eligible = text.contains("data-sjs", true) || text.contains("application/json", true)
                        } else if (inScript && SCRIPT_CLOSE.matches(text)) {
                            if (oversize && eligible) skippedBlocks++
                            if (eligible && !oversize) offer(content.readUtf8(), consumed)
                            content.clear(); inScript = false
                        } else if (inScript) appendContent(text)
                    }
                } else if (inScript && eligible && !oversize) content.writeByte(byte)
            }
        }
        found?.let { return it }
        classify(prefix.readUtf8())
        if (story.idMismatch) facebookFailure(ErrorCategory.ID_MISMATCH, "story-id", status)
        if (status !in 200..299) throw ExtractionException(ErrorMapper.http(status))
        facebookFailure(ErrorCategory.PARSE_DRIFT, "post-strategy-chain-exhausted", status)
    }

    private fun offer(raw: String, consumed: Long) {
        val trimmed = raw.trim()
        val decoded = if (trimmed.startsWith('&')) htmlDecode(trimmed) else trimmed
        if (!safeDepth(decoded)) {
            if (found == null) facebookFailure(ErrorCategory.PARSE_DRIFT, "json-limit", status)
            return
        }
        val root = try { Json.parseToJsonElement(decoded) } catch (_: SerializationException) { return } catch (_: IllegalArgumentException) { return }
        fun count(value: JsonElement, depth: Int = 0): Boolean {
            if (++nodes > MAX_NODES || depth > 80) return false
            return when (value) {
                is JsonObject -> value.values.all { count(it, depth + 1) }
                is JsonArray -> value.all { count(it, depth + 1) }
                else -> true
            }
        }
        if (!count(root)) {
            if (found == null) facebookFailure(ErrorCategory.PARSE_DRIFT, "json-limit", status)
            return
        }
        for (strategy in strategies) {
            val candidate = strategy.offer(root) ?: continue
            val prior = found
            if (prior != null && !prior.candidate.sameIdentity(candidate)) break
            if (prior == null && candidate.viable) {
                found = Found(candidate, strategy.id)
            } else if (prior != null) {
                found = prior.copy(candidate = prior.candidate.merge(candidate))
            }
            val merged = found?.candidate
            if (graceEnd == Long.MAX_VALUE && merged != null &&
                (merged.photos.isNotEmpty() || merged.videoId != null || candidate.textOnly == true)) {
                graceEnd = consumed + GRACE_BYTES
            }
            break
        }
    }

    private fun classify(prefix: String) {
        val visible = htmlDecode(prefix).replace('’', '\'')
        when {
            Regex("<(?:form|input)[^>]*(?:checkpoint|captcha)", RegexOption.IGNORE_CASE).containsMatchIn(prefix) -> facebookFailure(ErrorCategory.BOT_CHECK, "checkpoint", status)
            visible.contains("This content isn't available", true) || visible.contains("This video isn't available", true) -> facebookFailure(ErrorCategory.CONTENT_UNAVAILABLE, "unavailable-page", status)
            Regex("<(?:form|input)[^>]*(?:login_form|action=[\"'][^\"']*/login)", RegexOption.IGNORE_CASE).containsMatchIn(prefix) || visible.contains("You must log in to continue", true) -> facebookFailure(ErrorCategory.LOGIN_REQUIRED, "login-page", status)
        }
    }

    private fun safeDepth(text: String): Boolean {
        var depth = 0; var quoted = false; var escaped = false
        text.forEach { char ->
            if (quoted) {
                if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false
            } else when (char) {
                '"' -> quoted = true
                '{', '[' -> if (++depth > 80) return false
                '}', ']' -> depth--
            }
        }
        return true
    }

    companion object {
        private val SCRIPT_OPEN = Regex("^<script(?:\\s|>)", RegexOption.IGNORE_CASE)
        private val SCRIPT_CLOSE = Regex("^</script\\s*>$", RegexOption.IGNORE_CASE)
        const val MAX_POST_PAGE_BYTES = 16L * 1024 * 1024
        const val MAX_BLOCK_BYTES = 3L * 1024 * 1024
        const val MAX_SCRIPTS = 4000
        const val MAX_NODES = 600_000
        const val GRACE_BYTES = 1024L * 1024
        const val PREFIX_BYTES = 512L * 1024
    }
}
