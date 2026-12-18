package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VocabularyTransferPlannerTest {

    @Test
    fun existingTermAndRuleWinAndInboundDivergentRulesAreAllSkippedWhileUnrelatedApply() {
        val before = TransferSnapshot(
            rawTerms = " FastHTML \n fasthtml",
            corrections = listOf(
                CorrectionMapping("11111111-1111-1111-1111-111111111111", "fast a i", "fast.ai", null),
            ),
        )
        val inbound = VocabularyTransferDocument(
            terms = listOf("fasthtml", "Solveit", "solveit"),
            corrections = listOf(
                // Conflicts with existing rule (same matcher words + null scope) -> existing wins
                PortableCorrectionRule("FAST A I", "FastAI", null),
                // Same words but different exact scope -> distinct key, should add
                PortableCorrectionRule("fast a i", "FastAI", "com.example.chat"),
                // Inbound divergent for same runtime key -> skip ALL candidates, do NOT pick first
                PortableCorrectionRule("pie torch", "PyTorch", null),
                PortableCorrectionRule("Pie\u2003Torch", "PieTorch", null),
                PortableCorrectionRule("PIE TORCH", "PyTorch", null),
                // Unrelated valid rule -> must still apply
                PortableCorrectionRule("n b dev", "nbdev", null),
            ),
        )

        val ready = VocabularyTransferPlanner.plan(before, inbound) as TransferPlanResult.Ready
        val preview = ready.preview

        assertEquals(listOf("Solveit"), preview.termsToAdd)
        assertEquals(2, preview.skippedDuplicateTerms)
        assertEquals(
            listOf(
                PortableCorrectionRule("fast a i", "FastAI", "com.example.chat"),
                PortableCorrectionRule("n b dev", "nbdev", null),
            ),
            preview.correctionsToAdd,
        )
        assertEquals(2, preview.conflictCount)
        assertEquals(1, preview.existingConflictCount)
        assertEquals(1, preview.inboundConflictCount)

        val divergent = preview.conflicts.single { it.reason == ConflictReason.INBOUND_DIVERGENT }
        assertEquals(listOf("PyTorch", "PieTorch"), divergent.inboundIntendedValues)
        assertEquals(3, divergent.candidateCount)
        assertEquals(4, preview.skippedConflictingRules)
    }

    @Test
    fun rejectsOverLimitResultingCountsAcrossBothSections() {
        val before = TransferSnapshot(
            rawTerms = "One\nTwo",
            corrections = listOf(
                CorrectionMapping("11111111-1111-1111-1111-111111111111", "foo", "bar", null),
            ),
        )
        val limits = TransferLimits(maxTerms = 2, maxCorrections = 2)
        val overTerms = VocabularyTransferDocument(terms = listOf("Three"), corrections = emptyList())
        val termRes = VocabularyTransferPlanner.plan(before, overTerms, limits) as TransferPlanResult.OverLimit
        assertEquals(LimitKind.TERMS_COUNT, termRes.kind)

        val overCorrections = VocabularyTransferDocument(
            terms = emptyList(),
            corrections = listOf(
                PortableCorrectionRule("alpha", "Alpha", null),
                PortableCorrectionRule("beta", "Beta", null),
            ),
        )
        val corrRes = VocabularyTransferPlanner.plan(before, overCorrections, limits) as TransferPlanResult.OverLimit
        assertEquals(LimitKind.CORRECTIONS_COUNT, corrRes.kind)
        assertTrue(corrRes.actual > corrRes.max)
    }

    @Test
    fun rejectsMergedPortablePayloadThatExceedsLimitEvenWhenEachInputFits() {
        val limits = TransferLimits(maxPayloadBytes = 80)
        val before = TransferSnapshot("A".repeat(30), emptyList())
        val incoming = VocabularyTransferDocument(terms = listOf("B".repeat(30)), corrections = emptyList())
        val result = VocabularyTransferPlanner.plan(before, incoming, limits) as TransferPlanResult.InvalidResult
        assertEquals(TransferCodecError.PAYLOAD_TOO_LARGE, result.error)
    }

}
