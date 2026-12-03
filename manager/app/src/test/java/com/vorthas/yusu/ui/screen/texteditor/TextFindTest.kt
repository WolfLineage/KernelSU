package com.vorthas.yusu.ui.screen.texteditor

import org.junit.Assert.assertEquals
import org.junit.Test

class TextFindTest {
    @Test
    fun findSupportsCaseAndWholeWord() {
        val text = "Foo foobar FOO foo_ foo"
        assertEquals(listOf(4, 15, 20), TextFind.find(text, "foo").map { it.start })
        assertEquals(listOf(20), TextFind.find(text, "foo", wholeWord = true).map { it.start })
        assertEquals(listOf(0, 4, 11, 15, 20), TextFind.find(text, "foo", ignoreCase = true).map { it.start })
        assertEquals(
            listOf(0, 11, 20),
            TextFind.find(text, "foo", ignoreCase = true, wholeWord = true).map { it.start },
        )
    }

    @Test
    fun replaceOneUsesFreshMatchIndex() {
        val text = "cat category cat"
        assertEquals("dog category cat", TextFind.replaceOne(text, "cat", "dog", 0, wholeWord = true))
        assertEquals("cat category dog", TextFind.replaceOne(text, "cat", "dog", 1, wholeWord = true))
        assertEquals(null, TextFind.replaceOne(text, "cat", "dog", 2, wholeWord = true))
    }

    @Test
    fun replaceAllSkipsPartialWordsAndCountsChanges() {
        val (result, count) = TextFind.replaceAll("cat category cat", "cat", "dog", wholeWord = true)
        assertEquals("dog category dog", result)
        assertEquals(2, count)
        val (caseResult, caseCount) = TextFind.replaceAll("AbC abc", "abc", "X", ignoreCase = true)
        assertEquals("X X", caseResult)
        assertEquals(2, caseCount)
    }
}
