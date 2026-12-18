package com.trevornk.ramblr

import android.content.Context
import org.robolectric.RuntimeEnvironment
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CorrectionMemoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.noBackupFilesDir, CorrectionMemoryStore.FILE_NAME).delete()
    }

    @Test
    fun storesConfirmedPairsInNoBackupFilesDirOnly() {
        val store = CorrectionMemoryStore.forContext(context)
        val saved = store.confirm("hetzner", "Hetzner", targetPackage = "com.slack")
        assertTrue(saved is CorrectionSaveResult.Saved)

        val expectedFile = File(context.noBackupFilesDir, CorrectionMemoryStore.FILE_NAME)
        val regularFilesDirFile = File(context.filesDir, CorrectionMemoryStore.FILE_NAME)

        assertTrue("Expected file in noBackupFilesDir", expectedFile.exists())
        assertFalse("Must not write to regular filesDir", regularFilesDirFile.exists())

        // Verify stored JSON contains only the confirmed pair schema (no transcript/prompt fields).
        val lines = expectedFile.readLines().filter { it.isNotBlank() }
        assertEquals(1, lines.size)
        val json = JSONObject(lines.single())
        assertEquals(setOf("id", "heard", "intended", "targetPackage"), json.keys().asSequence().toSet())
        assertEquals("hetzner", json.getString("heard"))
        assertEquals("Hetzner", json.getString("intended"))
        assertEquals("com.slack", json.getString("targetPackage"))
    }

    @Test
    fun supportsConfirmEditDeleteAndReloadPersistence() {
        val backingFile = File(tempFolder.root, "corrections.jsonl")
        val store = CorrectionMemoryStore(backingFile)

        val first = store.confirm("open ai", "OpenAI") as CorrectionSaveResult.Saved
        val second = store.confirm("fast ai", "fast.ai", "com.slack") as CorrectionSaveResult.Saved

        assertEquals(2, store.all().size)

        // Edit in place preserves id and position.
        val edited = store.update(first.entry.id, "open ai", "OpenAI Inc", "com.github.android")
        assertTrue(edited is CorrectionSaveResult.Saved)
        assertEquals(first.entry.id, (edited as CorrectionSaveResult.Saved).entry.id)

        // Reload from a fresh store instance reading the same file.
        val reloaded = CorrectionMemoryStore(backingFile).all()
        assertEquals(2, reloaded.size)
        assertEquals(first.entry.id, reloaded[0].id)
        assertEquals("OpenAI Inc", reloaded[0].intended)
        assertEquals("com.github.android", reloaded[0].targetPackage)
        assertEquals(second.entry.id, reloaded[1].id)

        // Delete removes by id and persists.
        assertTrue(store.delete(first.entry.id))
        assertFalse(store.delete("nonexistent_id"))
        assertEquals(listOf(second.entry), CorrectionMemoryStore(backingFile).all())
    }

    @Test
    fun rejectsInvalidDuplicatesAndCapacityOverflowWithoutCorruptingStore() {
        val backingFile = File(tempFolder.root, "bounded.jsonl")
        val store = CorrectionMemoryStore(backingFile, maxEntries = 2)

        assertTrue(store.confirm("hetzner", "Hetzner") is CorrectionSaveResult.Saved)
        assertEquals(
            CorrectionSaveResult.Rejected(CorrectionValidationError.DUPLICATE_MAPPING),
            store.confirm("HETZNER", "Hetzner Cloud"),
        )
        assertEquals(
            CorrectionSaveResult.Rejected(CorrectionValidationError.HEARD_INVALID_CHARS),
            store.confirm("raw\ntranscript", "Fixed"),
        )
        assertEquals(
            CorrectionSaveResult.Rejected(CorrectionValidationError.INVALID_TARGET_PACKAGE),
            store.confirm("codex", "Codex", "bad package"),
        )
        assertTrue(store.confirm("codex", "Codex") is CorrectionSaveResult.Saved)
        assertEquals(
            CorrectionSaveResult.Rejected(CorrectionValidationError.CAPACITY_REACHED),
            store.confirm("nb dev", "nbdev"),
        )

        assertEquals(2, store.all().size)
    }

    @Test
    fun refusesToOverwriteCorruptOrOversizedSnapshots() {
        val file = tempFolder.newFile()
        val store = CorrectionMemoryStore(file)
        for (contents in listOf("broken JSON", "x".repeat(512 * 1024 + 1))) {
            file.writeText(contents)
            assertThrows(IOException::class.java) { store.all() }
            assertThrows(IOException::class.java) { store.confirm("heard", "Intended") }
            assertEquals(contents, file.readText())
        }
    }

    @Test
    fun reportsAnUnwritableDestinationWithoutChangingIt() {
        val parent = tempFolder.newFile()
        parent.writeText("preserve me")
        val store = CorrectionMemoryStore(File(parent, "corrections.jsonl"))
        assertThrows(IOException::class.java) { store.confirm("heard", "Intended") }
        assertEquals("preserve me", parent.readText())
    }

    @Test
    fun concurrentInstancesPreserveAllConfirmedRules() {
        val file = File(tempFolder.root, "concurrent.jsonl")
        val executor = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val saves = (1..20).map { index ->
                executor.submit<CorrectionSaveResult> {
                    CorrectionMemoryStore(file).confirm("phrase $index", "Phrase $index")
                }
            }
            assertTrue(saves.all { it.get() is CorrectionSaveResult.Saved })
            assertEquals(20, CorrectionMemoryStore(file).all().size)
        } finally {
            executor.shutdownNow()
        }
    }
}
