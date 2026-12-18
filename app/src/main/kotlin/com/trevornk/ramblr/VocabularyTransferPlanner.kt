package com.trevornk.ramblr

internal data class TransferSnapshot(
    val rawTerms: String?,
    val corrections: List<CorrectionMapping>,
) {
    val terms: List<String> get() = VocabularyTerms.parse(rawTerms ?: VocabularyTerms.DEFAULT_SERIALIZED)
}

internal data class CorrectionRuleKey(
    val words: List<String>,
    val targetPackage: String?,
)

internal enum class ConflictReason {
    EXISTING_RULE_WINS,
    INBOUND_DIVERGENT,
}

internal data class CorrectionConflict(
    val heard: String,
    val targetPackage: String?,
    val existingIntended: String?,
    val inboundIntendedValues: List<String>,
    val candidateCount: Int,
    val reason: ConflictReason,
)

internal enum class LimitKind {
    TERMS_COUNT,
    TERMS_BYTES,
    CORRECTIONS_COUNT,
    CORRECTIONS_BYTES,
}

internal data class ImportPreview(
    val before: TransferSnapshot,
    val document: VocabularyTransferDocument,
    val termsToAdd: List<String>,
    val skippedDuplicateTerms: Int,
    val correctionsToAdd: List<PortableCorrectionRule>,
    val skippedDuplicateCorrections: Int,
    val conflicts: List<CorrectionConflict>,
    val resultingTerms: List<String>,
    val resultingCorrectionCount: Int,
) {
    val addedTermCount: Int get() = termsToAdd.size
    val addedCorrectionCount: Int get() = correctionsToAdd.size
    val conflictCount: Int get() = conflicts.size
    val existingConflictCount: Int get() = conflicts.count { it.reason == ConflictReason.EXISTING_RULE_WINS }
    val inboundConflictCount: Int get() = conflicts.count { it.reason == ConflictReason.INBOUND_DIVERGENT }
    val skippedConflictingRules: Int get() = conflicts.sumOf { it.candidateCount }
    val hasChanges: Boolean get() = termsToAdd.isNotEmpty() || correctionsToAdd.isNotEmpty()
}

internal sealed interface TransferPlanResult {
    data class Ready(val preview: ImportPreview) : TransferPlanResult
    data class OverLimit(val kind: LimitKind, val actual: Int, val max: Int) : TransferPlanResult
    data class InvalidResult(val error: TransferCodecError) : TransferPlanResult
}

/**
 * Pure merge-only import planner.
 * - Existing terms win on case-insensitive match.
 * - Existing corrections win on (CorrectionMemoryMatcher.words(heard), exact targetPackage).
 * - Inbound rules with divergent intended values for the same runtime key are ALL skipped
 *   and reported as [ConflictReason.INBOUND_DIVERGENT] while unrelated changes still apply.
 * - Both sections and resulting merged size/count limits are validated before any side effects.
 */
internal object VocabularyTransferPlanner {
    private const val PLACEHOLDER_UUID = "00000000-0000-0000-0000-000000000000"

    fun plan(
        before: TransferSnapshot,
        document: VocabularyTransferDocument,
        limits: TransferLimits = TransferLimits.DEFAULT,
    ): TransferPlanResult {
        // 1. Terms: case-insensitive deduplication, existing spelling wins.
        val beforeTerms = before.terms
        val seenTermKeys = beforeTerms.mapTo(HashSet()) { it.lowercase() }
        val termsToAdd = ArrayList<String>()
        var skippedDuplicateTerms = 0

        for (term in document.terms) {
            val key = term.lowercase()
            if (!seenTermKeys.add(key)) {
                skippedDuplicateTerms++
            } else {
                termsToAdd += term
            }
        }
        val resultingTerms = beforeTerms + termsToAdd
        if (resultingTerms.size > limits.maxTerms) {
            return TransferPlanResult.OverLimit(LimitKind.TERMS_COUNT, resultingTerms.size, limits.maxTerms)
        }
        val resultingTermsBytes = VocabularyTerms.serialize(resultingTerms).toByteArray(Charsets.UTF_8).size
        if (resultingTermsBytes > limits.maxTermsBytes) {
            return TransferPlanResult.OverLimit(LimitKind.TERMS_BYTES, resultingTermsBytes, limits.maxTermsBytes)
        }

        // 2. Corrections: key by normalized matcher words + exact targetPackage.
        val existingByKey = LinkedHashMap<CorrectionRuleKey, CorrectionMapping>(before.corrections.size)
        for (rule in before.corrections) {
            val words = CorrectionMemoryMatcher.words(rule.heard) ?: continue
            existingByKey[CorrectionRuleKey(words, rule.targetPackage)] = rule
        }

        val groupedInbound = LinkedHashMap<CorrectionRuleKey, MutableList<PortableCorrectionRule>>()
        for (rule in document.corrections) {
            val words = CorrectionMemoryMatcher.words(rule.heard)
                ?: error("Inbound rule must be validated by VocabularyTransferCodec before planning")
            val key = CorrectionRuleKey(words, rule.targetPackage)
            groupedInbound.getOrPut(key) { ArrayList() }.add(rule)
        }

        val correctionsToAdd = ArrayList<PortableCorrectionRule>()
        val conflicts = ArrayList<CorrectionConflict>()
        var skippedDuplicateCorrections = 0

        for ((key, candidates) in groupedInbound) {
            val distinctIntended = candidates.map { it.intended }.distinct()
            val existing = existingByKey[key]
            if (distinctIntended.size > 1) {
                conflicts += CorrectionConflict(
                    heard = candidates.first().heard,
                    targetPackage = key.targetPackage,
                    existingIntended = existing?.intended,
                    inboundIntendedValues = distinctIntended,
                    candidateCount = candidates.size,
                    reason = ConflictReason.INBOUND_DIVERGENT,
                )
                continue
            }

            val candidate = candidates.first()
            if (existing != null) {
                if (existing.intended == candidate.intended) {
                    skippedDuplicateCorrections += candidates.size
                } else {
                    conflicts += CorrectionConflict(
                        heard = candidate.heard,
                        targetPackage = key.targetPackage,
                        existingIntended = existing.intended,
                        inboundIntendedValues = distinctIntended,
                        candidateCount = candidates.size,
                        reason = ConflictReason.EXISTING_RULE_WINS,
                    )
                }
            } else {
                correctionsToAdd += candidate
                skippedDuplicateCorrections += candidates.size - 1
            }
        }

        val resultingCorrectionCount = before.corrections.size + correctionsToAdd.size
        if (resultingCorrectionCount > limits.maxCorrections) {
            return TransferPlanResult.OverLimit(
                LimitKind.CORRECTIONS_COUNT,
                resultingCorrectionCount,
                limits.maxCorrections,
            )
        }

        val projectedEntries = before.corrections + correctionsToAdd.map { it.asMapping(PLACEHOLDER_UUID) }
        val projectedCorrectionBytes = estimateStoreJsonlBytes(projectedEntries)
        if (projectedCorrectionBytes > limits.maxCorrectionBytes) {
            return TransferPlanResult.OverLimit(
                LimitKind.CORRECTIONS_BYTES,
                projectedCorrectionBytes,
                limits.maxCorrectionBytes,
            )
        }

        // A merged snapshot must itself fit the portable format and its per-field limits.
        val encoded = VocabularyTransferCodec.encode(resultingTerms, projectedEntries, limits)
        if (encoded is TransferEncodeResult.Failed) return TransferPlanResult.InvalidResult(encoded.error)

        return TransferPlanResult.Ready(
            ImportPreview(
                before = before,
                document = document,
                termsToAdd = termsToAdd,
                skippedDuplicateTerms = skippedDuplicateTerms,
                correctionsToAdd = correctionsToAdd,
                skippedDuplicateCorrections = skippedDuplicateCorrections,
                conflicts = conflicts,
                resultingTerms = resultingTerms,
                resultingCorrectionCount = resultingCorrectionCount,
            ),
        )
    }

    /** Matches Android org.json.JSONObject line format (including '\/' escaping) for accurate pre-flight sizing. */
    internal fun estimateStoreJsonlBytes(entries: List<CorrectionMapping>): Int {
        if (entries.isEmpty()) return 0
        val sb = StringBuilder()
        entries.forEachIndexed { index, entry ->
            if (index > 0) sb.append('\n')
            sb.append("{\"id\":")
            sb.appendOrgJsonString(entry.id)
            sb.append(",\"heard\":")
            sb.appendOrgJsonString(entry.heard)
            sb.append(",\"intended\":")
            sb.appendOrgJsonString(entry.intended)
            sb.append(",\"targetPackage\":")
            if (entry.targetPackage == null) sb.append("null") else sb.appendOrgJsonString(entry.targetPackage)
            sb.append('}')
        }
        return sb.toString().toByteArray(Charsets.UTF_8).size
    }

    private fun StringBuilder.appendOrgJsonString(value: String) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '/' -> append("\\/")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }
}
