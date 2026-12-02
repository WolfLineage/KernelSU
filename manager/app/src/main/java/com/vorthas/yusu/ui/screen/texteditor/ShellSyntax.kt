package com.vorthas.yusu.ui.screen.texteditor

/**
 * Token kinds mapped to MT Manager 2's built-in MTSX Shell syntax styles:
 * KEY = bold control keywords, BUILTIN = shell builtins & core commands,
 * FUNCTION = declared function names, TAG = $VAR / ${VAR} expansions,
 * ASSIGN = NAME= assignment targets, VALUE = single/double/backtick strings,
 * ESCAPE = \x escapes, NUMBER = numeric literals & FDs, OPTION = -x / --flag,
 * OPERATOR = pipes/redirections/logic operators, COMMENT = # comments,
 * TIMESTAMP = #! shebang line.
 */
enum class ShellToken {
    KEY,
    BUILTIN,
    FUNCTION,
    TAG,
    VALUE,
    ASSIGN,
    ESCAPE,
    NUMBER,
    OPTION,
    OPERATOR,
    COMMENT,
    TIMESTAMP,
    ERROR,
    WARNING,
}

/**
 * Line-based shell highlighter modelled after MT Manager 2's built-in `shell.mtsx`.
 *
 * Deliberately implemented with manual character scanning instead of regular expressions:
 * Android's ICU engine rejects several patterns that are valid on the JVM (a trailing '-'
 * or '?' inside a character class), which caused an ExceptionInInitializerError and crashed
 * the editor. Manual scanning behaves identically everywhere.
 */
object ShellSyntax {
    data class Token(val start: Int, val end: Int, val kind: ShellToken)

    private val keywords = setOf(
        "if", "then", "elif", "else", "fi", "case", "esac", "for", "while", "until",
        "do", "done", "in", "function", "select", "time", "coproc",
        "return", "exit", "break", "continue",
    )

    private val declarationBuiltins = setOf(
        "local", "export", "readonly", "declare", "typeset",
    )

    private val builtins = declarationBuiltins + setOf(
        "unset", "shift", "source", "set", "shopt", "trap", "exec", "eval", "true", "false",
        "echo", "printf", "read", "cd", "pwd", "test", "umask", "wait", "let", "alias",
        "unalias", "command", "type", "hash", "ulimit", "getopts",
        "kill", "sleep", "chmod", "chown", "chcon", "mkdir", "rmdir", "rm", "cp", "mv", "ln",
        "cat", "grep", "egrep", "fgrep", "sed", "awk", "find", "xargs", "cut", "tr",
        "head", "tail", "sort", "uniq", "wc", "stat", "touch", "basename", "dirname",
        "realpath", "readlink", "mount", "umount", "insmod", "rmmod", "modprobe", "lsmod",
        "getprop", "setprop", "resetprop", "magisk", "ksud", "busybox", "toybox", "su",
        "id", "whoami", "nohup", "tar", "unzip", "gzip", "dd", "sync", "losetup",
        "pm", "am", "cmd", "service", "settings",
    )

    private val commandResetKeywords = setOf(
        "if", "then", "elif", "else", "do", "while", "until", "time", "coproc",
    )

    private fun isNameStart(ch: Char): Boolean =
        ch == '_' || ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isWordChar(ch: Char): Boolean =
        isNameStart(ch) || ch in '0'..'9'

    private fun isDigit(ch: Char): Boolean = ch in '0'..'9'

    private fun isHexDigit(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    /** Scan a `$...` variable / parameter / arithmetic / command-substitution prefix. */
    private fun scanDollar(slice: String, start: Int): Int {
        val len = slice.length
        val next = start + 1
        if (next >= len) return start + 1
        val ch = slice[next]
        return when {
            ch == '{' -> {
                var depth = 1
                var j = next + 1
                while (j < len && depth > 0) {
                    when (slice[j]) {
                        '\\' -> { j += 2; continue }
                        '{' -> depth++
                        '}' -> depth--
                    }
                    j++
                }
                j.coerceAtMost(len)
            }
            ch == '(' -> {
                // $(( ... )) or $( ... ): highlight the `$((` / `$(` introducer as TAG
                if (next + 1 < len && slice[next + 1] == '(') next + 2 else next + 1
            }
            isNameStart(ch) -> {
                var j = next + 1
                while (j < len && isWordChar(slice[j])) j++
                j
            }
            ch in "@*#?$!0123456789-_" -> next + 1
            else -> start + 1
        }
    }

    /** Locate the comment start, ignoring '#' inside single/double/backtick quoted strings. */
    private fun commentStart(line: String): Int {
        var inSingle = false
        var inDouble = false
        var inBacktick = false
        var braceDepth = 0
        var escaped = false
        for (i in line.indices) {
            val ch = line[i]
            if (escaped) {
                escaped = false
                continue
            }
            when {
                ch == '\\' && !inSingle -> escaped = true
                ch == '\'' && !inDouble && !inBacktick -> inSingle = !inSingle
                ch == '"' && !inSingle && !inBacktick -> inDouble = !inDouble
                ch == '`' && !inSingle && !inDouble -> inBacktick = !inBacktick
                !inSingle && ch == '$' && i + 1 < line.length && line[i + 1] == '{' -> braceDepth++
                !inSingle && braceDepth > 0 && ch == '}' -> braceDepth--
                ch == '#' && !inSingle && !inDouble && !inBacktick && braceDepth == 0 &&
                    (i == 0 || line[i - 1].isWhitespace() || line[i - 1] in ";|&()") -> return i
            }
        }
        return line.length
    }

    fun tokenize(source: String): List<Token> {
        if (source.isEmpty() || source.length > 1_500_000) return emptyList()
        val result = ArrayList<Token>()
        var offset = 0
        val lines = source.split('\n')
        for (lineIndex in lines.indices) {
            val line = lines[lineIndex]
            fun add(a: Int, b: Int, kind: ShellToken) {
                val clampedStart = a.coerceIn(0, line.length)
                val clampedEnd = b.coerceIn(0, line.length)
                if (clampedEnd > clampedStart) {
                    result += Token(offset + clampedStart, offset + clampedEnd, kind)
                }
            }

            val trimmedStart = line.indexOfFirst { !it.isWhitespace() }
            when {
                lineIndex == 0 && line.startsWith("#!") -> {
                    add(0, line.length, ShellToken.TIMESTAMP)
                }
                line.startsWith("#!") -> {
                    add(0, line.length, ShellToken.TIMESTAMP)
                }
                trimmedStart >= 0 && line[trimmedStart] == '#' -> {
                    add(trimmedStart, line.length, ShellToken.COMMENT)
                }
                trimmedStart >= 0 -> {
                    val codeEnd = commentStart(line)
                    val slice = line.substring(0, codeEnd)
                    var i = 0
                    var atCommandStart = true
                    var afterDeclaration = false
                    var afterFunctionKeyword = false

                    while (i < slice.length) {
                        val ch = slice[i]
                        when {
                            ch.isWhitespace() -> i++

                            ch == '\\' -> {
                                val end = (i + 2).coerceAtMost(slice.length)
                                add(i, end, ShellToken.ESCAPE)
                                i = end
                            }

                            // Single-quoted string: literal, no interpolation in Shell
                            ch == '\'' -> {
                                var j = i + 1
                                while (j < slice.length && slice[j] != '\'') j++
                                if (j < slice.length) j++
                                add(i, j, ShellToken.VALUE)
                                atCommandStart = false
                                i = j
                            }

                            // Double-quoted or backtick string: MT2 highlights inner $VAR / ${VAR} and \x escapes
                            ch == '"' || ch == '`' -> {
                                val quote = ch
                                var segStart = i
                                var j = i + 1
                                while (j < slice.length) {
                                    val inner = slice[j]
                                    if (inner == '\\' && j + 1 < slice.length) {
                                        if (j > segStart) add(segStart, j, ShellToken.VALUE)
                                        add(j, j + 2, ShellToken.ESCAPE)
                                        j += 2
                                        segStart = j
                                        continue
                                    }
                                    if (inner == '$') {
                                        val varEnd = scanDollar(slice, j)
                                        if (varEnd > j + 1) {
                                            if (j > segStart) add(segStart, j, ShellToken.VALUE)
                                            add(j, varEnd, ShellToken.TAG)
                                            j = varEnd
                                            segStart = j
                                            continue
                                        }
                                    }
                                    if (inner == quote) {
                                        j++
                                        break
                                    }
                                    j++
                                }
                                if (j > segStart) add(segStart, j, ShellToken.VALUE)
                                atCommandStart = false
                                i = j
                            }

                            // Variable expansion outside quotes
                            ch == '$' -> {
                                val end = scanDollar(slice, i)
                                if (end > i + 1) {
                                    add(i, end, ShellToken.TAG)
                                    atCommandStart = slice[end - 1] == '('
                                    i = end
                                } else {
                                    add(i, i + 1, ShellToken.OPERATOR)
                                    atCommandStart = false
                                    i++
                                }
                            }

                            // Command separators & grouping
                            ch in ";&|()" -> {
                                var j = i + 1
                                if (j < slice.length && slice[j] == ch && ch in ";&|") j++
                                else if (ch == '|' && j < slice.length && slice[j] == '&') j++
                                add(i, j, ShellToken.OPERATOR)
                                atCommandStart = true
                                afterDeclaration = false
                                afterFunctionKeyword = false
                                i = j
                            }

                            // Braces and test brackets `[` `]` `[[` `]]`
                            ch == '{' || ch == '}' -> {
                                add(i, i + 1, ShellToken.KEY)
                                atCommandStart = ch == '{'
                                afterDeclaration = false
                                i++
                            }

                            ch == '[' || ch == ']' -> {
                                val j = if (i + 1 < slice.length && slice[i + 1] == ch) i + 2 else i + 1
                                val kind = if (j - i == 2) ShellToken.KEY else ShellToken.OPERATOR
                                add(i, j, kind)
                                atCommandStart = false
                                i = j
                            }

                            // Redirections `>`, `>>`, `>&`, `<`, `<<`, `<<<`
                            ch == '>' || ch == '<' -> {
                                var j = i + 1
                                if (j < slice.length && slice[j] == ch) {
                                    j++
                                    if (j < slice.length && (slice[j] == ch || slice[j] == '-')) j++
                                }
                                if (j < slice.length && (slice[j] == '&' || slice[j] == '|')) {
                                    j++
                                    while (j < slice.length && isDigit(slice[j])) j++
                                }
                                add(i, j, ShellToken.OPERATOR)
                                i = j
                            }

                            ch == '!' && atCommandStart -> {
                                add(i, i + 1, ShellToken.KEY)
                                i++
                            }

                            // Options / flags like `-f`, `-eu`, `--status`, `+x` after whitespace
                            (ch == '-' || ch == '+') && !atCommandStart &&
                                (i > 0 && slice[i - 1].isWhitespace()) &&
                                i + 1 < slice.length &&
                                (slice[i + 1] == '-' || isNameStart(slice[i + 1])) -> {
                                var j = i + 1
                                while (j < slice.length && (isWordChar(slice[j]) || slice[j] == '-')) j++
                                add(i, j, ShellToken.OPTION)
                                i = j
                            }

                            // Standalone numeric literals and FD redirections like `2>&1`
                            isDigit(ch) && (i == 0 || !isWordChar(slice[i - 1])) -> {
                                var j = i + 1
                                if (ch == '0' && j < slice.length && (slice[j] == 'x' || slice[j] == 'X')) {
                                    j++
                                    while (j < slice.length && isHexDigit(slice[j])) j++
                                } else {
                                    while (j < slice.length && isDigit(slice[j])) j++
                                }
                                if (j < slice.length && (slice[j] == '>' || slice[j] == '<')) {
                                    add(i, j, ShellToken.NUMBER)
                                } else if (j >= slice.length || !isWordChar(slice[j])) {
                                    add(i, j, ShellToken.NUMBER)
                                    atCommandStart = false
                                }
                                i = j
                            }

                            // Identifiers: assignments, function defs, keywords, builtins
                            isNameStart(ch) -> {
                                var j = i + 1
                                while (j < slice.length && isWordChar(slice[j])) j++
                                val word = slice.substring(i, j)

                                // Check `NAME=` or `NAME+=` assignment
                                val isAssign = (atCommandStart || afterDeclaration) &&
                                    j < slice.length &&
                                    (slice[j] == '=' || (slice[j] == '+' && j + 1 < slice.length && slice[j + 1] == '='))

                                // Check `func_name()` declaration
                                var k = j
                                while (k < slice.length && (slice[k] == ' ' || slice[k] == '\t')) k++
                                val isFuncParens = atCommandStart &&
                                    k + 1 < slice.length && slice[k] == '(' && slice[k + 1] == ')'

                                when {
                                    afterFunctionKeyword -> {
                                        add(i, j, ShellToken.FUNCTION)
                                        afterFunctionKeyword = false
                                        atCommandStart = false
                                        i = j
                                    }
                                    isFuncParens && word !in keywords -> {
                                        add(i, j, ShellToken.FUNCTION)
                                        atCommandStart = false
                                        i = j
                                    }
                                    isAssign -> {
                                        add(i, j, ShellToken.ASSIGN)
                                        val eqEnd = if (slice[j] == '+') j + 2 else j + 1
                                        add(j, eqEnd, ShellToken.OPERATOR)
                                        // `A=1 B=2 cmd` stays in command position if nothing follows yet on this word
                                        i = eqEnd
                                    }
                                    word in keywords && (atCommandStart || word == "in") -> {
                                        add(i, j, ShellToken.KEY)
                                        afterFunctionKeyword = word == "function"
                                        afterDeclaration = false
                                        atCommandStart = word in commandResetKeywords
                                        i = j
                                    }
                                    atCommandStart && word in builtins -> {
                                        add(i, j, ShellToken.BUILTIN)
                                        afterDeclaration = word in declarationBuiltins
                                        atCommandStart = word == "command" || word == "exec" || word == "eval" || word == "nohup"
                                        i = j
                                    }
                                    else -> {
                                        atCommandStart = false
                                        i = j
                                    }
                                }
                            }

                            else -> {
                                atCommandStart = false
                                i++
                            }
                        }
                    }
                    if (codeEnd < line.length) {
                        add(codeEnd, line.length, ShellToken.COMMENT)
                    }
                }
            }
            offset += line.length + 1
        }
        return result
    }
}
