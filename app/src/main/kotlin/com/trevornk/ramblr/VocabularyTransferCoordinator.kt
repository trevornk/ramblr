package com.trevornk.ramblr

import android.content.SharedPreferences
import java.io.IOException
import java.util.UUID

internal interface VocabularyTermStore {
    fun <T> withLock(block: () -> T): T = block()
    fun readRaw(): String?
    fun writeRaw(raw: String?)
}

internal class SharedPrefsVocabularyTermStore(
    private val prefs: SharedPreferences,
    private val key: String,
) : VocabularyTermStore {
    override fun <T> withLock(block: () -> T): T = synchronized(lock, block)

    override fun readRaw(): String? = try {
        prefs.getString(key, null)
    } catch (e: ClassCastException) {
        throw IOException("Invalid vocabulary preference", e)
    }

    override fun writeRaw(raw: String?) {
        // SharedPreferences changes its in-memory value even when commit reports a disk failure.
        val editor = prefs.edit()
        if (raw == null) editor.remove(key) else editor.putString(key, raw)
        if (!editor.commit()) throw IOException("Failed to commit vocabulary terms")
    }

    companion object {
        private val lock = Any()
    }
}

internal interface CorrectionStoreSession {
    val maxEntries: Int
    val maxBytes: Int
    fun readAll(): List<CorrectionMapping>
    fun prepareReplacement(entries: List<CorrectionMapping>): () -> Unit
}

internal interface CorrectionTransactionStore {
    fun <T> withLock(block: (CorrectionStoreSession) -> T): T
}

internal data class TransferUndoReceipt(val before: TransferSnapshot, val after: TransferSnapshot)

internal sealed interface TransferExportResult {
    data class Exported(val bytes: ByteArray, val termCount: Int, val correctionCount: Int) : TransferExportResult
    data class CodecFailure(val error: TransferCodecError) : TransferExportResult
    data object IoFailure : TransferExportResult
}

internal sealed interface TransferPreviewResult {
    data class Ready(val preview: ImportPreview) : TransferPreviewResult
    data class Malformed(val error: TransferCodecError) : TransferPreviewResult
    data class Rejected(val plan: TransferPlanResult) : TransferPreviewResult
    data object IoFailure : TransferPreviewResult
}

internal sealed interface TransferApplyResult {
    data class Applied(val receipt: TransferUndoReceipt) : TransferApplyResult
    data object NoChanges : TransferApplyResult
    data object StalePreview : TransferApplyResult
    data object InvalidResult : TransferApplyResult
    data class IoFailure(val compensated: Boolean) : TransferApplyResult
}

internal sealed interface TransferUndoResult {
    data object Undone : TransferUndoResult
    data object StaleState : TransferUndoResult
    data class IoFailure(val compensated: Boolean) : TransferUndoResult
}

/** Coordinates the merge and same-session undo across the preference and correction file. */
internal class VocabularyTransferCoordinator(
    private val termStore: VocabularyTermStore,
    private val correctionStore: CorrectionTransactionStore,
    private val limits: TransferLimits = TransferLimits.DEFAULT,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    fun exportBytes(): TransferExportResult = try {
        val snapshot = withStores { snapshot(it) }
        val terms = snapshot.terms
        when (val encoded = VocabularyTransferCodec.encode(terms, snapshot.corrections, limits)) {
            is TransferEncodeResult.Encoded ->
                TransferExportResult.Exported(encoded.bytes, terms.size, snapshot.corrections.size)
            is TransferEncodeResult.Failed -> TransferExportResult.CodecFailure(encoded.error)
        }
    } catch (_: IOException) {
        TransferExportResult.IoFailure
    }

    fun previewImport(bytes: ByteArray): TransferPreviewResult {
        val document = when (val decoded = VocabularyTransferCodec.decode(bytes, limits)) {
            is TransferDecodeResult.Valid -> decoded.document
            is TransferDecodeResult.Invalid -> return TransferPreviewResult.Malformed(decoded.error)
        }
        return try {
            withStores { session ->
                when (val plan = VocabularyTransferPlanner.plan(snapshot(session), document, effectiveLimits(session))) {
                    is TransferPlanResult.Ready -> TransferPreviewResult.Ready(plan.preview)
                    else -> TransferPreviewResult.Rejected(plan)
                }
            }
        } catch (_: IOException) {
            TransferPreviewResult.IoFailure
        }
    }

    fun apply(preview: ImportPreview): TransferApplyResult = try {
        withStores { session ->
            val current = snapshot(session)
            if (current != preview.before) return@withStores TransferApplyResult.StalePreview
            val replanned = VocabularyTransferPlanner.plan(current, preview.document, effectiveLimits(session))
            if (replanned !is TransferPlanResult.Ready || replanned.preview != preview) {
                return@withStores TransferApplyResult.InvalidResult
            }
            if (!preview.hasChanges) return@withStores TransferApplyResult.NoChanges

            val after = TransferSnapshot(
                if (preview.termsToAdd.isEmpty()) current.rawTerms else VocabularyTerms.serialize(preview.resultingTerms),
                current.corrections + preview.correctionsToAdd.map { it.asMapping(idGenerator()) },
            )
            when (val outcome = writeTwoStores(session, from = current, to = after)) {
                WriteOutcome.Success -> TransferApplyResult.Applied(TransferUndoReceipt(current, after))
                is WriteOutcome.Failure -> TransferApplyResult.IoFailure(outcome.compensated)
            }
        }
    } catch (_: IOException) {
        // Reads or preflight failed before any mutation.
        TransferApplyResult.IoFailure(compensated = true)
    }

    fun undo(receipt: TransferUndoReceipt): TransferUndoResult = try {
        withStores { session ->
            val current = snapshot(session)
            if (current != receipt.after) return@withStores TransferUndoResult.StaleState
            when (val outcome = writeTwoStores(session, from = current, to = receipt.before)) {
                WriteOutcome.Success -> TransferUndoResult.Undone
                is WriteOutcome.Failure -> TransferUndoResult.IoFailure(outcome.compensated)
            }
        }
    } catch (_: IOException) {
        TransferUndoResult.IoFailure(compensated = true)
    }

    private fun snapshot(session: CorrectionStoreSession) = TransferSnapshot(termStore.readRaw(), session.readAll())

    // Editor writes take the first lock. Existing correction writes take the second lock.
    private fun <T> withStores(block: (CorrectionStoreSession) -> T): T =
        termStore.withLock { correctionStore.withLock(block) }

    private fun effectiveLimits(session: CorrectionStoreSession) = limits.copy(
        maxCorrections = minOf(limits.maxCorrections, session.maxEntries),
        maxCorrectionBytes = minOf(limits.maxCorrectionBytes, session.maxBytes),
    )

    private sealed interface WriteOutcome {
        data object Success : WriteOutcome
        data class Failure(val compensated: Boolean) : WriteOutcome
    }

    private fun writeTwoStores(
        session: CorrectionStoreSession,
        from: TransferSnapshot,
        to: TransferSnapshot,
    ): WriteOutcome {
        // Validate and serialize both correction replacements before either store changes.
        val correctionsChanged = from.corrections != to.corrections
        val replace = if (correctionsChanged) session.prepareReplacement(to.corrections) else null
        val restore = if (correctionsChanged) session.prepareReplacement(from.corrections) else null
        val termsChanged = from.rawTerms != to.rawTerms
        var termsAttempted = false
        try {
            replace?.invoke()
            if (termsChanged) {
                termsAttempted = true
                termStore.writeRaw(to.rawTerms)
            }
        } catch (_: IOException) {
            // A correction write can fail after moving the file. A failed preference commit can
            // change the in-memory value. Try both restorations even when the first one fails.
            val correctionMatches = try {
                restore == null || session.readAll() == from.corrections
            } catch (_: IOException) {
                false
            }
            val correctionsRestored = correctionMatches || restoreSafely(restore)
            val termsRestored = !termsAttempted || restoreSafely { termStore.writeRaw(from.rawTerms) }
            return WriteOutcome.Failure(correctionsRestored && termsRestored)
        }
        return WriteOutcome.Success
    }

    private fun restoreSafely(restore: (() -> Unit)?): Boolean = try {
        restore?.invoke()
        true
    } catch (_: IOException) {
        false
    }
}
