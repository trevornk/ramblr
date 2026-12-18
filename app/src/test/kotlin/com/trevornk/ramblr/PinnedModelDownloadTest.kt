package com.trevornk.ramblr

import android.app.Application
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.QueueDispatcher
import mockwebserver3.SocketEffect
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PinnedModelDownloadTest {
    private val server = MockWebServer()
    private val root = Files.createTempDirectory("pinned-model").toFile()
    private val staging = File(root, ".model-downloads/models/test-pin/members")
    private val previous = File(staging.parentFile, "previous")
    private val pinnedClient by lazy {
        // Validate real HTTPS pins before routing the test request to the local fixture.
        ModelDownloader.client.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build()
    }
    private val archivePartial = File(root, "cache/old.tar.bz2")
    private val encoder = ByteArray(60_000) { (it * 31).toByte() }
    private val tokens = ByteArray(120_000) { (it * 7 + 1).toByte() }
    private lateinit var model: Model
    private val installed get() = ModelDownloader.modelDirPath(root, model)

    @Before fun setUp() {
        server.dispatcher = QueueDispatcher().apply { setFailFast(true) }
        server.start()
        model = Model("Test", "test-pin", 1, "test", files = listOf(
            pin("encoder.int8.onnx", encoder), pin("tokens.txt", tokens),
        ))
    }

    @After fun tearDown() {
        server.close()
        root.deleteRecursively()
    }

    private fun pin(name: String, bytes: ByteArray): PinnedFile {
        val file = File(root, "hash-input").apply { writeBytes(bytes) }
        return PinnedFile(name, "https://fixture.invalid/$name", ModelDownloader.sha256(file), bytes.size.toLong())
    }

    private fun run(
        target: Model = model,
        available: Long = root.usableSpace,
        cancelled: () -> Boolean = { false },
        observe: (DownloadState) -> Unit = {},
    ): List<DownloadState> = buildList {
        ModelDownloader.runDownload(
            target, server.url("/old.tar.bz2").toString(), archivePartial, staging, installed, available, cancelled, pinnedClient = pinnedClient,
        ) { state ->
            if (state != DownloadState.Done) assertFalse(ModelDownloader.isInstalledDir(installed))
            add(state)
            observe(state)
        }
    }

    private fun enqueue(bytes: ByteArray) {
        server.enqueue(MockResponse.Builder().body(Buffer().write(bytes)).build())
    }

    private fun enqueueSuffix(bytes: ByteArray, offset: Int) {
        server.enqueue(MockResponse.Builder().code(206)
            .addHeader("Content-Range", "bytes $offset-${bytes.lastIndex}/${bytes.size}")
            .body(Buffer().write(bytes, offset, bytes.size - offset)).build())
    }

    private fun requests() = List(server.requestCount) {
        val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        request.url.encodedPath to request.headers["Range"]
    }

    private fun stage(name: String, bytes: ByteArray) {
        staging.mkdirs()
        File(staging, name).writeBytes(bytes)
    }

    private fun assertInstalled() {
        assertTrue(ModelDownloader.isInstalledDir(installed))
        assertEquals(setOf(".complete", "encoder.int8.onnx", "tokens.txt"), installed.list()!!.toSet())
        assertArrayEquals(encoder, File(installed, "encoder.int8.onnx").readBytes())
        assertArrayEquals(tokens, File(installed, "tokens.txt").readBytes())
        assertFalse(staging.exists())
    }

    private val List<DownloadState>.error get() = filterIsInstance<DownloadState.Error>().single().cause

    @Test fun `interrupted member resumes by range with verified companion and legacy partial retained`() {
        archivePartial.parentFile!!.mkdirs()
        archivePartial.writeText("old compressed bytes")
        enqueue(encoder)
        server.enqueue(MockResponse.Builder().body(Buffer().write(tokens, 0, 35_000))
            .setHeader("Content-Length", tokens.size).onResponseEnd(SocketEffect.CloseSocket()).build())
        assertTrue(run().error is IOException)
        val offset = File(staging, "tokens.txt").length().toInt()
        assertTrue(offset in 1 until tokens.size)
        assertArrayEquals(encoder, File(staging, "encoder.int8.onnx").readBytes())
        assertFalse(installed.exists())

        enqueueSuffix(tokens, offset)
        val states = run()
        assertEquals(states.toString(), DownloadState.Done, states.last())
        val progress = states.filterIsInstance<DownloadState.Downloading>().map { it.progress }
        assertEquals(encoder.size.toFloat() / (encoder.size + tokens.size), progress.first(), 0.0001f)
        assertTrue(progress.any { it == (encoder.size + offset).toFloat() / (encoder.size + tokens.size) })
        assertTrue(progress.zipWithNext().all { (before, after) -> before <= after })
        assertEquals(1f, progress.last(), 0f)
        assertEquals(DownloadState.Extracting, states[states.lastIndex - 1])
        assertInstalled()
        assertEquals("old compressed bytes", archivePartial.readText())
        assertEquals(listOf("/encoder.int8.onnx" to null, "/tokens.txt" to null, "/tokens.txt" to "bytes=$offset-"), requests())
        val logs = ShadowLog.getLogsForTag("ModelDownloader").map { it.msg }
        assertTrue(logs.any { it.startsWith("verified cached companion encoder.int8.onnx") })
        assertTrue(logs.any { it == "verified companion tokens.txt (${tokens.size} bytes, resumed at $offset)" })
    }

    @Test fun `wrong full sized cache is verified and fetched from scratch`() {
        stage("encoder.int8.onnx", ByteArray(encoder.size))
        stage("tokens.txt", tokens)
        stage(".complete", ByteArray(0)) // interrupted placement of an earlier set
        enqueue(encoder)
        assertEquals(DownloadState.Done, run().last())
        assertInstalled()
        assertEquals(listOf("/encoder.int8.onnx" to null), requests())
    }

    @Test fun `retry publishes marked staging after death before displacing legacy install`() {
        retryAfterInterruptedPlacement(displaced = false)
    }

    @Test fun `retry publishes marked staging after death with displaced legacy install`() {
        retryAfterInterruptedPlacement(displaced = true)
    }

    private fun retryAfterInterruptedPlacement(displaced: Boolean) {
        installed.mkdirs()
        val old = File(installed, "old.onnx").apply { writeText("legacy") }
        val backup = File(previous, old.name)
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens)
        val marker = ModelDownloader.completeMarker(staging)

        // An Error leaves the on-disk state at the crash point without ordinary exception rollback.
        val stopped = object : Error() {}
        assertSame(stopped, assertThrows(Error::class.java) {
            run(cancelled = {
                if (marker.isFile && previous.exists() == displaced) throw stopped
                false
            })
        })
        assertTrue(marker.isFile)
        assertEquals(displaced, previous.exists())
        assertEquals("legacy", (if (displaced) backup else old).readText())

        val states = run(available = 4096) {
            if (it != DownloadState.Done) {
                assertEquals("legacy", old.readText())
                assertFalse(previous.exists())
            }
        }
        assertEquals(states.toString(), DownloadState.Done, states.last())
        assertInstalled()
        assertFalse(previous.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun `symlink at staging marker path is rejected and preserved`() {
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens)
        val outside = File(root, "outside").apply { createNewFile() }.toPath()
        val marker = ModelDownloader.completeMarker(staging).toPath()
        Files.createSymbolicLink(marker, outside)

        assertTrue(run().error is IllegalStateException)
        assertEquals(outside, Files.readSymbolicLink(marker))
        assertTrue(Files.isRegularFile(outside))
        assertFalse(installed.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun `directory and nonempty file at staging marker path are rejected and preserved`() {
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens)
        val marker = ModelDownloader.completeMarker(staging)
        assertTrue(marker.mkdir())
        assertTrue(run().error is IllegalStateException)
        assertTrue(marker.isDirectory)

        assertTrue(marker.delete())
        marker.writeText("unexpected content")
        assertTrue(run().error is IllegalStateException)
        assertEquals("unexpected content", marker.readText())
        assertFalse(installed.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun `oversized staged companion is fetched from scratch`() {
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens + 1.toByte())
        enqueue(tokens)
        assertEquals(DownloadState.Done, run().last())
        assertInstalled()
        assertEquals(listOf("/tokens.txt" to null), requests())
    }

    @Test fun `unexpected staging entry fails closed and stays intact`() {
        stage("README.md", "unknown cache".toByteArray())
        assertTrue(run().error is IllegalStateException)
        assertEquals("unknown cache", File(staging, "README.md").readText())
        assertFalse(installed.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun `corrupted resumed member restarts cleanly once and installs`() {
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", ByteArray(1000))
        enqueueSuffix(tokens, 1000)
        enqueue(tokens)
        assertEquals(DownloadState.Done, run().last())
        assertInstalled()
        assertEquals(listOf("/tokens.txt" to "bytes=1000-", "/tokens.txt" to null), requests())
    }

    @Test fun `persistently corrupt body after clean retry is terminal`() {
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", ByteArray(1000))
        enqueueSuffix(tokens, 1000)
        enqueue(ByteArray(tokens.size))
        val error = run().error
        assertTrue(error is ChecksumMismatchException)
        assertFalse(ModelDownloadWorker.shouldRetry(error, 0))
        assertFalse(installed.exists())
        assertEquals(setOf("encoder.int8.onnx"), staging.list()!!.toSet())
        assertEquals(listOf("/tokens.txt" to "bytes=1000-", "/tokens.txt" to null), requests())
    }

    @Test fun `oversized chunked body is rejected and progress stays within pinned lengths`() {
        stage("encoder.int8.onnx", encoder)
        server.enqueue(MockResponse.Builder().chunkedBody(Buffer().write(tokens).writeByte(1), 8192).build())
        val states = run()
        assertTrue(states.error is ChecksumMismatchException)
        assertTrue(states.filterIsInstance<DownloadState.Downloading>().all { it.progress in 0f..1f })
        assertFalse(installed.exists())
        assertFalse(File(staging, "tokens.txt").exists())
        assertEquals(1, server.requestCount)
    }

    @Test fun `missing companion leaves incomplete legacy install intact and retry repairs it`() {
        installed.mkdirs()
        val legacy = File(installed, "README.md").apply { writeText("legacy") }
        enqueue(encoder)
        server.enqueue(MockResponse.Builder().code(404).build())
        assertTrue(run().error is IOException)
        assertEquals("legacy", legacy.readText())
        assertEquals(setOf("README.md"), installed.list()!!.toSet())
        assertEquals(setOf("encoder.int8.onnx"), staging.list()!!.toSet())

        enqueue(tokens)
        assertEquals(DownloadState.Done, run().last())
        assertInstalled()
        assertEquals(listOf("/encoder.int8.onnx" to null, "/tokens.txt" to null, "/tokens.txt" to null), requests())
    }

    @Test fun `cancellation between members retains verified data and starts no next request`() {
        enqueue(encoder)
        var stop = false
        val states = run(cancelled = { stop }) {
            if (it is DownloadState.Downloading && it.progress >= 1f / 3) stop = true
        }
        assertTrue(states.error is DownloadCancelledException)
        assertEquals(listOf("/encoder.int8.onnx" to null), requests())
        assertFalse(installed.exists())
        assertArrayEquals(encoder, File(staging, "encoder.int8.onnx").readBytes())
    }

    @Test fun `cancellation at commit leaves the staged set reusable and legacy directory intact`() {
        installed.mkdirs()
        val legacy = File(installed, "old.onnx").apply { writeText("legacy") }
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens)
        var stop = false
        val states = run(cancelled = { stop }) { if (it == DownloadState.Extracting) stop = true }
        assertTrue(states.error is DownloadCancelledException)
        assertEquals("legacy", legacy.readText())
        assertFalse(ModelDownloader.completeMarker(staging).exists())
        assertEquals(DownloadState.Done, run().last())
        assertInstalled()
        assertEquals(0, server.requestCount)
    }

    @Test fun `cancellation during placement restores the incomplete legacy directory`() {
        installed.mkdirs()
        val legacy = File(installed, "old.onnx").apply { writeText("legacy") }
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens)
        val states = run(cancelled = { !installed.exists() })
        assertTrue(states.error is DownloadCancelledException)
        assertEquals("legacy", legacy.readText())
        assertFalse(ModelDownloader.completeMarker(staging).exists())
        assertEquals(DownloadState.Done, run(available = 4096).last())
        assertInstalled()
        assertEquals(0, server.requestCount)
    }

    @Test fun `context entry point publishes under the archive directory and ignores compressed partial`() {
        val context = RuntimeEnvironment.getApplication()
        val directory = ModelDownloader.modelDir(context, model)
        val oldPartial = File(context.cacheDir, "${model.archive}.tar.bz2").apply { writeText("bz2 prefix") }
        enqueue(encoder)
        enqueue(tokens)
        val states = mutableListOf<DownloadState>()
        ModelDownloader.download(context, model, pinnedClient = pinnedClient, onState = states::add)
        assertEquals(states.toString(), DownloadState.Done, states.last())
        assertTrue(ModelDownloader.isInstalled(context, model))
        assertEquals(setOf(".complete", "encoder.int8.onnx", "tokens.txt"), directory.list()!!.toSet())
        assertEquals("bz2 prefix", oldPartial.readText())
        assertEquals(listOf("/encoder.int8.onnx" to null, "/tokens.txt" to null), requests())
    }

    @Test fun `removing a bad stage preserves another model and the legacy archive cache`() {
        val context = RuntimeEnvironment.getApplication()
        val workspaces = File(context.filesDir, ".model-downloads/models")
        val workspace = File(workspaces, model.archive)
        val other = File(workspaces, "other-model/members/tokens.txt").apply {
            parentFile!!.mkdirs()
            writeText("another model's partial")
        }
        val legacy = File(context.cacheDir, "${model.archive}.tar.bz2").apply { writeText("bz2 prefix") }
        workspace.mkdirs()
        Files.createSymbolicLink(File(workspace, "members").toPath(), other.parentFile!!.toPath())
        File(workspace, "previous/old.onnx").apply { parentFile!!.mkdirs(); writeText("old bytes") }

        val states = mutableListOf<DownloadState>()
        ModelDownloader.download(context, model, pinnedClient = pinnedClient, onState = states::add)
        assertTrue(states.error is IllegalStateException)
        assertTrue(ModelDownloader.hasCompanionStage(context, model))
        ModelDownloader.delete(context, model)

        assertFalse(workspace.exists())
        assertFalse(ModelDownloader.hasCompanionStage(context, model))
        assertEquals("another model's partial", other.readText())
        assertEquals("bz2 prefix", legacy.readText())
        enqueue(encoder)
        enqueue(tokens)
        ModelDownloader.download(context, model, pinnedClient = pinnedClient, onState = states::add)
        assertEquals(DownloadState.Done, states.last())
        assertTrue(ModelDownloader.isInstalled(context, model))
    }

    @Test fun `removal fences a worker at publication and a replacement waiting for access`() {
        val context = RuntimeEnvironment.getApplication()
        val access = ModelDownloadAccess()
        val atPublication = CountDownLatch(1)
        val letWorkerFinish = CountDownLatch(1)
        val reentered = CountDownLatch(1)
        val threads = Executors.newFixedThreadPool(2)
        enqueue(encoder)
        enqueue(tokens)
        try {
            val original = threads.submit<List<DownloadState>> {
                val cancelled = { access.isCancelled(null) }
                access.exclusive {
                    buildList {
                        ModelDownloader.download(context, model, cancelled,
                            publish = { rename ->
                                atPublication.countDown()
                                check(letWorkerFinish.await(5, TimeUnit.SECONDS))
                                access.publish(cancelled, rename)
                            },
                            pinnedClient = pinnedClient, onState = { add(it) },
                        )
                    }
                }
            }
            assertTrue(atPublication.await(5, TimeUnit.SECONDS))
            access.tryExclusive { fail("A second operation acquired the active worker's lifetime lock") }
            access.cancel {}
            val replacement = threads.submit<Pair<String?, Boolean>> {
                var generation: String? = null
                access.enqueue { generation = it }
                reentered.countDown()
                access.exclusive { generation to access.isCancelled(generation) }
            }
            assertTrue(reentered.await(5, TimeUnit.SECONDS))
            assertTrue(access.beginRemoval())
            access.enqueue { fail("Enqueued new work before removal completed") }
            letWorkerFinish.countDown()

            assertTrue(original.get(5, TimeUnit.SECONDS).error is DownloadCancelledException)
            val (replacementGeneration, replacementCancelled) = replacement.get(5, TimeUnit.SECONDS)
            assertNotNull(replacementGeneration)
            assertTrue(replacementCancelled)
            assertFalse(ModelDownloader.isInstalled(context, model))
            assertTrue(ModelDownloader.hasCompanionStage(context, model))
            access.exclusive { ModelDownloader.delete(context, model) }
            access.endRemoval()
            assertFalse(ModelDownloader.hasCompanionStage(context, model))
            assertTrue(access.isCancelled(null))
            assertTrue(access.isCancelled(replacementGeneration))
            access.enqueue { assertFalse(access.isCancelled(it)) }
        } finally {
            letWorkerFinish.countDown()
            threads.shutdownNow()
        }
    }

    @Test fun `startup restores a displaced legacy install and prunes only obsolete companion work`() {
        val catalogModel = MODEL_CATALOG.first { it.files != null }
        val workspaces = File(root, ".model-downloads/models")
        val workspace = File(workspaces, catalogModel.archive)
        val previous = File(workspace, "previous").apply { mkdirs() }
        File(previous, "old.onnx").writeText("legacy")
        val stagedMember = File(workspace, "members/tokens.txt").apply {
            parentFile!!.mkdirs()
            writeText("partial")
        }
        val orphaned = File(workspaces, "removed-model/members").apply { mkdirs() }
        val target = ModelDownloader.modelDirPath(root, catalogModel)

        ModelDownloader.pruneOrphanedModelDirs(root)
        assertEquals("legacy", File(target, "old.onnx").readText())
        assertFalse(ModelDownloader.isInstalledDir(target))
        assertEquals("partial", stagedMember.readText())
        assertFalse(previous.exists())
        assertFalse(orphaned.parentFile!!.exists())

        // A process that stopped after publishing can leave the backup behind.
        ModelDownloader.completeMarker(target).createNewFile()
        File(previous, "backup.onnx").apply { parentFile!!.mkdirs(); writeText("obsolete") }
        ModelDownloader.pruneOrphanedModelDirs(root)
        assertEquals("legacy", File(target, "old.onnx").readText())
        assertTrue(ModelDownloader.isInstalledDir(target))
        assertFalse(workspace.exists())
    }

    @Test fun `full response that ignores range and fails verification is terminal`() {
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens.copyOf(1000))
        enqueue(ByteArray(tokens.size))
        assertTrue(run().error is ChecksumMismatchException)
        assertFalse(installed.exists())
        assertEquals(listOf("/tokens.txt" to "bytes=1000-"), requests())
    }

    @Test fun `wrong Content-Range restarts cleanly without appending its bytes`() {
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens.copyOf(1000))
        enqueueSuffix(tokens, 2000)
        enqueue(tokens)
        assertEquals(DownloadState.Done, run().last())
        assertInstalled()
        assertEquals(listOf("/tokens.txt" to "bytes=1000-", "/tokens.txt" to null), requests())
    }

    @Test fun `unsafe placement leaves staging reusable with no marker`() {
        installed.parentFile!!.mkdirs()
        installed.writeText("obstruction")
        enqueue(encoder)
        enqueue(tokens)
        assertTrue(run().error is ModelInstallException)
        assertEquals("obstruction", installed.readText())
        assertFalse(ModelDownloader.completeMarker(staging).exists())

        assertTrue(installed.delete())
        assertEquals(DownloadState.Done, run().last())
        assertInstalled()
        assertEquals(2, server.requestCount)
    }

    @Test fun `invalid pins fail before network or creating staging`() {
        val first = model.files!!.first()
        val invalid = listOf(
            model.copy(files = emptyList()),
            model.copy(archive = "../outside"),
            model.copy(sha256 = first.sha256),
            model.copy(sourceUrl = first.url),
            model.copy(fileName = first.path),
            model.copy(isLocalCleanup = true),
            model.copy(files = listOf(first, first)),
            model.copy(files = listOf(first, pin(first.path.uppercase(), encoder))),
            model.copy(files = listOf(first.copy(path = ".complete"))),
            model.copy(files = listOf(first.copy(path = "../encoder.int8.onnx"))),
            model.copy(files = listOf(first.copy(path = "x\\encoder.int8.onnx"))),
            model.copy(files = listOf(first.copy(url = "ftp://invalid/encoder.int8.onnx"))),
            model.copy(files = listOf(first.copy(url = "https://fixture.invalid/different.onnx"))),
            model.copy(files = listOf(first.copy(url = server.url("/${first.path}").toString()))),
            model.copy(files = listOf(first.copy(sha256 = "1234"))),
            model.copy(files = listOf(first.copy(size = 0))),
        )
        invalid.forEach { assertTrue(it.toString(), run(target = it).error is IllegalStateException) }
        assertFalse(staging.exists())
        assertFalse(installed.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun `headroom uses exact pinned bytes and credits cached members without a second set`() {
        val total = (encoder.size + tokens.size).toLong()
        val required = total + total / 5
        assertTrue(run(available = required - 1).error is NotEnoughSpaceException)
        stage("encoder.int8.onnx", encoder)
        stage("tokens.txt", tokens.copyOf(1000))
        enqueueSuffix(tokens, 1000)
        val remaining = tokens.size.toLong() - 1000
        assertEquals(DownloadState.Done, run(available = remaining + remaining / 5).last())
        assertInstalled()
        assertEquals(listOf("/tokens.txt" to "bytes=1000-"), requests())
    }
}
