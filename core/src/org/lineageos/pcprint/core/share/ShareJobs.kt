package org.lineageos.pcprint.core.share

import java.io.File
import java.net.InetAddress
import org.lineageos.pcprint.core.ipp.JobState

/**
 * A job a client sent to a shared printer, as the server reports it to that client. Times are seconds of
 * the server's up time (printer-up-time). Fields change from the connection threads and the job's sender.
 */
class ShareJob(
    val id: Int,
    val printerId: String,
    val name: String,
    val user: String,
    val client: InetAddress,
    val createdAt: Int,
    val ticket: ClientTicket,
) {
    @Volatile var format: String = ShareFormats.OCTET_STREAM
    @Volatile var declaredFormat: String? = null
    @Volatile var document: File? = null
    @Volatile var state: Int = JobState.PENDING
    @Volatile var reasons: List<String> = listOf(Reasons.NONE)
    @Volatile var message: String = ""
    @Volatile var impressions: Int = 0
    @Volatile var processingAt: Int? = null
    @Volatile var completedAt: Int? = null

    /** Created with Create-Job and still waiting for its document (Send-Document). */
    @Volatile var isIncoming: Boolean = false

    @Volatile var isCancelRequested: Boolean = false

    val isFinished: Boolean get() = JobState.isFinished(state)

    fun attach(file: File, mime: String) {
        document = file
        format = mime
    }

    fun update(state: Int, reasons: List<String>, message: String = this.message) {
        this.state = state
        this.reasons = reasons.ifEmpty { listOf(Reasons.NONE) }
        this.message = message
    }
}

/** job-state-reasons keywords the server uses (RFC 8011 5.3.8, PWG 5100.x). */
object Reasons {
    const val NONE = "none"
    const val INCOMING = "job-incoming"
    const val QUEUED = "job-queued"
    const val PRINTING = "job-printing"
    const val HELD = "job-hold-until-specified"
    const val COMPLETED = "job-completed-successfully"
    const val CANCELED_BY_USER = "job-canceled-by-user"
    const val CANCELED_AT_DEVICE = "job-canceled-at-device"
    const val ABORTED = "aborted-by-system"
    const val UNPRINTABLE = "document-unprintable-error"
}

/** The jobs of every shared printer: the ones still printing and the last finished ones. */
class ShareQueue {
    private val jobs = LinkedHashMap<Int, ShareJob>()

    /** Ids go on from a different number after each restart, so clients do not mix old and new jobs up. */
    private var nextId = (System.currentTimeMillis() / 1000 % FIRST_ID_SPREAD).toInt() + 1

    private val which: Map<String, (ShareJob) -> Boolean> = mapOf(
        "completed" to { job -> job.isFinished },
        "not-completed" to { job -> !job.isFinished },
        "all" to { _ -> true },
    )

    @Synchronized
    fun create(printerId: String, name: String, user: String, client: InetAddress, ticket: ClientTicket, now: Int): ShareJob {
        val job = ShareJob(nextId++, printerId, name, user, client, now, ticket)
        jobs[job.id] = job
        prune()
        return job
    }

    @Synchronized
    fun get(id: Int): ShareJob? = jobs[id]

    /** Get-Jobs: which-jobs is completed, not-completed (the default) or all. */
    @Synchronized
    fun jobsOf(printerId: String, whichJobs: String?): List<ShareJob> {
        val accepts = whichJobs?.let { which[it] } ?: which.getValue("not-completed")
        return jobs.values.filter { it.printerId == printerId && accepts(it) }
    }

    @Synchronized
    fun activeCount(printerId: String): Int = jobs.values.count { it.printerId == printerId && !it.isFinished }

    @Synchronized
    fun active(): List<ShareJob> = jobs.values.filter { !it.isFinished }

    /** Ends a job and deletes its document. */
    fun finish(job: ShareJob, state: Int, reason: String, now: Int, message: String = "") {
        job.update(state, listOf(reason), message)
        job.isIncoming = false
        job.completedAt = now
        job.document?.delete()
        job.document = null
    }

    /** Jobs whose document did not come within multiple-operation-time-out are aborted. */
    fun expireIncoming(now: Int) {
        val stale = synchronized(this) { jobs.values.filter { it.isIncoming && now - it.createdAt > INCOMING_TIMEOUT_S } }
        stale.forEach { finish(it, JobState.ABORTED, Reasons.ABORTED, now) }
    }

    private fun prune() {
        val finished = jobs.values.filter { it.isFinished }
        finished.take((finished.size - MAX_FINISHED).coerceAtLeast(0)).forEach { jobs.remove(it.id) }
    }

    companion object {
        /** multiple-operation-time-out, in seconds. */
        const val INCOMING_TIMEOUT_S = 300
        private const val MAX_FINISHED = 50
        private const val FIRST_ID_SPREAD = 9000L
    }
}
