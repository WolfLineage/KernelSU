package com.vorthas.yusu.ui.screen.texteditor

import org.junit.Assert.assertTrue
import org.junit.Test

class ShellSyntaxTest {
    @Test
    fun highlightsShellTokensLikeTheReference() {
        val script = "#!/system/bin/sh\n" +
            "MODDIR=/data/adb/modules/demo\n" +
            "if [ -d \"\$MODDIR\" ]; then\n" +
            "  echo \"found \$MODDIR\" # note\n" +
            "fi"
        val tokens = ShellSyntax.tokenize(script)
        assertTrue("shebang", tokens.any { it.kind == ShellToken.TIMESTAMP })
        assertTrue("assignment/variable", tokens.any { it.kind == ShellToken.TAG })
        assertTrue("keyword", tokens.any { it.kind == ShellToken.KEY && script.substring(it.start, it.end) == "if" })
        assertTrue("string", tokens.any { it.kind == ShellToken.VALUE })
        assertTrue("trailing comment", tokens.any { it.kind == ShellToken.COMMENT })
    }

    @Test
    fun hashInsideStringIsNotAComment() {
        val script = "echo \"value#inside\" # real comment"
        val tokens = ShellSyntax.tokenize(script)
        val comments = tokens.filter { it.kind == ShellToken.COMMENT }
        assertTrue(comments.isNotEmpty())
        assertTrue(comments.all { script[it.start] == '#' && it.start > script.indexOf("value#inside") })
    }

    @Test
    fun tokensStayInsideSource() {
        val script = "for i in 1 2 3; do echo \"\$i\" # note\n done"
        ShellSyntax.tokenize(script).forEach {
            assertTrue(it.start in script.indices)
            assertTrue(it.end <= script.length)
            assertTrue(it.start < it.end)
        }
    }

    @Test
    fun mt2BuiltinsFunctionsInterpolationsAndNumbers() {
        val script = """
            #!/system/bin/sh
            setup_env() {
              local count=0755
              echo -n "dir=${'$'}{MODDIR:-/data}\n" 2>&1
            }
        """.trimIndent()
        val tokens = ShellSyntax.tokenize(script)
        assertTrue("function def", tokens.any { it.kind == ShellToken.FUNCTION && script.substring(it.start, it.end) == "setup_env" })
        assertTrue("builtin local", tokens.any { it.kind == ShellToken.BUILTIN && script.substring(it.start, it.end) == "local" })
        assertTrue("assign count", tokens.any { it.kind == ShellToken.ASSIGN && script.substring(it.start, it.end) == "count" })
        assertTrue("number 0755", tokens.any { it.kind == ShellToken.NUMBER && script.substring(it.start, it.end) == "0755" })
        assertTrue("option -n", tokens.any { it.kind == ShellToken.OPTION && script.substring(it.start, it.end) == "-n" })
        assertTrue("interpolated var", tokens.any { it.kind == ShellToken.TAG && script.substring(it.start, it.end) == "\${MODDIR:-/data}" })
        assertTrue("string escape", tokens.any { it.kind == ShellToken.ESCAPE && script.substring(it.start, it.end) == "\\n" })
    }
}
