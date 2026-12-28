package com.appletvmedia.tv

data class EpisodeItem(
    val title: String,
    val url: String
)

data class MediaItem(
    val id: String,
    var title: String,
    var rawName: String = "",
    var year: String = "",
    val isSeries: Boolean = false,
    val streamUrl: String = "",
    val episodes: List<EpisodeItem> = emptyList(),
    var posterUrl: String = "",
    var backdropUrl: String = "",
    var genre: String = "",
    var overview: String = "",
    var runtime: String = "",
    var positionMs: Long = 0L,
    var durationMs: Long = 0L,
    var lastPlayedAt: Long = 0L,
    var isWatched: Boolean = false,
    var progressPct: Int = 0,
    var lastEpisodeLabel: String = ""
)

object SelectedMediaHolder {
    var item: MediaItem? = null
}

object PlaybackQueue {
    var episodes: List<EpisodeItem> = emptyList()
    var index: Int = -1
}

object EpisodeNameFormatter {
    private val extRegex = Regex("\\.(mkv|mp4|avi|mov|m4v|ts|webm|flv|wmv)$", RegexOption.IGNORE_CASE)
    private val bracketRegex = Regex("\\[[^\\]]*\\]|\\([^)]*\\)")
    private val seRegex = Regex("[Ss](\\d{1,2})\\s*[·\\-]?\\s*[Ee](\\d{1,3})")
    private val epOnlyRegex = Regex("\\b[Ee][Pp]?\\.?(\\d{1,3})\\b")
    private val releaseTagRegex = Regex(
        "\\b(2160p|1080p|720p|480p|4k|uhd|fhd|hd|web-?dl|webrip|web|blu-?ray|bdrip|brrip|remux|hdtv|dvdrip|x264|x265|h\\.?264|h\\.?265|hevc|av1|xvid|hdr10?\\+?|dv|dolby|vision|atmos|ddp?5\\.?1|dd5\\.?1|dts-?hd|dts|aac|ac3|eac3|flac|truehd|10bit|8bit|proper|repack|internal|extended|uncut|dual|multi|chs|cht|eng|sub|subs)\\b.*$",
        RegexOption.IGNORE_CASE
    )

    fun extractNaturalEpisodeName(rawEpTitle: String, fallbackIndex: Int = 1): String {
        val trimmed = rawEpTitle.trim()
        if (trimmed.isEmpty()) return "Episode $fallbackIndex"

        // Already formatted like "Show · S01E02 Episode Name" or "S1 E2 · Episode Name"
        val afterDot = if (trimmed.contains(" · ")) trimmed.substringAfter(" · ").trim() else trimmed
        val alreadyClean = Regex("^S(\\d{1,2})\\s*E(\\d{1,3})\\s*[·\\-]\\s*(.+)$", RegexOption.IGNORE_CASE).find(afterDot)
        if (alreadyClean != null) {
            val s = alreadyClean.groupValues[1].toIntOrNull() ?: 1
            val e = alreadyClean.groupValues[2].toIntOrNull() ?: fallbackIndex
            val name = cleanEpisodeText(alreadyClean.groupValues[3])
            return if (name.isNotEmpty()) "S$s E$e · $name" else "S$s E$e · Episode $e"
        }

        val noExt = afterDot.replace(extRegex, "")
        val spaced = noExt.replace(bracketRegex, " ").replace(Regex("[._]+"), " ").replace(Regex("\\s+"), " ").trim()

        val se = seRegex.find(spaced)
        if (se != null) {
            val s = se.groupValues[1].toIntOrNull() ?: 1
            val e = se.groupValues[2].toIntOrNull() ?: fallbackIndex
            val tail = spaced.substring(se.range.last + 1).trim(' ', '-', '·', ':')
            val cleanedTail = cleanEpisodeText(tail)
            return if (cleanedTail.isNotEmpty()) "S$s E$e · $cleanedTail" else "S$s E$e · Episode $e"
        }

        val epOnly = epOnlyRegex.find(spaced)
        if (epOnly != null) {
            val e = epOnly.groupValues[1].toIntOrNull() ?: fallbackIndex
            val tail = spaced.substring(epOnly.range.last + 1).trim(' ', '-', '·', ':')
            val cleanedTail = cleanEpisodeText(tail)
            return if (cleanedTail.isNotEmpty()) "Episode $e · $cleanedTail" else "Episode $e"
        }

        val cleaned = cleanEpisodeText(spaced)
        return cleaned.ifEmpty { "Episode $fallbackIndex" }
    }

    fun shortPromptLabel(fullOrRawTitle: String): String {
        val natural = extractNaturalEpisodeName(fullOrRawTitle)
        return if (natural.contains(" · ")) {
            val namePart = natural.substringAfter(" · ").trim()
            if (namePart.isNotEmpty() && !namePart.startsWith("Episode ", ignoreCase = true)) {
                namePart
            } else {
                natural
            }
        } else {
            natural
        }
    }

    fun formatQueueEpisodeTitle(showTitle: String, rawEpTitle: String, fallbackIndex: Int = 1): String {
        val natural = extractNaturalEpisodeName(rawEpTitle, fallbackIndex)
        return if (showTitle.isNotBlank()) "$showTitle · $natural" else natural
    }

    private fun cleanEpisodeText(input: String): String {
        var s = input.replace(releaseTagRegex, "")
            .replace(Regex("\\s*-\\s*[A-Za-z0-9]{2,12}$"), "")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '-', '·', ':')
        // Ignore leftover single-token codec/group junk
        if (s.matches(Regex("^[A-Za-z0-9]{1,3}$")) && s.all { it.isDigit() }) {
            s = ""
        }
        return s
    }
}
