package com.tvmedia.app

import android.text.Layout
import androidx.media3.common.text.Cue
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object OpenSubtitlesClient {

    data class SubtitleCue(
        val startMs: Long,
        val endMs: Long,
        val text: String,
        val line: Float = Cue.DIMEN_UNSET,
        val lineAnchor: Int = Cue.TYPE_UNSET,
        val position: Float = Cue.DIMEN_UNSET,
        val positionAnchor: Int = Cue.TYPE_UNSET,
        val textAlignment: Layout.Alignment? = null
    )

    data class SubtitleOption(
        val id: String,
        val lang: String,
        val label: String,
        val url: String
    )

    private val priorityLangs = mapOf(
        "eng" to 0, "en" to 0,
        "zht" to 1, "chi" to 2, "zho" to 2, "zh" to 2,
        "jpn" to 3, "ja" to 3,
        "kor" to 4, "ko" to 4
    )

    fun parseSeasonEpisode(title: String): Pair<Int, Int> {
        val m = Regex("[Ss](\\d{1,2})\\s*[·\\-]?\\s*[Ee](\\d{1,3})").find(title)
            ?: Regex("第\\s*(\\d{1,2})\\s*季\\s*[·\\-]?\\s*第\\s*(\\d{1,3})\\s*集").find(title)
        if (m != null) {
            return Pair(
                m.groupValues[1].toIntOrNull() ?: 1,
                m.groupValues[2].toIntOrNull() ?: 1
            )
        }
        val epOnly = Regex("[Ee][Pp]?\\.?(\\d{1,3})").find(title)
        return Pair(1, epOnly?.groupValues?.get(1)?.toIntOrNull() ?: 1)
    }

    fun resolveImdbId(rawTitle: String, isSeries: Boolean): String? {
        val clean = rawTitle.substringBefore(" · ").trim()
        val q = URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        if (q.isEmpty()) return null
        val req = Request.Builder().url("https://v3.sg.media-imdb.com/suggestion/x/$q.json").build()
        return try {
            SharedHttp.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("d") ?: return null
                var fallbackId: String? = null
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("id")
                    if (!id.startsWith("tt")) continue
                    if (fallbackId == null) fallbackId = id
                    val qType = o.optString("q").lowercase()
                    val looksSeries = qType.contains("tv") || qType.contains("series")
                    if (isSeries == looksSeries) return id
                }
                fallbackId
            }
        } catch (_: Exception) {
            null
        }
    }

    fun fetchSubtitles(title: String, isSeries: Boolean): List<SubtitleOption> {
        val imdbId = resolveImdbId(title, isSeries) ?: return emptyList()
        val endpoint = if (isSeries) {
            val (s, e) = parseSeasonEpisode(title)
            "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$s:$e.json"
        } else {
            "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
        }
        val req = Request.Builder().url(endpoint).build()
        return try {
            SharedHttp.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("subtitles") ?: return emptyList()
                val list = mutableListOf<SubtitleOption>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("id")
                    val url = o.optString("url")
                    val lang = o.optString("lang").ifEmpty { "und" }
                    if (url.isEmpty()) continue
                    val name = o.optString("subtitleFileName")
                        .ifEmpty { o.optString("movieReleaseName") }
                        .ifEmpty { "Subtitle #$id" }
                    list.add(
                        SubtitleOption(
                            id = id,
                            lang = lang,
                            label = "[${lang.uppercase()}] $name",
                            url = url
                        )
                    )
                }
                list.sortedBy { priorityLangs[it.lang.lowercase()] ?: 99 }.take(30)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun downloadSubtitle(url: String, id: String, cacheDir: File, lang: String = ""): File? {
        val dir = File(cacheDir, "subs").apply { mkdirs() }
        val out = File(dir, "sub_${id.hashCode()}.srt")
        val req = Request.Builder().url(url).build()
        return try {
            SharedHttp.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val bytes = body.bytes()
                val headerCharset = body.contentType()?.charset()
                val raw = decodeSubtitleBytes(bytes, headerCharset, lang)
                val cleaned = raw
                    .replace("\\h", "\u00A0")
                    .replace(Regex("(?:/h){2,}"), "\u00A0\u00A0")
                    .replace(Regex("(?<=\\s|^)/h(?=\\s|$)"), "\u00A0")
                out.writeText(cleaned, Charsets.UTF_8)
                out
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun decodeSubtitleBytes(bytes: ByteArray, headerCharset: Charset?, lang: String): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }

        // Strict UTF-8 check: succeeds only if all byte sequences are valid UTF-8.
        tryDecode(bytes, Charsets.UTF_8)?.let { return fixUtf8Mojibake(it) }

        val candidates = LinkedHashSet<String>()
        if (headerCharset != null && !headerCharset.name().equals("UTF-8", ignoreCase = true)) {
            candidates.add(headerCharset.name())
        }
        when (lang.lowercase()) {
            "zht" -> candidates.addAll(listOf("Big5", "GB18030", "GBK", "windows-1252"))
            "chi", "zho", "zh" -> candidates.addAll(listOf("GB18030", "GBK", "Big5", "windows-1252"))
            "jpn", "ja" -> candidates.addAll(listOf("Shift_JIS", "MS932", "EUC-JP", "windows-1252"))
            "kor", "ko" -> candidates.addAll(listOf("x-windows-949", "EUC-KR", "windows-1252"))
            "rus", "ru", "ukr", "uk", "bul", "bg", "srp", "sr" -> candidates.addAll(listOf("windows-1251", "KOI8-R", "windows-1252"))
            "ara", "ar" -> candidates.addAll(listOf("windows-1256", "ISO-8859-6", "windows-1252"))
            "heb", "he", "iw" -> candidates.addAll(listOf("windows-1255", "ISO-8859-8", "windows-1252"))
            "tur", "tr" -> candidates.addAll(listOf("windows-1254", "ISO-8859-9", "windows-1252"))
            "pol", "pl", "ces", "cs", "cze", "hun", "hu", "ron", "ro", "rum", "slk", "sk", "hrv", "hr" ->
                candidates.addAll(listOf("windows-1250", "ISO-8859-2", "windows-1252"))
            "ell", "el", "gre" -> candidates.addAll(listOf("windows-1253", "ISO-8859-7", "windows-1252"))
        }
        candidates.add("windows-1252")
        candidates.add("ISO-8859-1")

        for (name in candidates) {
            if (!Charset.isSupported(name)) continue
            tryDecode(bytes, Charset.forName(name))?.let { return it }
        }
        val fallback = if (Charset.isSupported("windows-1252")) Charset.forName("windows-1252") else Charsets.ISO_8859_1
        return String(bytes, fallback)
    }

    private fun tryDecode(bytes: ByteArray, charset: Charset): String? {
        return try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            null
        }
    }

    internal fun fixUtf8Mojibake(text: String): String {
        val cp1252 = if (Charset.isSupported("windows-1252")) Charset.forName("windows-1252") else Charsets.ISO_8859_1
        val encoder = cp1252.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val utf8Decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)

        var changed = false
        val fixedLines = text.split("\n").map { line ->
            if (line.none { it.code > 127 }) {
                line
            } else {
                val fixed = try {
                    val encoded = encoder.encode(java.nio.CharBuffer.wrap(line))
                    val bytes = ByteArray(encoded.remaining())
                    encoded.get(bytes)
                    val decoded = utf8Decoder.decode(ByteBuffer.wrap(bytes)).toString()
                    if (decoded.length < line.length) decoded else line
                } catch (_: Exception) {
                    line
                }
                if (fixed != line) changed = true
                fixed
            }
        }
        return if (changed) fixedLines.joinToString("\n") else text
    }

    fun shiftSubtitleFile(src: File, cacheDir: File, offsetMs: Long): File {
        if (offsetMs == 0L) return src
        val dir = File(cacheDir, "subs").apply { mkdirs() }
        val dst = File(dir, "shifted_${src.name}")
        val tsRegex = Regex("(\\d{2}):(\\d{2}):(\\d{2})([,.])(\\d{3})")
        val text = try { src.readText(Charsets.UTF_8) } catch (_: Exception) { return src }
        val shifted = tsRegex.replace(text) { m ->
            val h = m.groupValues[1].toLong()
            val min = m.groupValues[2].toLong()
            val s = m.groupValues[3].toLong()
            val sep = m.groupValues[4]
            val ms = m.groupValues[5].toLong()
            val total = (h * 3600_000L + min * 60_000L + s * 1000L + ms + offsetMs).coerceAtLeast(0L)
            val nh = total / 3600_000L
            val nmin = (total % 3600_000L) / 60_000L
            val ns = (total % 60_000L) / 1000L
            val nms = total % 1000L
            "%02d:%02d:%02d%s%03d".format(nh, nmin, ns, sep, nms)
        }
        dst.writeText(shifted, Charsets.UTF_8)
        return dst
    }

    private val htmlTagRegex = Regex("<[^>]+>")
    private val assTagRegex = Regex("\\{[^}]+\\}")
    private val anTagRegex = Regex("\\{\\\\an([1-9])\\}")
    private val legacyATagRegex = Regex("\\{\\\\a(1[01]|[1-9])\\}")
    private val posTagRegex = Regex("\\\\pos\\(\\s*([0-9.]+)\\s*,\\s*([0-9.]+)\\s*\\)")

    fun parseSubtitleFile(file: File): List<SubtitleCue> {
        val raw = try { file.readText(Charsets.UTF_8) } catch (_: Exception) { return emptyList() }
        val normalized = fixUtf8Mojibake(raw.replace("\uFEFF", "").replace("\r\n", "\n").replace("\r", "\n"))
        if (normalized.contains("Dialogue:", ignoreCase = true) && normalized.contains("[Events]", ignoreCase = true)) {
            val assCues = parseAssSubtitle(normalized)
            if (assCues.isNotEmpty()) return assCues
        }

        val blocks = normalized.split(Regex("\n{2,}"))
        val tsLineRegex = Regex(
            "(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{3})(.*)"
        )
        val out = ArrayList<SubtitleCue>(blocks.size)

        for (block in blocks) {
            val lines = block.trim().lines()
            if (lines.isEmpty()) continue
            val tsIdx = lines.indexOfFirst { tsLineRegex.containsMatchIn(it) }
            if (tsIdx < 0) continue
            val m = tsLineRegex.find(lines[tsIdx]) ?: continue
            val startMs = parseTs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val endMs = parseTs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            if (endMs <= startMs) continue

            val rawBody = lines.drop(tsIdx + 1).joinToString("\n")
            val cue = buildPositionedCue(startMs, endMs, rawBody, settings = m.groupValues[9])
            if (cue != null) out.add(cue)
        }
        return out.sortedBy { it.startMs }
    }

    private fun parseAssSubtitle(normalized: String): List<SubtitleCue> {
        var playResX = 384f
        var playResY = 288f
        val styleAlign = HashMap<String, Int>()
        val out = ArrayList<SubtitleCue>()
        var inStyles = false
        var inEvents = false
        var formatFields: List<String> = emptyList()

        for (line in normalized.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(";")) continue
            if (trimmed.startsWith("[")) {
                inStyles = trimmed.equals("[V4+ Styles]", ignoreCase = true) || trimmed.equals("[V4 Styles]", ignoreCase = true)
                inEvents = trimmed.equals("[Events]", ignoreCase = true)
                formatFields = emptyList()
                continue
            }
            if (trimmed.startsWith("PlayResX:", ignoreCase = true)) {
                trimmed.substringAfter(":").trim().toFloatOrNull()?.takeIf { it > 0f }?.let { playResX = it }
                continue
            }
            if (trimmed.startsWith("PlayResY:", ignoreCase = true)) {
                trimmed.substringAfter(":").trim().toFloatOrNull()?.takeIf { it > 0f }?.let { playResY = it }
                continue
            }
            if (trimmed.startsWith("Format:", ignoreCase = true)) {
                formatFields = trimmed.substringAfter(":").split(",").map { it.trim().lowercase() }
                continue
            }
            if (inStyles && trimmed.startsWith("Style:", ignoreCase = true) && formatFields.isNotEmpty()) {
                val parts = trimmed.substringAfter(":").split(",", limit = formatFields.size)
                val nameIdx = formatFields.indexOf("name")
                val alignIdx = formatFields.indexOf("alignment")
                if (nameIdx in parts.indices && alignIdx in parts.indices) {
                    val name = parts[nameIdx].trim()
                    val align = parts[alignIdx].trim().toIntOrNull()
                    if (name.isNotEmpty() && align != null) styleAlign[name] = align
                }
                continue
            }
            if (inEvents && trimmed.startsWith("Dialogue:", ignoreCase = true)) {
                val fields = if (formatFields.isNotEmpty()) formatFields else {
                    listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
                }
                val parts = trimmed.substringAfter(":").split(",", limit = fields.size)
                val startIdx = fields.indexOf("start")
                val endIdx = fields.indexOf("end")
                val styleIdx = fields.indexOf("style")
                val textIdx = fields.indexOf("text")
                if (startIdx < 0 || endIdx < 0 || textIdx !in parts.indices) continue
                val startMs = parseAssTs(parts[startIdx].trim()) ?: continue
                val endMs = parseAssTs(parts[endIdx].trim()) ?: continue
                if (endMs <= startMs) continue
                val defaultAn = if (styleIdx in parts.indices) styleAlign[parts[styleIdx].trim()] else null
                val body = parts[textIdx].replace("\\N", "\n").replace("\\n", "\n")
                val cue = buildPositionedCue(startMs, endMs, body, defaultAn = defaultAn, playResX = playResX, playResY = playResY)
                if (cue != null) out.add(cue)
            }
        }
        return out.sortedBy { it.startMs }
    }

    private fun buildPositionedCue(
        startMs: Long,
        endMs: Long,
        rawBody: String,
        settings: String = "",
        defaultAn: Int? = null,
        playResX: Float? = null,
        playResY: Float? = null
    ): SubtitleCue? {
        var line = Cue.DIMEN_UNSET
        var lineAnchor = Cue.TYPE_UNSET
        var position = Cue.DIMEN_UNSET
        var positionAnchor = Cue.TYPE_UNSET
        var textAlignment: Layout.Alignment? = null

        val an = anTagRegex.find(rawBody)?.groupValues?.get(1)?.toIntOrNull()
            ?: legacyATagRegex.find(rawBody)?.groupValues?.get(1)?.toIntOrNull()?.let { legacyAToAn(it) }
            ?: defaultAn

        if (an != null) {
            when (an) {
                7, 8, 9 -> {
                    line = 0.08f
                    lineAnchor = Cue.ANCHOR_TYPE_START
                }
                4, 5, 6 -> {
                    line = 0.50f
                    lineAnchor = Cue.ANCHOR_TYPE_MIDDLE
                }
                1, 2, 3 -> {
                    // Bottom: leave line unset for default bottomPaddingFraction unless overridden by \pos or VTT
                    lineAnchor = Cue.ANCHOR_TYPE_END
                }
            }
            when (an) {
                1, 4, 7 -> {
                    position = 0.05f
                    positionAnchor = Cue.ANCHOR_TYPE_START
                    textAlignment = Layout.Alignment.ALIGN_NORMAL
                }
                2, 5, 8 -> {
                    position = 0.50f
                    positionAnchor = Cue.ANCHOR_TYPE_MIDDLE
                    textAlignment = Layout.Alignment.ALIGN_CENTER
                }
                3, 6, 9 -> {
                    position = 0.95f
                    positionAnchor = Cue.ANCHOR_TYPE_END
                    textAlignment = Layout.Alignment.ALIGN_OPPOSITE
                }
            }
        }

        posTagRegex.find(rawBody)?.let { posMatch ->
            val x = posMatch.groupValues[1].toFloatOrNull()
            val y = posMatch.groupValues[2].toFloatOrNull()
            if (x != null && y != null) {
                val (resX, resY) = when {
                    playResX != null && playResY != null -> playResX to playResY
                    x <= 1f && y <= 1f -> 1f to 1f
                    x > 1280f || y > 720f -> 1920f to 1080f
                    x > 384f || y > 288f -> 1280f to 720f
                    else -> 384f to 288f
                }
                position = (x / resX).coerceIn(0.05f, 0.95f)
                line = (y / resY).coerceIn(0.05f, 0.95f)
                if (positionAnchor == Cue.TYPE_UNSET) positionAnchor = Cue.ANCHOR_TYPE_MIDDLE
                if (lineAnchor == Cue.TYPE_UNSET) lineAnchor = Cue.ANCHOR_TYPE_MIDDLE
            }
        }

        if (settings.isNotBlank()) {
            Regex("line:([0-9.]+)%").find(settings)?.groupValues?.get(1)?.toFloatOrNull()?.let { pct ->
                line = (pct / 100f).coerceIn(0.0f, 1.0f)
                if (lineAnchor == Cue.TYPE_UNSET) {
                    lineAnchor = if (line <= 0.25f) Cue.ANCHOR_TYPE_START else if (line >= 0.75f) Cue.ANCHOR_TYPE_END else Cue.ANCHOR_TYPE_MIDDLE
                }
            }
            Regex("position:([0-9.]+)%").find(settings)?.groupValues?.get(1)?.toFloatOrNull()?.let { pct ->
                position = (pct / 100f).coerceIn(0.0f, 1.0f)
                if (positionAnchor == Cue.TYPE_UNSET) positionAnchor = Cue.ANCHOR_TYPE_MIDDLE
            }
            Regex("align:(start|left|center|middle|end|right)", RegexOption.IGNORE_CASE).find(settings)?.groupValues?.get(1)?.lowercase()?.let { align ->
                textAlignment = when (align) {
                    "start", "left" -> Layout.Alignment.ALIGN_NORMAL
                    "end", "right" -> Layout.Alignment.ALIGN_OPPOSITE
                    else -> Layout.Alignment.ALIGN_CENTER
                }
            }
        }

        val text = rawBody
            .replace(htmlTagRegex, "")
            .replace(assTagRegex, "")
            .trim()
        if (text.isEmpty()) return null
        return SubtitleCue(startMs, endMs, text, line, lineAnchor, position, positionAnchor, textAlignment)
    }

    private fun legacyAToAn(a: Int): Int? = when (a) {
        1, 2, 3 -> a
        5, 6, 7 -> a + 2
        9, 10, 11 -> a - 5
        else -> null
    }

    private fun parseAssTs(s: String): Long? {
        val m = Regex("(\\d+):(\\d{2}):(\\d{2})\\.(\\d{2})").find(s) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: return null
        val min = m.groupValues[2].toLongOrNull() ?: return null
        val sec = m.groupValues[3].toLongOrNull() ?: return null
        val cs = m.groupValues[4].toLongOrNull() ?: return null
        return h * 3_600_000L + min * 60_000L + sec * 1_000L + cs * 10L
    }

    private fun parseTs(hStr: String, mStr: String, sStr: String, msStr: String): Long {
        val h = hStr.toLongOrNull() ?: 0L
        val m = mStr.toLongOrNull() ?: 0L
        val s = sStr.toLongOrNull() ?: 0L
        val ms = msStr.toLongOrNull() ?: 0L
        return h * 3_600_000L + m * 60_000L + s * 1_000L + ms
    }
}
