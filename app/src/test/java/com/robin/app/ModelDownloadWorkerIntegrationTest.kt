package com.robin.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.workDataOf
import androidx.work.testing.TestListenableWorkerBuilder
import com.robin.app.speech.DownloadStatus
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.ModelDownloadWorker
import com.robin.app.speech.ModelState
import com.robin.app.speech.SpeechModel
import com.robin.app.speech.SttStatus
import com.robin.app.ui.screens.formatSttStatusLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ModelDownloadWorkerIntegrationTest {

    @get:Rule
    val testTimeout = MainThreadTimeoutRule(60, TimeUnit.SECONDS)

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private val modelId = "vosk_es"
    private lateinit var destDir: File
    private lateinit var partFile: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        destDir = ModelDownloadManager.getModelDirectory(context, modelId)
        destDir.deleteRecursively()
        partFile = File(destDir, "$modelId.download.part")

        server = MockWebServer()
        server.start()

        ModelDownloadWorker.httpClientOverride = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        ModelDownloadWorker.storageCheckOverride = { _, _ -> true }
        ModelDownloadWorker.lastRetryReason = null
    }

    @After
    fun tearDown() {
        ModelDownloadWorker.catalogOverride = null
        ModelDownloadWorker.httpClientOverride = null
        ModelDownloadWorker.storageCheckOverride = null
        ModelDownloadWorker.lastRetryReason = null
        ModelDownloadManager.workEnqueuerOverride = null
        destDir.deleteRecursively()
        try {
            server.shutdown()
        } catch (_: Exception) {
        }
    }

    private fun buildValidVoskZip(): Pair<ByteArray, String> {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(BufferedOutputStream(baos)).use { zos ->
            val root = "vosk-model-small-es-0.42"
            zos.putNextEntry(ZipEntry("$root/"))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("$root/am/final.mdl"))
            val randomPayload = ByteArray(16_384)
            java.util.Random(42L).nextBytes(randomPayload)
            zos.write(randomPayload)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("$root/conf/model.conf"))
            zos.write("--sample-rate=16000\n".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val bytes = baos.toByteArray()
        val tmp = File(context.cacheDir, "fixture_${UUID.randomUUID()}.zip").apply { writeBytes(bytes) }
        val sha = try {
            ModelDownloadWorker.calculateSha256(tmp)
        } finally {
            tmp.delete()
        }
        return bytes to sha
    }

    private fun registerModel(
        bytes: ByteArray,
        sha256: String,
        path: String = "/model.zip",
        targetServer: MockWebServer = server
    ): SpeechModel {
        val model = SpeechModel(
            id = modelId,
            name = "Vosk Test",
            category = "STT",
            url = targetServer.url(path).toString(),
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256,
            type = "zip",
            description = "integration test"
        )
        ModelDownloadWorker.catalogOverride = listOf(model)
        return model
    }

    private fun newHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private fun formatDiagnostics(targetPartFile: File, requests: List<String>): String {
        val partLen = if (targetPartFile.exists()) targetPartFile.length() else -1L
        return "retryReason=${ModelDownloadWorker.lastRetryReason}, requests=$requests, partBytes=$partLen (exists=${targetPartFile.exists()})"
    }

    private fun buildWorker(): ModelDownloadWorker {
        return TestListenableWorkerBuilder.from(context, ModelDownloadWorker::class.java)
            .setInputData(workDataOf(ModelDownloadWorker.KEY_MODEL_ID to modelId))
            .build()
    }

    @Test
    fun completeDownloadAndInstallViaRealWorker() = runBlocking {
        val (zipBytes, sha) = buildValidVoskZip()
        registerModel(zipBytes, sha)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", zipBytes.size)
                .setBody(Buffer().write(zipBytes))
        )

        val result = buildWorker().doWork()

        assertTrue("Expected Result.success(), got $result", result is Result.Success)
        assertTrue(ModelDownloadManager.isModelDownloaded(context, modelId))
        assertTrue(File(destDir, "vosk-model-small-es-0.42/am/final.mdl").exists())
        assertTrue(File(destDir, "vosk-model-small-es-0.42/conf/model.conf").exists())
        assertFalse(".part must be deleted after commit", partFile.exists())
        assertFalse("retry sidecar must be cleared after install", ModelDownloadWorker.retryStateFile(destDir, modelId).exists())
    }

    @Test
    fun midDownloadSocketCutResumesWithHttpRangeUntilInstalled() = runBlocking {
        val (zipBytes, sha) = buildValidVoskZip()
        val splitIndex = zipBytes.size / 2
        val firstHalf = zipBytes.copyOfRange(0, splitIndex)
        val receivedRequests = CopyOnWriteArrayList<String>()
        val cutSent = AtomicBoolean(false)

        val localServer = MockWebServer()
        localServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val rangeHeader = request.getHeader("Range")
                receivedRequests.add("${request.method} ${request.path} Range=${rangeHeader ?: "<none>"}")

                if (rangeHeader == null) {
                    return if (cutSent.compareAndSet(false, true)) {
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Length", zipBytes.size)
                            .setHeader("Connection", "close")
                            .setBody(Buffer().write(firstHalf))
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    } else {
                        MockResponse().setResponseCode(400).setBody("Unexpected duplicate request without Range")
                    }
                }

                val match = Regex("^bytes=(\\d+)-$").matchEntire(rangeHeader.trim())
                val startByte = match?.groupValues?.get(1)?.toIntOrNull()
                if (startByte == null || startByte <= 0 || startByte >= zipBytes.size) {
                    return MockResponse().setResponseCode(416)
                }

                val remaining = zipBytes.copyOfRange(startByte, zipBytes.size)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $startByte-${zipBytes.size - 1}/${zipBytes.size}")
                    .setHeader("Content-Length", remaining.size)
                    .setHeader("Connection", "close")
                    .setBody(Buffer().write(remaining))
            }
        }
        localServer.start()

        val previousClient = ModelDownloadWorker.httpClientOverride
        try {
            registerModel(zipBytes, sha, targetServer = localServer)

            // First attempt cuts mid-body -> Result.retry() preserving .part
            ModelDownloadWorker.lastRetryReason = null
            val firstClient = newHttpClient()
            ModelDownloadWorker.httpClientOverride = firstClient
            val firstResult = try {
                buildWorker().doWork()
            } finally {
                firstClient.dispatcher.executorService.shutdown()
                firstClient.connectionPool.evictAll()
            }
            assertTrue(
                "Expected Result.retry() after socket cut, got $firstResult; ${formatDiagnostics(partFile, receivedRequests)}",
                firstResult is Result.Retry
            )
            assertTrue(
                "Partial .part must be preserved; ${formatDiagnostics(partFile, receivedRequests)}",
                partFile.exists()
            )
            assertTrue(
                "Partial .part must contain downloaded bytes; ${formatDiagnostics(partFile, receivedRequests)}",
                partFile.length() > 0L && partFile.length() < zipBytes.size
            )
            assertFalse(ModelDownloadManager.isModelDownloaded(context, modelId))

            val savedBytes = partFile.length().toInt()

            // Second attempt uses a fresh client and resumes with Range -> installs completely
            ModelDownloadWorker.lastRetryReason = null
            val secondClient = newHttpClient()
            ModelDownloadWorker.httpClientOverride = secondClient
            val secondResult = try {
                buildWorker().doWork()
            } finally {
                secondClient.dispatcher.executorService.shutdown()
                secondClient.connectionPool.evictAll()
            }
            assertTrue(
                "Expected Result.success() after resume, got $secondResult; ${formatDiagnostics(partFile, receivedRequests)}",
                secondResult is Result.Success
            )

            assertEquals(
                "Expected exactly 2 HTTP requests; ${formatDiagnostics(partFile, receivedRequests)}",
                2,
                receivedRequests.size
            )
            assertTrue(
                "First request must have no Range header; ${formatDiagnostics(partFile, receivedRequests)}",
                receivedRequests[0].endsWith("Range=<none>")
            )
            assertTrue(
                "Second request must send Range=bytes=$savedBytes-; ${formatDiagnostics(partFile, receivedRequests)}",
                receivedRequests[1].endsWith("Range=bytes=$savedBytes-")
            )

            assertTrue(ModelDownloadManager.isModelDownloaded(context, modelId))
            assertFalse(partFile.exists())
            assertFalse(ModelDownloadWorker.retryStateFile(destDir, modelId).exists())
        } finally {
            ModelDownloadWorker.httpClientOverride = previousClient
            try {
                localServer.shutdown()
            } catch (_: Exception) {
            }
        }
    }

    @Test
    fun http503ReturnsRetryThenSucceedsOn200() = runBlocking {
        val (zipBytes, sha) = buildValidVoskZip()
        registerModel(zipBytes, sha)

        server.enqueue(MockResponse().setResponseCode(503))
        val retryResult = buildWorker().doWork()
        assertTrue("HTTP 503 must return Result.retry(), got $retryResult", retryResult is Result.Retry)
        assertFalse(ModelDownloadManager.isModelDownloaded(context, modelId))

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", zipBytes.size)
                .setBody(Buffer().write(zipBytes))
        )
        val okResult = buildWorker().doWork()
        assertTrue("Second attempt after 503 must succeed, got $okResult", okResult is Result.Success)
        assertTrue(ModelDownloadManager.isModelDownloaded(context, modelId))
        assertFalse(partFile.exists())
    }

    @Test
    fun http404IsDefinitiveFailure() = runBlocking {
        val (zipBytes, sha) = buildValidVoskZip()
        registerModel(zipBytes, sha)

        server.enqueue(MockResponse().setResponseCode(404))
        val result = buildWorker().doWork()

        assertTrue("HTTP 404 must return Result.failure(), got $result", result is Result.Failure)
        val err = (result as Result.Failure).outputData.getString(ModelDownloadWorker.KEY_ERROR).orEmpty()
        assertTrue("Error message should mention 404: $err", err.contains("404"))
        assertFalse(ModelDownloadManager.isModelDownloaded(context, modelId))
        assertFalse(ModelDownloadWorker.retryStateFile(destDir, modelId).exists())
    }

    @Test
    fun serverIgnoringRangeWith200RestartsCleanlyWithoutCorruption() = runBlocking {
        val (zipBytes, sha) = buildValidVoskZip()
        registerModel(zipBytes, sha)

        // Seed corrupt partial .part strictly smaller than total archive size
        val partialLen = zipBytes.size / 3
        destDir.mkdirs()
        partFile.writeBytes(ByteArray(partialLen) { 0x5A.toByte() })

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", zipBytes.size)
                .setBody(Buffer().write(zipBytes))
        )

        val result = buildWorker().doWork()
        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("bytes=$partialLen-", req?.getHeader("Range"))
        assertTrue("Worker must restart cleanly on HTTP 200 to Range request, got $result", result is Result.Success)
        assertTrue(ModelDownloadManager.isModelDownloaded(context, modelId))
        assertFalse(partFile.exists())
    }

    @Test
    fun http416ResetsPartAndRestartsCleanlyFromZero() = runBlocking {
        val (zipBytes, sha) = buildValidVoskZip()
        registerModel(zipBytes, sha)

        // Seed invalid partial .part strictly smaller than total archive size causing server to answer 416
        val partialLen = zipBytes.size / 2
        destDir.mkdirs()
        partFile.writeBytes(ByteArray(partialLen) { 0x22.toByte() })

        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", zipBytes.size)
                .setBody(Buffer().write(zipBytes))
        )

        val result = buildWorker().doWork()
        val req1 = server.takeRequest(5, TimeUnit.SECONDS)
        val req2 = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("bytes=$partialLen-", req1?.getHeader("Range"))
        assertEquals("Second request after 416 must omit Range", null, req2?.getHeader("Range"))
        assertTrue("Expected clean recovery after 416, got $result", result is Result.Success)
        assertTrue(ModelDownloadManager.isModelDownloaded(context, modelId))
        assertFalse(partFile.exists())
    }

    @Test
    fun wrongSha256IsDefinitiveFailureAndDeletesPart() = runBlocking {
        val (zipBytes, _) = buildValidVoskZip()
        val wrongSha = "0".repeat(64)
        registerModel(zipBytes, wrongSha)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", zipBytes.size)
                .setBody(Buffer().write(zipBytes))
        )

        val result = buildWorker().doWork()
        assertTrue("Wrong SHA-256 must return Result.failure(), got $result", result is Result.Failure)
        val err = (result as Result.Failure).outputData.getString(ModelDownloadWorker.KEY_ERROR).orEmpty()
        assertTrue("Error should mention SHA-256: $err", err.contains("SHA-256"))
        assertFalse(".part must be deleted on SHA mismatch", partFile.exists())
        assertFalse(ModelDownloadManager.isModelDownloaded(context, modelId))
    }

    @Test
    fun twoConcurrentRealWorkersInstallOnlyOnceWithoutDeadlock() = runBlocking {
        val (zipBytes, sha) = buildValidVoskZip()
        registerModel(zipBytes, sha)

        val httpCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                httpCalls.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", zipBytes.size)
                    .setBody(Buffer().write(zipBytes))
                    .setBodyDelay(150, TimeUnit.MILLISECONDS)
            }
        }

        withTimeout(15_000L) {
            val worker1 = async(Dispatchers.IO) { buildWorker().doWork() }
            val worker2 = async(Dispatchers.IO) { buildWorker().doWork() }

            val r1 = worker1.await()
            val r2 = worker2.await()
            assertTrue("First worker must succeed, got $r1", r1 is Result.Success)
            assertTrue("Second worker must succeed without re-downloading, got $r2", r2 is Result.Success)
        }

        assertEquals("Only ONE HTTP download/installation must execute for the same model", 1, httpCalls.get())
        assertTrue(ModelDownloadManager.isModelDownloaded(context, modelId))
        assertFalse(partFile.exists())
    }

    @Test
    fun retryCapStopsAfterFiveConsecutiveNoProgressFailuresAndDiskErrorNeverRetries() = runBlocking {
        val (zipBytes, sha) = buildValidVoskZip()
        registerModel(zipBytes, sha)

        // 5 consecutive retries without progress -> Result.retry()
        repeat(ModelDownloadWorker.MAX_NO_PROGRESS_RETRIES) { attempt ->
            server.enqueue(MockResponse().setResponseCode(503))
            val res = buildWorker().doWork()
            assertTrue("Attempt ${attempt + 1} should return Result.retry(), got $res", res is Result.Retry)
        }

        // 6th consecutive failure without progress -> definitive Result.failure()
        server.enqueue(MockResponse().setResponseCode(503))
        val exhausted = buildWorker().doWork()
        assertTrue("Exhausting 5 no-progress retries must return Result.failure(), got $exhausted", exhausted is Result.Failure)
        assertFalse(ModelDownloadWorker.retryStateFile(destDir, modelId).exists())

        // Disk IOException must never be classified as retryable network IO
        val enospc = IOException("write failed: ENOSPC (No space left on device)")
        assertTrue(ModelDownloadWorker.isDiskIoException(enospc))
        assertFalse(ModelDownloadWorker.isNetworkIoException(enospc))

        // Low storage fails immediately without retry
        ModelDownloadWorker.storageCheckOverride = { _, _ -> false }
        val lowSpace = buildWorker().doWork()
        assertTrue("Low storage must fail definitively, got $lowSpace", lowSpace is Result.Failure)
    }

    @Test
    fun retryingStateLabelsAndLinearBackoffConfiguration() {
        assertEquals("Reintentando...", ModelDownloadManager.formatDownloadProgressLabel(ModelState(DownloadStatus.RETRYING), "es"))
        assertEquals("Retrying...", ModelDownloadManager.formatDownloadProgressLabel(ModelState(DownloadStatus.RETRYING), "en"))
        assertEquals("Reintentando...", formatSttStatusLabel(SttStatus.RETRYING, null, "es"))
        assertEquals("Retrying...", formatSttStatusLabel(SttStatus.RETRYING, null, "en"))
        assertTrue(ModelDownloadManager.isActiveDownloadOrInstall(ModelState(DownloadStatus.RETRYING)))

        val retryingWorkInfo = WorkInfo(
            id = UUID.randomUUID(),
            state = WorkInfo.State.ENQUEUED,
            tags = setOf("model_download_$modelId"),
            constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
            runAttemptCount = 1
        )
        val mapped = ModelDownloadManager.mapWorkInfoToModelState(context, modelId, retryingWorkInfo, wifiOnly = false)
        assertEquals(DownloadStatus.RETRYING, mapped.status)

        var capturedBackoffPolicy: BackoffPolicy? = null
        var capturedBackoffDelay = -1L
        ModelDownloadManager.workEnqueuerOverride = { _, _, req ->
            capturedBackoffPolicy = req.workSpec.backoffPolicy
            capturedBackoffDelay = req.workSpec.backoffDelayDuration
        }
        ModelDownloadManager.downloadModel(context, modelId, wifiOnly = false)
        assertEquals(BackoffPolicy.LINEAR, capturedBackoffPolicy)
        assertEquals(10_000L, capturedBackoffDelay)
    }
}
