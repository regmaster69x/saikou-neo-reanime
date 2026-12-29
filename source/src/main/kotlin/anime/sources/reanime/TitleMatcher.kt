package anime.sources.reanime

/** Fuzzy title matching between the catalogue's titles and a site's titles. */
internal object TitleMatcher {
    private val NON_ALNUM = Regex("[^a-z0-9]+")
    private val ORDINAL = Regex("\\b(\\d+)(st|nd|rd|th)\\b")
    private val WORD_ORDINALS =
        listOf("first" to "1", "second" to "2", "third" to "3", "fourth" to "4", "fifth" to "5", "sixth" to "6")

    fun normalize(raw: String): String {
        var s = raw.lowercase()
        s = ORDINAL.replace(s, "$1")
        for ((word, digit) in WORD_ORDINALS) {
            s = Regex("\\b$word\\b").replace(s, digit)
        }
        return NON_ALNUM.replace(s, " ").trim()
    }

    /** 0..100: exact is 100, same words in another order 95, containment 60..90, token overlap up to 55. */
    fun score(
        candidate: String,
        target: String,
    ): Int {
        val a = normalize(candidate)
        val b = normalize(target)
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 100
        val tokensA = a.split(' ').filter { it.isNotEmpty() }.toSet()
        val tokensB = b.split(' ').filter { it.isNotEmpty() }.toSet()
        if (tokensA == tokensB) return 95
        val shorter = minOf(a.length, b.length)
        val longer = maxOf(a.length, b.length)
        if (shorter >= 4 && (a.contains(b) || b.contains(a))) {
            return 60 + (30.0 * shorter / longer).toInt()
        }
        val union = tokensA.union(tokensB).size
        if (union == 0) return 0
        return (55.0 * tokensA.intersect(tokensB).size / union).toInt()
    }

    fun best(
        candidates: List<String>,
        targets: List<String>,
    ): Int {
        var best = 0
        for (candidate in candidates) {
            for (target in targets) {
                val s = score(candidate, target)
                if (s > best) best = s
            }
        }
        return best
    }

    /** Titles worth searching for, in order: romaji, English, then one synonym. */
    fun queries(
        romaji: String,
        english: String?,
        synonyms: List<String>,
    ): List<String> =
        buildList {
            romaji.takeIf { it.isNotBlank() }?.let(::add)
            english?.takeIf { it.isNotBlank() }?.let(::add)
            synonyms.firstOrNull { it.isNotBlank() }?.let(::add)
        }.distinct()

    fun targets(
        romaji: String,
        english: String?,
        native: String?,
        synonyms: List<String>,
    ): List<String> =
        buildList {
            add(romaji)
            english?.let(::add)
            native?.let(::add)
            addAll(synonyms)
        }.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
}
