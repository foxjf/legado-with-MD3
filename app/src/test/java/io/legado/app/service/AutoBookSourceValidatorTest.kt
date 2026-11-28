package io.legado.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoBookSourceValidatorTest {
    @Test
    fun scheduleUsesPersistedCompletionTime() {
        val day = 86_400_000L
        assertTrue(isAutoSourceCheckDue(day, 0L))
        assertFalse(isAutoSourceCheckDue(2 * day - 1, day))
        assertTrue(isAutoSourceCheckDue(2 * day, day))
        assertTrue(isAutoSourceCheckDue(day - 1, day))
    }

    @Test
    fun acceptsSingleSourceOrArray() {
        val source = """{"bookSourceName":"Example","bookSourceUrl":"https://example.invalid"}"""
        assertEquals("Example", parseAutoSourceJson(source).single().bookSourceName)
        assertEquals("https://example.invalid", parseAutoSourceJson("[$source]").single().bookSourceUrl)
    }

    @Test
    fun rejectsIncompleteAndAmbiguousFiles() {
        val source = """{"bookSourceName":"Example","bookSourceUrl":"https://example.invalid"}"""
        listOf("[]", "{}", "[$source, $source]", "[$source]{}", "[$source", "[null]").forEach {
            assertTrue(runCatching { parseAutoSourceJson(it) }.isFailure)
        }
    }
}
