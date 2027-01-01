package com.pinsaver

/**
 * Реєстр завдань завантаження: обмежена черга, дедуплікація однакових URL,
 * позначки скасування. Виконання завдань серіалізує DownloadService (Mutex),
 * тому тут лише стан і правила допуску — без власних потоків.
 */
class JobRegistry(private val capacity: Int = DEFAULT_CAPACITY) {

    enum class AddResult { ADDED, DUPLICATE, FULL }

    private val lock = Any()
    /** jobId -> URL у порядку надходження (LinkedHashMap зберігає порядок). */
    private val jobs = LinkedHashMap<String, String>()
    private val cancelled = HashSet<String>()
    private var activeJobId: String? = null

    /** Додає завдання. DUPLICATE — такий URL уже в черзі/виконується. */
    fun add(jobId: String, pinUrl: String): AddResult = synchronized(lock) {
        if (jobs.containsValue(pinUrl)) return AddResult.DUPLICATE
        if (jobs.size >= capacity) return AddResult.FULL
        jobs[jobId] = pinUrl
        return AddResult.ADDED
    }

    /** Позначає завдання активним (виконується). */
    fun markRunning(jobId: String) = synchronized(lock) {
        activeJobId = jobId
    }

    /**
     * Скасовує завдання: якщо воно ще не виконується — позначка спрацює перед стартом;
     * якщо виконується — [isCancelled] одразу почне повертати true.
     * Повертає true, якщо завдання взагалі існує.
     */
    fun cancel(jobId: String): Boolean = synchronized(lock) {
        if (!jobs.containsKey(jobId)) return false
        cancelled.add(jobId)
        true
    }

    fun isCancelled(jobId: String): Boolean = synchronized(lock) { jobId in cancelled }

    fun finish(jobId: String) = synchronized(lock) {
        jobs.remove(jobId)
        cancelled.remove(jobId)
        if (activeJobId == jobId) activeJobId = null
    }

    fun pendingCount(): Int = synchronized(lock) { jobs.size }

    fun activeJobId(): String? = synchronized(lock) { activeJobId }

    fun containsUrl(pinUrl: String): Boolean = synchronized(lock) { jobs.containsValue(pinUrl) }

    companion object {
        const val DEFAULT_CAPACITY = 8
    }
}
