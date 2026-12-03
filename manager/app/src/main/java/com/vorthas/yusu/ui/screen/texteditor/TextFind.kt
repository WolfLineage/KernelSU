package com.vorthas.yusu.ui.screen.texteditor

/**
 * Find/replace primitives shared by the editor bar and its unit tests.
 * Matches are returned as [start, end) ranges so they can be applied directly to
 * EditText spans or AnnotatedString styles.
 */
object TextFind {
    data class Match(val start: Int, val end: Int)

    private const val MAX_MATCHES = 20_000

    fun find(
        text: String,
        query: String,
        ignoreCase: Boolean = false,
        wholeWord: Boolean = false,
    ): List<Match> {
        if (query.isEmpty() || text.isEmpty()) return emptyList()
        val results = ArrayList<Match>()
        var from = 0
        while (from <= text.length - query.length) {
            val start = text.indexOf(query, from, ignoreCase)
            if (start < 0) break
            val end = start + query.length
            if (!wholeWord || (isBoundary(text, start - 1) && isBoundary(text, end))) {
                results += Match(start, end)
                if (results.size >= MAX_MATCHES) break
            }
            from = start + 1
        }
        return results
    }

    /** Replace the match at [index] from a freshly computed match list. */
    fun replaceOne(
        text: String,
        query: String,
        replacement: String,
        index: Int,
        ignoreCase: Boolean = false,
        wholeWord: Boolean = false,
    ): String? {
        val match = find(text, query, ignoreCase, wholeWord).getOrNull(index) ?: return null
        return text.substring(0, match.start) + replacement + text.substring(match.end)
    }

    fun replaceAll(
        text: String,
        query: String,
        replacement: String,
        ignoreCase: Boolean = false,
        wholeWord: Boolean = false,
    ): Pair<String, Int> {
        val matches = find(text, query, ignoreCase, wholeWord)
        if (matches.isEmpty()) return text to 0
        val result = StringBuilder(text.length)
        var cursor = 0
        matches.forEach { match ->
            result.append(text, cursor, match.start)
            result.append(replacement)
            cursor = match.end
        }
        result.append(text, cursor, text.length)
        return result.toString() to matches.size
    }

    private fun isBoundary(text: String, index: Int): Boolean {
        if (index < 0 || index >= text.length) return true
        val char = text[index]
        return !(char.isLetterOrDigit() || char == '_')
    }
}
