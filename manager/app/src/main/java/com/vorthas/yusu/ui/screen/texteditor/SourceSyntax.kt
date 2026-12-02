package com.vorthas.yusu.ui.screen.texteditor

/**
 * Language-aware token source shared by the native editor and the chunked viewer.
 * Colour palettes and font styles match MT Manager 2's built-in MTSX editor themes
 * (both Light and Dark modes).
 */
object SourceSyntax {
    enum class Lang { SHELL, C_LIKE, XML, PLAIN }

    data class TokenStyle(
        val color: Int,
        val bold: Boolean = false,
        val italic: Boolean = false,
    )

    const val DEFAULT_TEXT_DARK = 0xFFD4D4D4.toInt()
    const val DEFAULT_TEXT_LIGHT = 0xFF1F2328.toInt()

    /** MT2 built-in Dark (Darcula-derived) MTSX style table. */
    private val darkStyles = mapOf(
        ShellToken.KEY to TokenStyle(0xFFCC7832.toInt(), bold = true),
        ShellToken.BUILTIN to TokenStyle(0xFF4AA9CD.toInt()),
        ShellToken.FUNCTION to TokenStyle(0xFFFFC66D.toInt(), bold = true),
        ShellToken.TAG to TokenStyle(0xFF9876AA.toInt()),
        ShellToken.ASSIGN to TokenStyle(0xFF9876AA.toInt()),
        ShellToken.VALUE to TokenStyle(0xFF6A8759.toInt()),
        ShellToken.ESCAPE to TokenStyle(0xFFCC7832.toInt()),
        ShellToken.NUMBER to TokenStyle(0xFF6897BB.toInt()),
        ShellToken.OPTION to TokenStyle(0xFF7FB4CA.toInt()),
        ShellToken.OPERATOR to TokenStyle(0xFF89DDFF.toInt()),
        ShellToken.COMMENT to TokenStyle(0xFF808080.toInt(), italic = true),
        ShellToken.TIMESTAMP to TokenStyle(0xFFBBB529.toInt(), italic = true),
        ShellToken.ERROR to TokenStyle(0xFFFF8A80.toInt()),
        ShellToken.WARNING to TokenStyle(0xFFFFD180.toInt()),
    )

    /** MT2 built-in Light MTSX style table. */
    private val lightStyles = mapOf(
        ShellToken.KEY to TokenStyle(0xFF0033B3.toInt(), bold = true),
        ShellToken.BUILTIN to TokenStyle(0xFF00627A.toInt()),
        ShellToken.FUNCTION to TokenStyle(0xFF7A5E25.toInt(), bold = true),
        ShellToken.TAG to TokenStyle(0xFF871094.toInt()),
        ShellToken.ASSIGN to TokenStyle(0xFF871094.toInt()),
        ShellToken.VALUE to TokenStyle(0xFF067D17.toInt()),
        ShellToken.ESCAPE to TokenStyle(0xFF0037A6.toInt()),
        ShellToken.NUMBER to TokenStyle(0xFF1750EB.toInt()),
        ShellToken.OPTION to TokenStyle(0xFF00627A.toInt()),
        ShellToken.OPERATOR to TokenStyle(0xFF005AD9.toInt()),
        ShellToken.COMMENT to TokenStyle(0xFF8C8C8C.toInt(), italic = true),
        ShellToken.TIMESTAMP to TokenStyle(0xFF808000.toInt(), italic = true),
        ShellToken.ERROR to TokenStyle(0xFFD32F2F.toInt()),
        ShellToken.WARNING to TokenStyle(0xFFEF6C00.toInt()),
    )

    fun style(kind: ShellToken, isDark: Boolean = true): TokenStyle {
        val table = if (isDark) darkStyles else lightStyles
        val fallback = if (isDark) DEFAULT_TEXT_DARK else DEFAULT_TEXT_LIGHT
        return table[kind] ?: TokenStyle(fallback)
    }

    fun color(kind: ShellToken, isDark: Boolean = true): Int = style(kind, isDark).color

    private val shellExactNames = setOf(
        "bashrc", ".bashrc", "bash_profile", ".bash_profile", "profile", ".profile",
        "zshrc", ".zshrc", "mkshrc", ".mkshrc",
    )

    fun langFor(path: String, sample: String = ""): Lang {
        val name = path.substringAfterLast('/').lowercase()
        if (name in shellExactNames ||
            listOf("sh", "bash", "zsh", "ksh", "fish", "rc").any { name.endsWith(".$it") }
        ) {
            return Lang.SHELL
        }
        if (listOf("xml", "xsd", "xsl", "svg", "axml", "mtsx").any { name.endsWith(".$it") }) return Lang.XML
        if (listOf(
                "c", "cc", "cpp", "cxx", "h", "hpp", "hh", "java", "kt", "kts", "js", "jsx",
                "ts", "tsx", "go", "rs", "cs", "php", "swift", "m", "mm", "json", "prop",
            ).any { name.endsWith(".$it") }
        ) {
            return Lang.C_LIKE
        }
        if (sample.startsWith("#!")) {
            val firstLine = sample.lineSequence().firstOrNull()?.lowercase().orEmpty()
            if ("sh" in firstLine || "bash" in firstLine || "zsh" in firstLine || "ash" in firstLine) {
                return Lang.SHELL
            }
        }
        return Lang.PLAIN
    }

    fun tokenize(source: String, lang: Lang): List<ShellSyntax.Token> = when (lang) {
        Lang.SHELL -> ShellSyntax.tokenize(source)
        Lang.C_LIKE -> tokenizeCLike(source)
        Lang.XML -> tokenizeXml(source)
        Lang.PLAIN -> emptyList()
    }

    /** Lightweight XML colouring: tags blue, attribute names amber, values green. */
    private fun tokenizeXml(source: String): List<ShellSyntax.Token> {
        val result = ArrayList<ShellSyntax.Token>()
        var offset = 0
        for (raw in source.split('\n')) {
            fun add(a: Int, b: Int, kind: ShellToken) {
                if (b > a) result += ShellSyntax.Token(offset + a, offset + b, kind)
            }
            var i = 0
            var inTag = false
            while (i < raw.length) {
                when {
                    raw.startsWith("<!--", i) -> {
                        add(i, raw.length, ShellToken.COMMENT)
                        break
                    }
                    raw.startsWith("<![CDATA[", i) -> {
                        add(i, raw.length, ShellToken.COMMENT)
                        break
                    }
                    raw[i] == '<' -> {
                        var j = i + 1
                        if (j < raw.length && (raw[j] == '/' || raw[j] == '?' || raw[j] == '!')) j++
                        while (j < raw.length && (isXmlNameChar(raw[j]) || raw[j] == ':')) j++
                        add(i, j, ShellToken.KEY)
                        inTag = true
                        i = j
                    }
                    raw[i] == '>' -> {
                        inTag = false
                        i++
                    }
                    inTag && (raw[i] == '"' || raw[i] == '\'') -> {
                        val quote = raw[i]
                        var j = i + 1
                        while (j < raw.length && raw[j] != quote) j++
                        if (j < raw.length) j++
                        add(i, j, ShellToken.VALUE)
                        i = j
                    }
                    inTag && isXmlNameChar(raw[i]) -> {
                        var j = i + 1
                        while (j < raw.length && (isXmlNameChar(raw[j]) || raw[j] == ':')) j++
                        var k = j
                        while (k < raw.length && raw[k] == ' ') k++
                        if (k < raw.length && raw[k] == '=') add(i, j, ShellToken.TAG)
                        i = j
                    }
                    raw[i] == '&' -> {
                        var j = i + 1
                        while (j < raw.length && raw[j] != ';') j++
                        if (j < raw.length) j++
                        add(i, j, ShellToken.TAG)
                        i = j
                    }
                    else -> i++
                }
            }
            offset += raw.length + 1
        }
        return result
    }

    private fun isXmlNameChar(ch: Char): Boolean =
        ch == '_' || ch == '-' || ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

    private val cKeywords = setOf(
        "if", "else", "for", "while", "do", "switch", "case", "break", "continue", "return",
        "goto", "struct", "class", "enum", "union", "typedef", "namespace", "template",
        "public", "private", "protected", "static", "const", "constexpr", "inline", "virtual",
        "override", "final", "new", "delete", "this", "super", "try", "catch", "throw",
        "int", "long", "short", "char", "float", "double", "void", "bool", "unsigned", "signed",
        "auto", "var", "val", "fun", "object", "interface", "package", "import", "include",
        "define", "sizeof", "nullptr", "null", "true", "false", "async", "await", "function",
    )

    private fun isWordChar(ch: Char): Boolean =
        ch == '_' || ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

    private fun tokenizeCLike(source: String): List<ShellSyntax.Token> {
        val result = ArrayList<ShellSyntax.Token>()
        var offset = 0
        for (raw in source.split('\n')) {
            fun add(a: Int, b: Int, kind: ShellToken) {
                if (b > a) result += ShellSyntax.Token(offset + a, offset + b, kind)
            }
            var line = raw
            val trimmed = line.trimStart()
            if (trimmed.startsWith("#")) {
                val start = line.indexOfFirst { !it.isWhitespace() }
                var end = start + 1
                while (end < line.length && isWordChar(line[end])) end++
                add(start, end, ShellToken.KEY)
                offset += raw.length + 1
                continue
            }
            var commentAt = line.length
            var inSingle = false
            var inDouble = false
            var escaped = false
            var i = 0
            while (i < line.length) {
                val ch = line[i]
                if (escaped) { escaped = false; i++; continue }
                when {
                    ch == '\\' && (inSingle || inDouble) -> escaped = true
                    ch == '\'' && !inDouble -> inSingle = !inSingle
                    ch == '"' && !inSingle -> inDouble = !inDouble
                    !inSingle && !inDouble && ch == '/' && i + 1 < line.length &&
                        (line[i + 1] == '/' || line[i + 1] == '*') -> { commentAt = i; break }
                }
                i++
            }
            line = line.substring(0, commentAt)
            if (commentAt < raw.length) add(commentAt, raw.length, ShellToken.COMMENT)

            i = 0
            while (i < line.length) {
                val ch = line[i]
                when {
                    ch == '"' || ch == '\'' -> {
                        val quote = ch
                        var j = i + 1
                        while (j < line.length) {
                            if (line[j] == '\\') { j += 2; continue }
                            if (line[j] == quote) { j++; break }
                            j++
                        }
                        add(i, j.coerceAtMost(line.length), ShellToken.VALUE)
                        i = j
                    }
                    ch in '0'..'9' -> {
                        var j = i + 1
                        while (j < line.length && (isWordChar(line[j]) || line[j] == '.')) j++
                        add(i, j, ShellToken.TAG)
                        i = j
                    }
                    isWordChar(ch) -> {
                        var j = i + 1
                        while (j < line.length && isWordChar(line[j])) j++
                        if (line.substring(i, j) in cKeywords) add(i, j, ShellToken.KEY)
                        i = j
                    }
                    else -> i++
                }
            }
            offset += raw.length + 1
        }
        return result
    }
}
