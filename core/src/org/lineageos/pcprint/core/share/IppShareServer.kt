package org.lineageos.pcprint.core.share

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.util.zip.GZIPInputStream
import org.lineageos.pcprint.core.ipp.IppBuilder
import org.lineageos.pcprint.core.ipp.IppGroup
import org.lineageos.pcprint.core.ipp.IppMessage
import org.lineageos.pcprint.core.ipp.IppOperation
import org.lineageos.pcprint.core.ipp.IppStatus
import org.lineageos.pcprint.core.ipp.IppTag
import org.lineageos.pcprint.core.ipp.IppValue
import org.lineageos.pcprint.core.ipp.JobState
import org.lineageos.pcprint.core.ipp.PrinterDescription

/** What the server needs from the app. Calls come from connection threads and may block. */
interface ShareBackend {
    /** The shared printer whose resource the path is in, or null. */
    fun printerAt(path: String): ShareIdentity?

    /** Every shared printer, for the web page. */
    fun printers(): List<ShareIdentity>

    /** The printer's own attributes, or null while it does not answer. */
    fun targetAttributes(printer: ShareIdentity): IppGroup?

    /** Whether the client is on one of this computer's networks; nobody else reaches the server. */
    fun isLocal(client: InetAddress): Boolean

    /** Whether the client may send jobs: on a local network and not blocked by the person. */
    fun mayPrint(client: InetAddress): Boolean

    /** A job with its document, to be printed (after asking the person, when they want to be asked). */
    fun submit(job: ShareJob)

    /** Stops a job the server already handed over. */
    fun cancel(job: ShareJob)
}

/** An IPP status the client gets instead of what it asked for. */
class IppRefusal(val status: Int, message: String) : Exception(message)

/**
 * The IPP printer of each shared printer (RFC 8011, IPP Everywhere): Print-Job, Validate-Job, Create-Job,
 * Send-Document, Cancel-Job, Get-Job-Attributes, Get-Jobs and Get-Printer-Attributes. Documents are spooled
 * to [spool] and handed to the backend; job states come from the queue.
 */
class IppShareServer(private val backend: ShareBackend, private val queue: ShareQueue, private val spool: File) {
    private class Call(val request: IppMessage, val document: InputStream, val printer: ShareIdentity, val context: RequestContext) {
        val operation: IppGroup = request.group(IppTag.OPERATION) ?: IppGroup(IppTag.OPERATION, emptyList())
        val job: IppGroup? = request.group(IppTag.JOB)
        val now: Int get() = context.upTime
    }

    private val handlers: Map<Int, (Call) -> IppMessage> = mapOf(
        IppOperation.PRINT_JOB to ::printJob,
        IppOperation.VALIDATE_JOB to ::validateJob,
        IppOperation.CREATE_JOB to ::createJob,
        IppOperation.SEND_DOCUMENT to ::sendDocument,
        IppOperation.CANCEL_JOB to ::cancelJob,
        IppOperation.GET_JOB_ATTRIBUTES to ::getJobAttributes,
        IppOperation.GET_JOBS to ::getJobs,
        IppOperation.GET_PRINTER_ATTRIBUTES to ::getPrinterAttributes,
    )

    /**
     * Answers one request. [document] is what follows the attributes in the body. IOExceptions (the
     * connection broke) go to the caller, which closes the connection.
     */
    fun handle(request: IppMessage, document: InputStream, printer: ShareIdentity, context: RequestContext): IppMessage {
        if ((request.version shr 8) !in SUPPORTED_MAJORS) return status(request, IppStatus.SERVER_ERROR_VERSION_NOT_SUPPORTED, "Use IPP 1.1 or 2.0")
        queue.expireIncoming(context.upTime)
        val handler = handlers[request.code] ?: return status(request, IppStatus.SERVER_ERROR_OPERATION_NOT_SUPPORTED, "Not supported")
        return try {
            handler(Call(request, document, printer, context))
        } catch (e: IppRefusal) {
            status(request, e.status, e.message.orEmpty())
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            status(request, IppStatus.SERVER_ERROR_INTERNAL_ERROR, "Internal error")
        }
    }

    // Jobs.

    private fun printJob(call: Call): IppMessage {
        requireMayPrint(call)
        val declared = declaredFormatOf(call)
        requireOffered(call, declared)
        val document = spoolDocument(call) ?: throw IppRefusal(IppStatus.CLIENT_ERROR_BAD_REQUEST, "No document")
        val format = formatOf(call, declared, document)
        val job = newJob(call, declared)
        job.attach(document, format)
        backend.submit(job)
        return jobAnswer(call, job)
    }

    private fun validateJob(call: Call): IppMessage {
        requireMayPrint(call)
        requireOffered(call, declaredFormatOf(call))
        return answer(call.request, IppStatus.OK).done(call.request)
    }

    private fun createJob(call: Call): IppMessage {
        requireMayPrint(call)
        val declared = declaredFormatOf(call)
        requireOffered(call, declared)
        val job = newJob(call, declared)
        job.isIncoming = true
        job.update(JobState.PENDING, listOf(Reasons.INCOMING))
        return jobAnswer(call, job)
    }

    private fun sendDocument(call: Call): IppMessage {
        val job = jobOf(call)
        if (!job.isIncoming) throw IppRefusal(IppStatus.CLIENT_ERROR_NOT_POSSIBLE, "The job takes no more documents")
        val declared = declaredFormatOf(call) ?: job.declaredFormat
        requireOffered(call, declared)
        val document = spoolDocument(call)
        document?.let { file -> attachTo(call, job, declared, file) }
        val isLast = call.operation["last-document"]?.bool ?: true
        if (isLast) finishIncoming(call, job)
        return jobAnswer(call, job)
    }

    private fun attachTo(call: Call, job: ShareJob, declared: String?, file: File) {
        if (job.document != null) {
            file.delete()
            throw IppRefusal(IppStatus.SERVER_ERROR_MULTIPLE_DOCUMENT_JOBS_NOT_SUPPORTED, "One document a job")
        }
        job.attach(file, formatOf(call, declared, file))
    }

    private fun finishIncoming(call: Call, job: ShareJob) {
        job.isIncoming = false
        if (job.document == null) return queue.finish(job, JobState.ABORTED, Reasons.ABORTED, call.now, "No document")
        backend.submit(job)
    }

    private fun cancelJob(call: Call): IppMessage {
        val job = jobOf(call)
        if (job.isFinished) throw IppRefusal(IppStatus.CLIENT_ERROR_NOT_POSSIBLE, "The job already ended")
        job.isCancelRequested = true
        if (job.isIncoming) queue.finish(job, JobState.CANCELED, Reasons.CANCELED_BY_USER, call.now) else backend.cancel(job)
        return answer(call.request, IppStatus.OK).done(call.request)
    }

    private fun getJobAttributes(call: Call): IppMessage {
        val job = jobOf(call)
        val builder = answer(call.request, IppStatus.OK)
        addJob(builder, call, job)
        return builder.done(call.request)
    }

    private fun getJobs(call: Call): IppMessage {
        val limit = call.operation["limit"]?.int?.takeIf { it > 0 } ?: Int.MAX_VALUE
        val jobs = queue.jobsOf(call.printer.id, call.operation["which-jobs"]?.text).take(limit)
        val builder = answer(call.request, IppStatus.OK)
        jobs.forEach { addJob(builder, call, it) }
        return builder.done(call.request)
    }

    private fun getPrinterAttributes(call: Call): IppMessage {
        val target = backend.targetAttributes(call.printer)
        val group = SharedAttributes.build(target, call.printer, call.context, queue.activeCount(call.printer.id))
        val requested = call.operation["requested-attributes"]?.texts.orEmpty()
        val builder = answer(call.request, IppStatus.OK).group(IppTag.PRINTER)
        SharedAttributes.select(group, requested).attributes.forEach { builder.attribute(it) }
        return builder.done(call.request)
    }

    // Checks.

    private fun requireMayPrint(call: Call) {
        if (!backend.mayPrint(call.context.client)) throw IppRefusal(IppStatus.CLIENT_ERROR_FORBIDDEN, "This device may not print here")
    }

    /** document-format as sent; null for application/octet-stream or none (the format is read from the document). */
    private fun declaredFormatOf(call: Call): String? =
        call.operation["document-format"]?.text?.lowercase()?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() && it != ShareFormats.OCTET_STREAM }

    private fun requireOffered(call: Call, format: String?) {
        format ?: return
        if (format !in offeredOf(call.printer)) throw IppRefusal(IppStatus.CLIENT_ERROR_DOCUMENT_FORMAT_NOT_SUPPORTED, "Send PDF, PWG raster or Apple raster")
    }

    private fun offeredOf(printer: ShareIdentity): List<String> =
        backend.targetAttributes(printer)?.let { ShareFormats.offered(PrinterDescription.parse(it)) } ?: ShareFormats.ALL

    /** The declared format, else the one the document starts with; a document in neither is refused. */
    private fun formatOf(call: Call, declared: String?, file: File): String {
        val format = declared ?: ShareFormats.sniff(headOf(file))
        if (format != null && format in offeredOf(call.printer)) return format
        file.delete()
        throw IppRefusal(IppStatus.CLIENT_ERROR_DOCUMENT_FORMAT_NOT_SUPPORTED, "Send PDF, PWG raster or Apple raster")
    }

    private fun headOf(file: File): ByteArray {
        val head = ByteArray(SNIFF_BYTES)
        val read = file.inputStream().use { it.read(head) }
        return head.copyOf(read.coerceAtLeast(0))
    }

    private fun jobOf(call: Call): ShareJob {
        val id = call.operation["job-id"]?.int
            ?: call.operation["job-uri"]?.text?.substringAfterLast('/')?.toIntOrNull()
            ?: throw IppRefusal(IppStatus.CLIENT_ERROR_BAD_REQUEST, "No job-id")
        return queue.get(id)?.takeIf { it.printerId == call.printer.id } ?: throw IppRefusal(IppStatus.CLIENT_ERROR_NOT_FOUND, "No such job")
    }

    private fun newJob(call: Call, declared: String?): ShareJob {
        val name = call.operation["job-name"]?.text?.ifBlank { null } ?: DEFAULT_JOB_NAME
        val user = call.operation["requesting-user-name"]?.text?.ifBlank { null } ?: DEFAULT_USER
        val job = queue.create(call.printer.id, name.take(MAX_NAME), user.take(MAX_NAME), call.context.client, ClientTicket.parse(call.job), call.now)
        job.declaredFormat = declared
        return job
    }

    // The document.

    /** The document of the request in a file, or null when the request carries none. */
    private fun spoolDocument(call: Call): File? {
        val input = documentInputOf(call)
        val file = File.createTempFile("job", ".doc", spool)
        val size = try {
            file.outputStream().use { out -> copyLimited(input, out) }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        if (size > 0) return file
        file.delete()
        return null
    }

    private fun documentInputOf(call: Call): InputStream {
        val compression = call.operation["compression"]?.text ?: "none"
        val wrap = DECOMPRESSORS[compression] ?: throw IppRefusal(IppStatus.CLIENT_ERROR_COMPRESSION_NOT_SUPPORTED, "Send it without compression")
        return wrap(call.document)
    }

    private fun copyLimited(input: InputStream, out: OutputStream): Long {
        val buffer = ByteArray(COPY_BUFFER)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return total
            total += n
            if (total > MAX_DOCUMENT) throw IppRefusal(IppStatus.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE, "The document is too large")
            out.write(buffer, 0, n)
        }
    }

    // Answers.

    private fun answer(request: IppMessage, status: Int, message: String? = null): IppBuilder {
        val builder = IppBuilder(status, request.requestId).operationStart(LANGUAGE)
        message?.let { builder.text(IppTag.TEXT, "status-message", it) }
        return builder
    }

    private fun IppBuilder.done(request: IppMessage): IppMessage = build().copy(version = request.version)

    private fun status(request: IppMessage, status: Int, message: String): IppMessage = answer(request, status, message).done(request)

    private fun jobAnswer(call: Call, job: ShareJob): IppMessage {
        val builder = answer(call.request, IppStatus.OK)
        addJob(builder, call, job)
        return builder.done(call.request)
    }

    private fun addJob(builder: IppBuilder, call: Call, job: ShareJob) {
        val printerUri = call.context.printerUri(call.printer)
        builder.group(IppTag.JOB)
            .integer("job-id", job.id)
            .uri("job-uri", "$printerUri/${job.id}")
            .uri("job-printer-uri", printerUri)
            .name("job-name", job.name)
            .name("job-originating-user-name", job.user)
            .enumValue("job-state", job.state)
            .keyword("job-state-reasons", *job.reasons.ifEmpty { listOf(Reasons.NONE) }.toTypedArray())
            .text(IppTag.TEXT, "job-state-message", job.message)
            .integer("job-impressions-completed", job.impressions)
            .integer("time-at-creation", job.createdAt)
            .integer("job-printer-up-time", call.now)
        addTime(builder, "time-at-processing", job.processingAt)
        addTime(builder, "time-at-completed", job.completedAt)
    }

    /** A job time, or no-value when it has not happened. */
    private fun addTime(builder: IppBuilder, name: String, value: Int?) {
        builder.add(IppTag.INTEGER, name, value?.let { IppValue.Integer(it) } ?: IppValue.OutOfBand(IppTag.NO_VALUE))
    }

    private companion object {
        val SUPPORTED_MAJORS = setOf(1, 2)
        const val LANGUAGE = "en"
        const val DEFAULT_JOB_NAME = "Untitled"
        const val DEFAULT_USER = "anonymous"
        const val MAX_NAME = 255
        const val SNIFF_BYTES = 8
        const val COPY_BUFFER = 64 * 1024
        const val MAX_DOCUMENT = 1L shl 30

        val DECOMPRESSORS: Map<String, (InputStream) -> InputStream> = mapOf(
            "none" to { input -> input },
            "gzip" to { input -> GZIPInputStream(input) },
        )
    }
}
