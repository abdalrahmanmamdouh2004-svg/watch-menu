package com.example

/**
 * Which way round an episode list runs. The app keeps episodes oldest first, so that Next plays the newer one.
 * Playlists carry no promise either way: this reads the episode numbers and the dates instead of assuming.
 */
internal object PodcastOrder {
    private val labelled = Regex(
        """(?:\bepisode|\bepisodio|\bep|#|الحلقة|الحلقه|حلقة|حلقه)\s*[.:#\-–|]*\s*(\d{1,4})(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    private val leading = Regex("""^\s*(\d{1,4})\s*[.:)\-–|]""")

    fun episodeNumber(title: String): Int? {
        // Arabic and Persian digits count like 0-9
        val plain = buildString {
            for (c in title) append(
                when (c) {
                    in '٠'..'٩' -> '0' + (c - '٠')
                    in '۰'..'۹' -> '0' + (c - '۰')
                    else -> c
                }
            )
        }
        labelled.find(plain)?.let { return it.groupValues[1].toInt() }
        // "12. Name" counts; a year at the start ("2024: ...") does not
        return leading.find(plain)?.groupValues?.get(1)?.toInt()?.takeIf { it !in 1900..2100 }
    }

    /** true: the values mostly fall (newest first); false: they mostly rise; null: no clear direction. */
    fun falling(values: List<Long>): Boolean? {
        var up = 0
        var down = 0
        for ((a, b) in values.zipWithNext()) if (b > a) up++ else if (b < a) down++
        val total = up + down
        return when {
            total == 0 -> null
            down * 4 >= total * 3 -> true
            up * 4 >= total * 3 -> false
            else -> null
        }
    }

    /** Newest first, judged by episode numbers; at least half of the titles must carry one. */
    fun byNumbers(titles: List<String>): Boolean? {
        val numbers = titles.mapNotNull { episodeNumber(it)?.toLong() }
        return if (numbers.size >= 2 && numbers.size * 2 >= titles.size) falling(numbers) else null
    }

    /** Newest first, judged by publication dates (0 = unknown). */
    fun byDates(dates: List<Long>): Boolean? = falling(dates.filter { it > 0L })
}
