package anime.sources.reanime

/** Turns the JSON5-like player data of a flixcloud embed page into strict JSON. */
internal object Json5 {
    private val KEY = Regex("([{,]\\s*)([\\w_]+)(\\s*:)")
    private val TRAILING_COMMA = Regex(",\\s*([}\\]])")
    private val UNDEFINED = Regex(":\\s*undefined\\b")

    fun toJson(raw: String): String =
        raw.replace(KEY) { m -> "${m.groupValues[1]}\"${m.groupValues[2]}\"${m.groupValues[3]}" }
            .replace(TRAILING_COMMA, "$1")
            .replace(UNDEFINED, ": null")
}
