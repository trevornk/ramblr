package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistoryReprocessStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun legacyAbsentAndNullRawKeepSavedCleanupWithoutWriteback() {
        val file = temp.newFile()
        val original = """
            {"timestamp":1,"cleanedText":"Saved synthetic cleanup"}
            {"timestamp":2,"rawText":null,"cleanedText":"Another synthetic cleanup"}
        """.trimIndent()
        file.writeText(original)

        assertEquals(
            listOf(
                DictationHistoryEntry(2, "", "Another synthetic cleanup"),
                DictationHistoryEntry(1, "", "Saved synthetic cleanup"),
            ),
            DictationHistoryStore(file).all(),
        )
        assertEquals(original, file.readText())
    }

    @Test
    fun deletionAndCapacityEvictionBothCloseAuthorization() {
        val store = DictationHistoryStore(temp.newFile(), maxEntries = 1)
        val source = DictationHistoryEntry(1, "Synthetic raw", "Synthetic saved cleanup")
        store.add(source)
        val local = ProviderChainEntry(ProviderKind.LOCAL, "")
        val environment = HistoryReprocessEnvironment(
            savedAccessDenial = { null },
            retentionEnabled = { true },
            contains = { it in store.all() },
            entries = { listOf(local) },
            cloudEnabled = { false },
            consentMissing = { true },
            credential = { error("Credential lookup for local") },
            localModel = { HistoryLocalModel("/synthetic/model.gguf", "Test model", PostProcessor.SIMPLE_PROMPT) },
            actionCurrent = { true },
        )
        val action = HistoryReprocessAction.Cleanup(CleanupPersonas.CASUAL)
        val session = HistoryReprocessSession(source, environment)
        val route = environment.options(source, action).routes.single()
        val deleted = session.begin(route)!!
        assertTrue(session.confirm(deleted))
        assertTrue(session.isAuthorized(deleted))
        store.delete(source.timestamp)
        assertFalse(session.isAuthorized(deleted))
        session.cancel()

        store.add(source)
        val evicted = session.begin(route)!!
        assertTrue(session.confirm(evicted))
        store.add(DictationHistoryEntry(2, "Synthetic replacement", null))
        assertFalse(session.isAuthorized(evicted))
        assertEquals(HistoryReprocessBlock.SOURCE_REMOVED, session.invalidReason(evicted))
    }
}
