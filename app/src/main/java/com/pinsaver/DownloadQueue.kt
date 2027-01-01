package com.pinsaver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Черга завдань завантаження.
 *
 * - FIFO: порядок виконання = порядок прийняття (одне активне завдання за раз,
 *   [takeNext] віддає найстаріше QUEUED і не видає нове, поки попереднє RUNNING).
 * - Обмежена ємність ([capacity]).
 * - Явний стан кожного завдання ([State]).
 * - In-flight дедуплікація: за однаковим URL, а для відомих Pinterest-посилань —
 *   за канонічним Pin ID незалежно від форми URL. Для коротких `pin.it` (Pin ID
 *   ще невідомий) рішення ухвалюється після резолву через [claimPinId].
 * - Точка commit: [tryCommit] і [cancel] взаємовиключні; після commit скасування
 *   вже неможливе (файл опубліковано, користувач не побачить «скасовано»).
 */
class JobRegistry(private val capacity: Int = DEFAULT_CAPACITY) {

    enum class AddResult { ADDED, DUPLICATE, FULL }

    enum class State { QUEUED, RUNNING, COMMITTED, CANCELLED }

    sealed class PinClaim {
        /** Pin закріплено за цим завданням; [droppedJobIds] — пізніші дублікати, зняті з черги. */
        data class Accepted(val droppedJobIds: List<String>) : PinClaim()
        /** Раніше прийняте завдання вже володіє цим Pin — поточне зайве. */
        object Duplicate : PinClaim()
        /** Завдання вже скасоване/відсутнє. */
        object Cancelled : PinClaim()
    }

    class Job internal constructor(
        val jobId: String,
        val url: String,
        val config: DownloadConfig,
        /** true — користувач явно підтвердив повторне завантаження. */
        val force: Boolean,
        internal val seq: Long,
    ) {
        @Volatile var pinId: String? = null
            internal set

        @Volatile var state: State = State.QUEUED
            internal set

        @Volatile internal var cancelHandle: (() -> Unit)? = null
    }

    private val lock = Any()
    private val jobs = LinkedHashMap<String, Job>()
    private val seqGen = AtomicLong(0)

    fun add(jobId: String, url: String, config: DownloadConfig): AddResult = synchronized(lock) {
        if (jobs.containsKey(jobId)) return AddResult.DUPLICATE
        if (jobs.values.any { it.state != State.CANCELLED && it.url == url }) return AddResult.DUPLICATE
        val pinId = PinLinkParser.pinIdFrom(url)
        if (pinId != null && jobs.values.any { it.state != State.CANCELLED && it.pinId == pinId }) {
            return AddResult.DUPLICATE
        }
        if (jobs.size >= capacity) return AddResult.FULL
        val job = Job(jobId, url, config, config.force, seqGen.incrementAndGet())
        job.pinId = pinId
        jobs[jobId] = job
        return AddResult.ADDED
    }

    /**
     * Наступне за FIFO завдання. Поки є RUNNING-завдання, нове не видається
     * (навіть якщо чергу «смикають» з кількох місць).
     */
    fun takeNext(): Job? = synchronized(lock) {
        if (jobs.values.any { it.state == State.RUNNING }) return null
        val next = jobs.values.firstOrNull { it.state == State.QUEUED } ?: return null
        next.state = State.RUNNING
        return next
    }

    /**
     * Закріплює Pin ID за виконуваним завданням після резолву короткого посилання.
     * Якщо раніше прийняте завдання вже має цей Pin — повертає [PinClaim.Duplicate].
     * Пізніші завдання з тим самим Pin знімаються з черги ([PinClaim.Accepted.droppedJobIds]).
     */
    fun claimPinId(jobId: String, pinId: String): PinClaim = synchronized(lock) {
        val me = jobs[jobId] ?: return PinClaim.Cancelled
        if (me.state == State.CANCELLED) return PinClaim.Cancelled
        val earlier = jobs.values.any {
            it.jobId != jobId && it.pinId == pinId && it.state != State.CANCELLED && it.seq < me.seq
        }
        if (earlier) {
            // Пін уже належить ранішому завданню: це завдання дублює його
            // і не має запускати завантаження.
            me.state = State.CANCELLED
            return PinClaim.Duplicate
        }
        me.pinId = pinId
        val dropped = jobs.values.filter {
            it.jobId != jobId && it.pinId == pinId && it.state == State.QUEUED && it.seq > me.seq
        }
        dropped.forEach {
            it.state = State.CANCELLED
            jobs.remove(it.jobId)
        }
        return PinClaim.Accepted(dropped.map { it.jobId })
    }

    /**
     * Реєструє хук скасування корутини завдання. Якщо завдання вже скасоване —
     * хук викликається негайно (поза lock).
     */
    fun attachCancel(jobId: String, cancel: () -> Unit) {
        val invokeNow = synchronized(lock) {
            val job = jobs[jobId] ?: return
            job.cancelHandle = cancel
            job.state == State.CANCELLED
        }
        if (invokeNow) runCatching { cancel() }
    }

    /**
     * Скасовує завдання. QUEUED — прибирається з черги; RUNNING — позначається
     * CANCELLED і викликається хук (скасування корутини). Після [tryCommit]
     * скасування неможливе: повертає false.
     */
    fun cancel(jobId: String): Boolean {
        var handle: (() -> Unit)? = null
        synchronized(lock) {
            val job = jobs[jobId] ?: return false
            when (job.state) {
                State.COMMITTED -> return false
                State.CANCELLED -> return true
                State.QUEUED -> {
                    job.state = State.CANCELLED
                    jobs.remove(jobId)
                    return true
                }
                State.RUNNING -> {
                    job.state = State.CANCELLED
                    handle = job.cancelHandle
                }
            }
        }
        handle?.let { runCatching { it() } }
        return true
    }

    /**
     * Точка commit: після успішного повернення true завдання не може бути
     * скасоване ([cancel] повертатиме false). false — завдання вже скасоване.
     */
    fun tryCommit(jobId: String): Boolean = synchronized(lock) {
        val job = jobs[jobId] ?: return false
        if (job.state == State.CANCELLED) return false
        job.state = State.COMMITTED
        return true
    }

    fun finish(jobId: String) {
        synchronized(lock) { jobs.remove(jobId) }
    }

    fun isCancelled(jobId: String): Boolean = synchronized(lock) {
        jobs[jobId]?.state == State.CANCELLED
    }

    fun state(jobId: String): State? = synchronized(lock) { jobs[jobId]?.state }

    fun activeJobId(): String? = synchronized(lock) {
        jobs.values.firstOrNull { it.state == State.RUNNING }?.jobId
    }

    fun pendingCount(): Int = synchronized(lock) { jobs.size }

    fun containsUrl(url: String): Boolean = synchronized(lock) {
        jobs.values.any { it.url == url }
    }

    companion object {
        const val DEFAULT_CAPACITY = 8
    }
}

/**
 * Єдиний воркер черги: виконує завдання по одному в FIFO-порядку.
 * Кожне завдання — окрема дочірня корутина, тож скасування одного не вбиває
 * воркер; помилка одного завдання не блокує наступні. [onIdle] викликається,
 * коли черга спорожніла (сервіс може зупинитися).
 */
suspend fun processQueue(
    registry: JobRegistry,
    wakeUps: ReceiveChannel<Unit>,
    runJob: suspend (JobRegistry.Job) -> Unit,
    onIdle: () -> Unit = {},
) {
    coroutineScope {
        // onIdle викликається лише на переході «було робота → черга порожня»,
        // щоб повторні wake-up не смикали зупинку сервісу.
        var idle = true
        while (currentCoroutineContext().isActive) {
            val job = registry.takeNext()
            if (job == null) {
                if (!idle) {
                    idle = true
                    onIdle()
                }
                wakeUps.receive()
                continue
            }
            idle = false
            val handle = launch {
                try {
                    runJob(job)
                } catch (e: CancellationException) {
                    // Скасування окремого завдання — не скасування воркера.
                } catch (e: Exception) {
                    // Ізолюємо звичайні помилки завдання. Критичні Error не ковтаємо:
                    // вони мають завершити воркер/процес, а не залишити сервіс у хибному стані.
                }
            }
            registry.attachCancel(job.jobId) { handle.cancel() }
            try {
                handle.join()
            } finally {
                registry.finish(job.jobId)
            }
        }
    }
}
