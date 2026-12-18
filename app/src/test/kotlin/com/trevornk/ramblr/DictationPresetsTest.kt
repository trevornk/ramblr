package com.trevornk.ramblr

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationPresetsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
    private val store = DictationPresetStore(context)
    private val ready = PresetReadiness(
        localTranscription = LocalModelReadiness.READY,
        cloudStepConfigured = { _, _ -> true },
    )
    private val fastRaw = DictationPreset(PresetRouting.FAST, PresetStyle.VERBATIM)
    private val fastNatural = DictationPreset(PresetRouting.FAST, PresetStyle.NATURAL)
    private val bestRaw = DictationPreset(PresetRouting.BEST_QUALITY, PresetStyle.VERBATIM)
    private val bestNotes = DictationPreset(PresetRouting.BEST_QUALITY, PresetStyle.STRUCTURED)

    @Test fun `fresh settings have nine choices and all Private choices fail closed`() {
        val model = store.read(ready)
        assertEquals(9, model.options.map { it.preset }.toSet().size)
        assertNull(model.current.matched)
        for (style in PresetStyle.entries) {
            val preset = DictationPreset(PresetRouting.PRIVATE, style)
            assertEquals(PresetSupport.UNSUPPORTED, model.options.single { it.preset == preset }.support)
            assertTrue(store.previewApply(preset, ready) is PresetPreview.Blocked)
        }
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun `missing model and offline cloud have different support without hiding egress`() {
        val readiness = ready.copy(localTranscription = LocalModelReadiness.NOT_INSTALLED, cloudOnline = false)
        val options = store.read(readiness).options.associateBy { it.preset }
        assertEquals(PresetSupport.NEEDS_SETUP, options.getValue(fastRaw).support)
        assertTrue(PresetReason.LOCAL_MODEL_MISSING in options.getValue(fastRaw).reasons)
        assertTrue(store.previewApply(fastRaw, readiness) is PresetPreview.Blocked)
        assertEquals(PresetSupport.TEMPORARILY_UNAVAILABLE, options.getValue(bestRaw).support)
        val plan = change(store.previewApply(bestRaw, readiness))
        assertTrue(PresetEgress.CLOUD_BATCH_AUDIO in plan.addedEgress)
        assertEquals(PresetResult.ConfirmationRequired, plan.confirm())
    }

    @Test fun `cancel is terminal and normal apply restore recovers unset defaults`() {
        val cancelled = change(store.previewApply(bestRaw, ready))
        cancelled.cancel()
        assertEquals(PresetResult.Cancelled, cancelled.confirm(allowDisclosure = true))
        assertTrue(prefs.all.isEmpty())

        val apply = change(store.previewApply(bestNotes, ready))
        val restore = completed(apply.confirm(allowDisclosure = true))
        assertEquals("notes", prefs.getString("cleanup_style", null))
        assertEquals(CleanupPersonas.NOTES.prompt, prefs.getString("post_processing_prompt", null))
        assertEquals(bestNotes, store.read(ready).current.matched)
        completed(change(restore.preview()).confirm())
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun `legacy chain normalization and legacy prompt inference never rewrite settings`() {
        val legacyChain = """[{"kind":"LOCAL","model":"local"},{"kind":"OPENAI","model":"old"}]"""
        prefs.edit().putString("provider_chain_entries", legacyChain)
            .putBoolean("use_post_processing", true)
            .putBoolean(KeyboardTranslationReadiness.KEY_CONSENT, true)
            .putString("post_processing_prompt", CleanupPersonas.NOTES.prompt).apply()
        val before = prefs.all
        val notes = DictationPreset(PresetRouting.FAST, PresetStyle.STRUCTURED)
        assertEquals(notes, store.read(ready).current.matched)
        val restore = completed(change(store.previewApply(bestNotes, ready)).confirm(allowDisclosure = true))
        assertEquals(legacyChain, prefs.getString("provider_chain_entries", null))
        completed(change(restore.preview()).confirm())
        assertEquals(before, prefs.all)
    }

    @Test fun `backup restored chain and prompt choices survive projected Custom`() {
        val chain = ProviderChainStore.serialize(ProviderChain(listOf(
            ProviderChainEntry(ProviderKind.GEMINI, "cleanup-a", "https://synthetic.invalid/private",
                transcriptionModel = "speech-a", id = "first"),
            ProviderChainEntry(ProviderKind.OPENAI, "cleanup-b", enabled = false, id = "disabled"),
        )))
        val prompt = "synthetic custom prompt"
        val perApp = PerAppPersonaStore.serialize(mapOf("example.app" to "notes"))
        restoreBackup(mapOf("provider_chain_entries" to chain, "post_processing_prompt" to prompt,
            "per_app_cleanup_persona" to perApp, "cleanup_style" to "missing-custom"))
        val before = prefs.all
        val unavailable = store.read(PresetReadiness()).options.single { it.preset == bestNotes }
        assertEquals(PresetSupport.NEEDS_SETUP, unavailable.support)
        val plan = change(store.previewApply(bestNotes, ready))
        assertNull(plan.projected.matched)
        assertTrue(PresetCustomReason.SAVED_PROMPT_OR_STYLE in plan.projected.reasons)
        assertTrue(PresetCustomReason.PER_APP_STYLES in plan.projected.reasons)
        assertFalse(plan.diff.toString().contains(prompt))
        assertFalse(plan.diff.toString().contains("synthetic.invalid"))
        val restore = completed(plan.confirm(allowDisclosure = true))
        before.forEach { (key, value) -> assertEquals(value, prefs.all[key]) }
        completed(change(restore.preview()).confirm())
        assertEquals(before, prefs.all)
    }

    @Test fun `previews stale on relevant external edits including read only inputs`() {
        val plan = change(store.previewApply(bestRaw, ready))
        prefs.edit().putBoolean(CloudLiveToggle.KEY, true).apply()
        assertEquals(PresetResult.Stale, plan.confirm(allowDisclosure = true))
        assertTrue(prefs.getBoolean("use_local", true))
        val newPlan = change(store.previewApply(bestRaw, ready))
        assertTrue(PresetEgress.CLOUD_LIVE_AUDIO in newPlan.addedEgress)
        val restore = completed(newPlan.confirm(allowDisclosure = true))
        val restorePlan = change(restore.preview())
        prefs.edit().putString("provider_chain_entries", "[]").apply()
        assertEquals(PresetResult.Stale, restorePlan.confirm(allowDisclosure = true))
        assertEquals(PresetPreview.Stale, restore.preview())
    }

    @Test fun `local cloud cleanup consent is independent and enables translation even after cleanup is off`() {
        val plan = change(store.previewApply(fastNatural, ready))
        assertTrue(plan.requiresLocalCleanupConsent)
        assertTrue(PresetEgress.CLOUD_KEYBOARD_TRANSLATION in plan.addedEgress)
        assertEquals(PresetResult.ConfirmationRequired, plan.confirm(allowDisclosure = true))
        assertTrue(prefs.all.isEmpty())
        val original = completed(plan.confirm(allowDisclosure = true, grantLocalCleanupConsent = true))
        assertTrue(prefs.getBoolean(KeyboardTranslationReadiness.KEY_CONSENT, false))

        val verbatim = change(store.previewApply(fastRaw, ready))
        val restoreCleanup = completed(verbatim.confirm())
        assertFalse(PresetEgress.CLOUD_KEYBOARD_TRANSLATION in store.read(ready).egress)
        assertTrue(PresetEgress.CLOUD_SELECTION_TRANSLATION in store.read(ready).egress)
        val restorePlan = change(restoreCleanup.preview())
        assertTrue(PresetEgress.CLOUD_CLEANUP_TEXT in restorePlan.addedEgress)
        assertEquals(PresetResult.ConfirmationRequired, restorePlan.confirm())
        completed(restorePlan.confirm(allowDisclosure = true))
        completed(change(original.preview()).confirm())
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun `restore rejects a legacy local cleanup preimage that lacks consent`() {
        prefs.edit().putBoolean("use_post_processing", true).apply()
        val restore = completed(change(store.previewApply(bestRaw, ready)).confirm(allowDisclosure = true))
        assertEquals(
            PresetPreview.Blocked(setOf(PresetReason.RESTORE_WOULD_ENABLE_UNCONSENTED_CLEANUP)),
            restore.preview(),
        )
        assertFalse(prefs.contains(KeyboardTranslationReadiness.KEY_CONSENT))
        assertFalse(prefs.getBoolean("use_local", true))
    }

    @Test fun `cloud audio fallback and translation stay visible with Verbatim`() {
        prefs.edit().putBoolean("allow_cloud_fallback", true).apply()
        assertEquals(setOf(PresetEgress.CLOUD_FALLBACK_AUDIO), store.read(ready).egress)
        val plan = change(store.previewApply(bestRaw, ready))
        assertEquals(
            setOf(PresetEgress.CLOUD_BATCH_AUDIO, PresetEgress.CLOUD_SELECTION_TRANSLATION),
            plan.addedEgress,
        )
        assertEquals(setOf(PresetEgress.CLOUD_FALLBACK_AUDIO), plan.removedEgress)
        val restore = completed(plan.confirm(allowDisclosure = true))
        assertTrue(prefs.getBoolean("allow_cloud_fallback", false))
        assertEquals(PresetResult.ConfirmationRequired, change(restore.preview()).confirm())
    }

    @Test fun `explicit Verbatim discloses audio and selected text independently of dictated translation`() {
        val plan = change(store.previewApply(bestRaw, ready))
        val restore = completed(plan.confirm(allowDisclosure = true))
        assertEquals(PostProcessor.VERBATIM_STYLE_KEY, prefs.getString("cleanup_style", null))
        val routes = store.read(ready).egress.map(DictationPresetCopy::egressLabel).toSet()
        assertTrue("Cloud batch audio transcription" in routes)
        assertTrue("Cloud selected-text translation" in routes)
        assertFalse(PresetEgress.CLOUD_KEYBOARD_TRANSLATION in store.read(ready).egress)
        assertTrue(DictationPresetCopy.presetDescription(bestRaw).contains("skips dictation translation"))
        completed(change(restore.preview()).confirm(allowDisclosure = true))
        assertTrue(prefs.all.isEmpty())
    }

    private fun restoreBackup(strings: Map<String, String>) {
        val xml = strings.entries.joinToString("", prefix = "<map>", postfix = "</map>") { (key, value) ->
            "<string name=\"$key\">${value.replace("&", "&amp;").replace("<", "&lt;")}</string>"
        }
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry(BackupManager.ENTRY_PREFS))
            zip.write(xml.toByteArray())
            zip.closeEntry()
        }
        BackupManager.restoreBackup(context, bytes.toByteArray().inputStream())
    }

    private fun <T> change(preview: PresetPreview<T>): PresetChange<T> =
        (preview as PresetPreview.Ready).change

    private fun <T> completed(result: PresetResult<T>): T = (result as PresetResult.Completed).value
}
