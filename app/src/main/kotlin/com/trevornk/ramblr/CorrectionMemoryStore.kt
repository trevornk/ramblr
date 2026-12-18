package com.trevornk.ramblr

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

internal sealed interface CorrectionSaveResult {
    data class Saved(val entry: CorrectionMapping) : CorrectionSaveResult
    data class Rejected(val error: CorrectionValidationError) : CorrectionSaveResult
}

/** A local snapshot of explicitly confirmed phrases. Corrupt snapshots reject reads and writes. */
internal class CorrectionMemoryStore(
    file: File,
    private val maxEntries: Int = CorrectionMappingValidation.MAX_ENTRIES,
) : CorrectionTransactionStore {
    private val path = file.absoluteFile.toPath()

    init {
        require(maxEntries in 1..CorrectionMappingValidation.MAX_ENTRIES)
    }

    fun all(): List<CorrectionMapping> = synchronized(lock) { read() }

    override fun <T> withLock(block: (CorrectionStoreSession) -> T): T = synchronized(lock) {
        block(
            object : CorrectionStoreSession {
                override val maxEntries = this@CorrectionMemoryStore.maxEntries
                override val maxBytes = MAX_BYTES
                override fun readAll() = read()
                override fun prepareReplacement(entries: List<CorrectionMapping>): () -> Unit {
                    val validated = ArrayList<CorrectionMapping>(entries.size)
                    val ids = HashSet<String>(entries.size)
                    for (entry in entries) {
                        val check = CorrectionMappingValidation.validate(
                            entry.heard, entry.intended, entry.targetPackage, validated, maxEntries = maxEntries,
                        )
                        if (entry.id.length != 36 || !ids.add(entry.id) ||
                            check !is CorrectionValidationResult.Valid ||
                            check.heard != entry.heard || check.intended != entry.intended ||
                            check.targetPackage != entry.targetPackage
                        ) {
                            throw IOException("Invalid correction snapshot")
                        }
                        validated += entry
                    }
                    val bytes = serialize(validated)
                    return { writeBytes(bytes) }
                }
            },
        )
    }

    fun confirm(heard: String, intended: String, targetPackage: String? = null): CorrectionSaveResult =
        save(null, heard, intended, targetPackage)

    fun update(id: String, heard: String, intended: String, targetPackage: String? = null): CorrectionSaveResult =
        save(id, heard, intended, targetPackage)

    fun delete(id: String): Boolean = synchronized(lock) {
        val existing = read()
        val remaining = existing.filterNot { it.id == id }
        if (remaining.size == existing.size) return@synchronized false
        write(remaining)
        true
    }

    private fun save(id: String?, heard: String, intended: String, targetPackage: String?): CorrectionSaveResult =
        synchronized(lock) {
            val existing = read()
            if (id != null && existing.none { it.id == id }) {
                return@synchronized CorrectionSaveResult.Rejected(CorrectionValidationError.NOT_FOUND)
            }
            when (val check = CorrectionMappingValidation.validate(heard, intended, targetPackage, existing, id, maxEntries)) {
                is CorrectionValidationResult.Invalid -> CorrectionSaveResult.Rejected(check.error)
                is CorrectionValidationResult.Valid -> {
                    val entry = CorrectionMapping(id ?: UUID.randomUUID().toString(), check.heard, check.intended, check.targetPackage)
                    write(if (id == null) existing + entry else existing.map { if (it.id == id) entry else it })
                    CorrectionSaveResult.Saved(entry)
                }
            }
        }

    private fun read(): List<CorrectionMapping> {
        val bytes = try {
            Files.newByteChannel(path).use { channel ->
                val size = channel.size()
                if (size > MAX_BYTES) throw IOException("Correction snapshot exceeds size limit")
                val snapshot = ByteArray(size.toInt())
                val stream = DataInputStream(Channels.newInputStream(channel))
                stream.readFully(snapshot)
                if (stream.read() != -1) throw IOException("Correction snapshot changed during read")
                snapshot
            }
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        val entries = mutableListOf<CorrectionMapping>()
        val ids = mutableSetOf<String>()
        try {
            for (line in text.lineSequence().filter(String::isNotEmpty)) {
                val tokenizer = JSONTokener(line)
                val json = tokenizer.nextValue() as? JSONObject ?: throw JSONException("Invalid rule object")
                if (tokenizer.more() || json.length() != 4) throw JSONException("Invalid rule schema")
                val id = json.get("id") as? String ?: throw JSONException("Invalid identifier")
                val heard = json.get("heard") as? String ?: throw JSONException("Invalid heard phrase")
                val intended = json.get("intended") as? String ?: throw JSONException("Invalid intended phrase")
                val scope = when (val value = json.get("targetPackage")) {
                    is String -> value
                    JSONObject.NULL -> null
                    else -> throw JSONException("Invalid package")
                }
                val validated = CorrectionMappingValidation.validate(heard, intended, scope, entries, maxEntries = maxEntries)
                if (id.length != 36 || !ids.add(id) || validated !is CorrectionValidationResult.Valid) {
                    throw JSONException("Invalid correction")
                }
                entries += CorrectionMapping(id, validated.heard, validated.intended, validated.targetPackage)
            }
        } catch (_: JSONException) {
            throw IOException("Invalid correction snapshot")
        }
        return entries
    }

    private fun write(entries: List<CorrectionMapping>) = writeBytes(serialize(entries))

    private fun serialize(entries: List<CorrectionMapping>): ByteArray {
        val bytes = entries.joinToString("\n") { entry ->
            JSONObject().put("id", entry.id).put("heard", entry.heard).put("intended", entry.intended)
                .put("targetPackage", entry.targetPackage ?: JSONObject.NULL).toString()
        }.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) throw IOException("Correction snapshot exceeds size limit")
        return bytes
    }

    private fun writeBytes(bytes: ByteArray) {
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, ".corrections-", ".tmp")
        try {
            temporary.toFile().outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    companion object {
        const val FILE_NAME = "confirmed_corrections.jsonl"
        private const val MAX_BYTES = 512 * 1024
        private val lock = Any()

        fun forContext(context: Context) = CorrectionMemoryStore(File(context.noBackupFilesDir, FILE_NAME))
    }
}
