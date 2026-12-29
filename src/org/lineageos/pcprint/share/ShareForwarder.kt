package org.lineageos.pcprint.share

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.lineageos.pcprint.PrintServices
import org.lineageos.pcprint.UnreachableException
import org.lineageos.pcprint.core.PrinterEntry
import org.lineageos.pcprint.core.ipp.DocumentFormat
import org.lineageos.pcprint.core.ipp.IppGroup
import org.lineageos.pcprint.core.ipp.JobPlanner
import org.lineageos.pcprint.core.ipp.JobState
import org.lineageos.pcprint.core.ipp.JobStatus
import org.lineageos.pcprint.core.ipp.JobTicket
import org.lineageos.pcprint.core.ipp.PrintOptions
import org.lineageos.pcprint.core.ipp.PrinterDescription
import org.lineageos.pcprint.core.ipp.UnsupportedFormatException
import org.lineageos.pcprint.core.raster.RasterTranscoder
import org.lineageos.pcprint.core.raster.UnsupportedRasterException
import org.lineageos.pcprint.core.share.Delivery
import org.lineageos.pcprint.core.share.Reasons
import org.lineageos.pcprint.core.share.ShareFormats
import org.lineageos.pcprint.core.share.ShareJob
import org.lineageos.pcprint.core.share.ShareQueue
import org.lineageos.pcprint.print.JobSender
import org.lineageos.pcprint.print.PreparedJob
import org.lineageos.pcprint.print.SentJobs

private const val TAG = "PcPrint"

/**
 * Prints the jobs clients send to a shared printer the way the app prints its own: through the
 * printer's connection (network, IPP over USB, or the drivers' CUPS queue), in the format the printer
 * takes. Jobs of one printer go one after the other; the job's state follows the printer's job.
 */
class ShareForwarder(
    context: Context,
    private val services: PrintServices,
    private val queue: ShareQueue,
    private val upTime: () -> Int,
    private val targetOf: (ShareJob) -> IppGroup?,
) {
    private val sender = JobSender(context, services.connections)
    private val jobsDir = File(context.cacheDir, "jobs")
    private val lanes = ConcurrentHashMap<String, ExecutorService>()
    private val sent = ConcurrentHashMap<Int, SentJobs>()

    private val preparers: Map<Delivery, (ShareJob, PrinterDescription, PrintOptions, File) -> PreparedJob> = mapOf(
        Delivery.PDF to { job, d, options, file -> sender.prepare(d, options, file, job.name, { job.isCancelRequested }, job.ticket.extrasFor(targetOf(job))) {} },
        Delivery.AS_IS to { job, d, options, file -> PreparedJob(ticketOf(job, d, options, formatOf(job.format)), file, options.copies, isTemporary = false) },
        Delivery.TO_PWG to { job, d, options, file -> transcoded(job, d, options, file, DocumentFormat.PWG_RASTER) },
        Delivery.TO_URF to { job, d, options, file -> transcoded(job, d, options, file, DocumentFormat.URF) },
    )

    /** Failures the client hears about with their own reason. */
    private val failureReasons: List<Pair<Class<out Throwable>, String>> = listOf(
        UnsupportedRasterException::class.java to Reasons.UNPRINTABLE,
        UnsupportedFormatException::class.java to Reasons.UNPRINTABLE,
    )

    fun submit(job: ShareJob, entry: PrinterEntry) {
        job.update(JobState.PENDING, listOf(Reasons.QUEUED), "")
        lanes.computeIfAbsent(entry.id) { Executors.newSingleThreadExecutor() }.execute { process(job, entry) }
    }

    /** Cancels a job: before it starts it never prints, while it prints the printer's job is canceled. */
    fun cancel(job: ShareJob) {
        job.isCancelRequested = true
        val target = sent[job.id] ?: return
        services.scope.launch(Dispatchers.IO) { target.ids.forEach { id -> runCatching { target.client.cancelJob(id) } } }
    }

    private fun process(job: ShareJob, entry: PrinterEntry) {
        if (job.isCancelRequested) return queue.finish(job, JobState.CANCELED, Reasons.CANCELED_BY_USER, upTime())
        job.processingAt = upTime()
        job.update(JobState.PROCESSING, listOf(Reasons.PRINTING))
        try {
            val finals = print(job, entry)
            val worst = finals.minByOrNull { FINISH_ORDER.indexOf(it.state).takeIf { i -> i >= 0 } ?: FINISH_ORDER.size }?.state ?: JobState.COMPLETED
            queue.finish(job, worst, FINISH_REASONS[worst] ?: Reasons.COMPLETED, upTime())
        } catch (e: Exception) {
            Log.w(TAG, "Shared job ${job.id} failed", e)
            val reason = failureReasons.firstOrNull { (type, _) -> type.isInstance(e) }?.second ?: Reasons.ABORTED
            if (job.isCancelRequested) queue.finish(job, JobState.CANCELED, Reasons.CANCELED_BY_USER, upTime())
            else queue.finish(job, JobState.ABORTED, reason, upTime())
        } finally {
            sent.remove(job.id)
        }
    }

    private fun print(job: ShareJob, entry: PrinterEntry): List<JobStatus> {
        val description = runBlocking { services.status.refresh(entry, withJobs = false) } ?: throw UnreachableException()
        val document = job.document ?: throw IOException("no document")
        val options = job.ticket.toOptions(description)
        val delivery = ShareFormats.deliveryOf(job.format, description) ?: throw UnsupportedFormatException()
        val prepared = preparers.getValue(delivery)(job, description, options, document)
        val target = try {
            sender.send(entry, prepared)
        } finally {
            prepared.discard()
        }
        sent[job.id] = target
        if (job.isCancelRequested) cancel(job)
        return target.ids.map { id -> runBlocking { sender.follow(target.client, id) { status -> show(job, status) } } }
    }

    /** The printer's job state while it prints: processing, or stopped with the printer's reasons. */
    private fun show(job: ShareJob, status: JobStatus) {
        if (JobState.isFinished(status.state)) return
        val state = if (status.state == JobState.PROCESSING_STOPPED) JobState.PROCESSING_STOPPED else JobState.PROCESSING
        job.update(state, status.reasons.filter { it != Reasons.NONE } + Reasons.PRINTING, status.message)
        job.impressions = status.impressions
    }

    private fun transcoded(job: ShareJob, d: PrinterDescription, options: PrintOptions, file: File, format: DocumentFormat): PreparedJob {
        jobsDir.mkdirs()
        val out = File.createTempFile("share", ".ras", jobsDir)
        try {
            RasterTranscoder.transcode(file, format, options.media, d.rasterSheetBack ?: "normal", out) { job.isCancelRequested }
        } catch (e: Exception) {
            out.delete()
            throw e
        }
        return PreparedJob(ticketOf(job, d, options, format), out, options.copies, isTemporary = true)
    }

    /** A raster job's ticket: the printer makes no copies of raster, so they are sent again instead. */
    private fun ticketOf(job: ShareJob, d: PrinterDescription, options: PrintOptions, format: DocumentFormat): JobTicket =
        JobTicket(job.name, format.mime, JobPlanner.ticketOf(d, options, format, withCopies = false) + job.ticket.extrasFor(targetOf(job)))

    private fun formatOf(mime: String): DocumentFormat = DocumentFormat.of(mime) ?: throw UnsupportedFormatException()

    private companion object {
        val FINISH_ORDER = listOf(JobState.ABORTED, JobState.CANCELED, JobState.COMPLETED)
        val FINISH_REASONS: Map<Int, String> = mapOf(
            JobState.COMPLETED to Reasons.COMPLETED,
            JobState.CANCELED to Reasons.CANCELED_BY_USER,
            JobState.ABORTED to Reasons.ABORTED,
        )
    }
}
