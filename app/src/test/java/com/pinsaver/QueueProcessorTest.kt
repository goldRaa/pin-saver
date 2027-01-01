package com.pinsaver

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class QueueProcessorTest {

    private val config = DownloadConfig(
        quality = Quality.BEST,
        mode = SaveMode.VIDEO_WITH_AUDIO,
        wifiOnly = false,
        folderUri = null,
        folderName = null,
    )

    private fun pin(n: Int) = "https://www.pinterest.com/pin/$n/"

    @Test
    fun `runs jobs fifo and continues after a failing job`() = runTest {
        val registry = JobRegistry()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val order = mutableListOf<String>()
        registry.add("a", pin(1), config)
        registry.add("b", pin(2), config)
        registry.add("c", pin(3), config)

        backgroundScope.launch {
            processQueue(
                registry,
                wake,
                runJob = { job ->
                    order += job.jobId
                    if (job.jobId == "b") throw IllegalStateException("network down")
                },
            )
        }
        wake.trySend(Unit)
        runCurrent()

        assertEquals(listOf("a", "b", "c"), order)
        assertEquals(0, registry.pendingCount())
        assertEquals("черга порожня — наступне завдання стартує лише після сигналу", null, registry.takeNext())
    }

    @Test
    fun `cancelling a running job unblocks the next queued job`() = runTest {
        val registry = JobRegistry()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val order = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        registry.add("a", pin(1), config)
        registry.add("b", pin(2), config)

        backgroundScope.launch {
            processQueue(
                registry,
                wake,
                runJob = { job ->
                    order += job.jobId
                    if (job.jobId == "a") {
                        firstStarted.complete(Unit)
                        awaitCancellation()
                    }
                },
            )
        }
        wake.trySend(Unit)
        runCurrent()
        assertTrue(firstStarted.isCompleted)
        assertEquals(listOf("a"), order)
        assertEquals("b", registry.state("b")?.let { if (it == JobRegistry.State.QUEUED) "b" else null })

        assertTrue(registry.cancel("a"))
        runCurrent()

        assertEquals(listOf("a", "b"), order)
        assertEquals(0, registry.pendingCount())
    }

    @Test
    fun `cancelled queued job never starts and others proceed`() = runTest {
        val registry = JobRegistry()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val order = mutableListOf<String>()
        registry.add("a", pin(1), config)
        registry.add("b", pin(2), config)
        registry.add("c", pin(3), config)
        assertTrue(registry.cancel("b"))

        backgroundScope.launch {
            processQueue(registry, wake, runJob = { job -> order += job.jobId })
        }
        wake.trySend(Unit)
        runCurrent()

        assertEquals(listOf("a", "c"), order)
    }

    @Test
    fun `idle callback fires when queue empties and new job wakes worker`() = runTest {
        val registry = JobRegistry()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val idle = AtomicInteger(0)
        val ran = mutableListOf<String>()

        backgroundScope.launch {
            processQueue(
                registry = registry,
                wakeUps = wake,
                runJob = { ran += it.jobId },
                onIdle = { idle.incrementAndGet() },
            )
        }
        wake.trySend(Unit)
        runCurrent()
        assertEquals(0, ran.size)
        assertEquals("порожній wake-up не викликає onIdle", 0, idle.get())

        registry.add("late", pin(9), config)
        wake.trySend(Unit)
        runCurrent()
        assertEquals(listOf("late"), ran)
        assertEquals(1, idle.get())

        // Повторний порожній wake-up не дублює onIdle.
        wake.trySend(Unit)
        runCurrent()
        assertEquals(1, idle.get())
    }

    @Test
    fun `duplicate pin arriving while first job runs is not executed`() = runTest {
        val registry = JobRegistry()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val ran = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        registry.add("first", pin(5), config)

        backgroundScope.launch {
            processQueue(
                registry,
                wake,
                runJob = { job ->
                    ran += job.jobId
                    if (job.jobId == "first") {
                        firstStarted.complete(Unit)
                        release.await()
                    } else {
                        // Друге завдання може існувати лише для іншого pin id.
                        assertEquals("other", job.jobId)
                    }
                },
            )
        }
        wake.trySend(Unit)
        runCurrent()
        assertTrue(firstStarted.isCompleted)

        // Той самий пін у іншій формі під час виконання першого — відхилено.
        assertEquals(
            JobRegistry.AddResult.DUPLICATE,
            registry.add("second", "https://ru.pinterest.com/pin/5/?utm_source=x", config),
        )
        assertEquals(
            JobRegistry.AddResult.ADDED,
            registry.add("other", pin(6), config),
        )
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf("first", "other"), ran)
        assertFalse(ran.contains("second"))
    }
}
