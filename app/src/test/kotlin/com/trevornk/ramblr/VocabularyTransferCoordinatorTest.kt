package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class VocabularyTransferCoordinatorTest {

    private class FakeTermStore(initial: String? = null) : VocabularyTermStore {
        var raw: String? = initial
        var failNextWrite: IOException? = null
        var writeCount = 0

        override fun readRaw(): String? = raw
        override fun writeRaw(raw: String?) {
            writeCount++
            this.raw = raw
            failNextWrite?.let {
                failNextWrite = null
                throw it
            }
        }
    }

    private class FakeCorrectionStore(
        initial: List<CorrectionMapping> = emptyList(),
        private val maxEntries: Int = CorrectionMappingValidation.MAX_ENTRIES,
        private val maxBytes: Int = TransferLimits.DEFAULT_MAX_CORRECTION_BYTES,
    ) : CorrectionTransactionStore {
        var entries: List<CorrectionMapping> = initial
        var failWriteOnCall: Int? = null
        var writeCount = 0

        override fun <T> withLock(block: (CorrectionStoreSession) -> T): T = block(
            object : CorrectionStoreSession {
                override val maxEntries: Int get() = this@FakeCorrectionStore.maxEntries
                override val maxBytes: Int get() = this@FakeCorrectionStore.maxBytes
                override fun readAll(): List<CorrectionMapping> = entries
                override fun prepareReplacement(entries: List<CorrectionMapping>): () -> Unit = {
                    writeCount++
                    if (failWriteOnCall == writeCount) throw IOException("Simulated correction write failure")
                    this@FakeCorrectionStore.entries = entries
                }
            },
        )
    }

    private fun validPayload(
        terms: List<String> = listOf("Solveit"),
        corrections: List<CorrectionMapping> = listOf(
            CorrectionMapping("99999999-9999-9999-9999-999999999999", "n b dev", "nbdev", null),
        ),
    ): ByteArray = (VocabularyTransferCodec.encode(terms, corrections) as TransferEncodeResult.Encoded).bytes

    @Test
    fun malformedOrOverLimitPayloadPerformsZeroWrites() {
        val termStore = FakeTermStore("  FastHTML \n fasthtml\n")
        val corrStore = FakeCorrectionStore()
        val coordinator = VocabularyTransferCoordinator(termStore, corrStore)

        val bad = coordinator.previewImport("{not json".toByteArray())
        assertTrue(bad is TransferPreviewResult.Malformed)
        val oversized = coordinator.previewImport(ByteArray(TransferLimits.DEFAULT_MAX_PAYLOAD_BYTES + 1))
        assertEquals(TransferPreviewResult.Malformed(TransferCodecError.PAYLOAD_TOO_LARGE), oversized)
        assertEquals(0, termStore.writeCount)
        assertEquals(0, corrStore.writeCount)
    }

    @Test
    fun applyPreservesExistingIdsSupportsOneStepUndoAndRejectsStalePreviewOrStaleUndo() {
        val existing = CorrectionMapping("11111111-1111-1111-1111-111111111111", "fast a i", "fast.ai", null)
        val termStore = FakeTermStore("  FastHTML \n fasthtml\n")
        val corrStore = FakeCorrectionStore(listOf(existing))
        val coordinator = VocabularyTransferCoordinator(
            termStore = termStore,
            correctionStore = corrStore,
            idGenerator = { "22222222-2222-2222-2222-222222222222" },
        )

        val preview = (coordinator.previewImport(validPayload()) as TransferPreviewResult.Ready).preview

        // Mutate before apply -> stale preview rejected with zero writes
        termStore.raw = "FastHTML"
        assertEquals(TransferApplyResult.StalePreview, coordinator.apply(preview))
        assertEquals(0, corrStore.writeCount)

        // Restore and apply cleanly
        termStore.raw = "  FastHTML \n fasthtml\n"
        val applied = coordinator.apply(preview) as TransferApplyResult.Applied
        assertEquals("FastHTML\nSolveit", termStore.raw)
        assertEquals(existing.id, corrStore.entries.first().id)
        assertEquals("22222222-2222-2222-2222-222222222222", corrStore.entries.last().id)

        // Mutate after apply -> undo rejected to avoid clobbering edits
        termStore.raw = "FastHTML\nSolveit\nUserEdit"
        assertEquals(TransferUndoResult.StaleState, coordinator.undo(applied.receipt))
        assertEquals("FastHTML\nSolveit\nUserEdit", termStore.raw)

        // Restore to post-apply state -> undo succeeds and restores exact before snapshot
        termStore.raw = "FastHTML\nSolveit"
        assertEquals(TransferUndoResult.Undone, coordinator.undo(applied.receipt))
        assertEquals("  FastHTML \n fasthtml\n", termStore.raw)
        assertEquals(listOf(existing), corrStore.entries)
    }

    @Test
    fun termStoreWriteFailureCompensatesCorrectionStoreBackToBeforeSnapshot() {
        val existing = CorrectionMapping("11111111-1111-1111-1111-111111111111", "fast a i", "fast.ai", null)
        val termStore = FakeTermStore("  FastHTML \n fasthtml\n")
        val corrStore = FakeCorrectionStore(listOf(existing))
        val coordinator = VocabularyTransferCoordinator(termStore, corrStore)

        val preview = (coordinator.previewImport(validPayload()) as TransferPreviewResult.Ready).preview
        termStore.failNextWrite = IOException("Disk full")

        val result = coordinator.apply(preview) as TransferApplyResult.IoFailure
        assertTrue(result.compensated)
        assertEquals("  FastHTML \n fasthtml\n", termStore.raw)
        assertEquals(listOf(existing), corrStore.entries)
        assertEquals(2, corrStore.writeCount) // forward write + compensating rollback
    }

    @Test
    fun failedCompensationIsExplicitlyReported() {
        val existing = CorrectionMapping("11111111-1111-1111-1111-111111111111", "fast a i", "fast.ai", null)
        val termStore = FakeTermStore("  FastHTML \n fasthtml\n")
        val corrStore = FakeCorrectionStore(listOf(existing))
        val coordinator = VocabularyTransferCoordinator(termStore, corrStore)

        val preview = (coordinator.previewImport(validPayload()) as TransferPreviewResult.Ready).preview
        termStore.failNextWrite = IOException("Prefs commit failed")
        corrStore.failWriteOnCall = 2 // fail compensating rollback

        val result = coordinator.apply(preview) as TransferApplyResult.IoFailure
        assertFalse(result.compensated)
    }

    @Test
    fun undoRemovesPreferenceThatWasOriginallyAbsent() {
        val termStore = FakeTermStore()
        val corrStore = FakeCorrectionStore()
        val coordinator = VocabularyTransferCoordinator(termStore, corrStore)
        val preview = (coordinator.previewImport(validPayload(terms = listOf("New"))) as TransferPreviewResult.Ready).preview
        val applied = coordinator.apply(preview) as TransferApplyResult.Applied
        assertTrue(termStore.raw.orEmpty().endsWith("\nNew"))
        assertEquals(TransferUndoResult.Undone, coordinator.undo(applied.receipt))
        assertEquals(null, termStore.raw)
        assertTrue(corrStore.entries.isEmpty())
    }

    @Test
    fun correctionOnlyImportLeavesRawPreferenceUntouchedAndRejectsNewerCorrection() {
        val termStore = FakeTermStore(" FastHTML \n")
        val corrStore = FakeCorrectionStore()
        val coordinator = VocabularyTransferCoordinator(termStore, corrStore)
        val preview = (coordinator.previewImport(validPayload(terms = emptyList())) as TransferPreviewResult.Ready).preview
        val applied = coordinator.apply(preview) as TransferApplyResult.Applied
        assertEquals(0, termStore.writeCount)
        val edited = corrStore.entries.single().copy(intended = "NBDev")
        corrStore.entries = listOf(edited)
        assertEquals(TransferUndoResult.StaleState, coordinator.undo(applied.receipt))
        assertEquals(listOf(edited), corrStore.entries)
        assertEquals(0, termStore.writeCount)
    }

    @Test
    fun failedUndoRestoresBothPostImportStoresAndCanBeRetried() {
        val termStore = FakeTermStore()
        val corrStore = FakeCorrectionStore()
        val coordinator = VocabularyTransferCoordinator(termStore, corrStore)
        val preview = (coordinator.previewImport(validPayload(listOf("New"))) as TransferPreviewResult.Ready).preview
        val applied = coordinator.apply(preview) as TransferApplyResult.Applied
        termStore.failNextWrite = IOException("Disk full")
        assertEquals(TransferUndoResult.IoFailure(compensated = true), coordinator.undo(applied.receipt))
        assertEquals(applied.receipt.after.rawTerms, termStore.raw)
        assertEquals(applied.receipt.after.corrections, corrStore.entries)
        assertEquals(TransferUndoResult.Undone, coordinator.undo(applied.receipt))
    }

}
