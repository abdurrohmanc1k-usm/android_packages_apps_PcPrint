package org.lineageos.pcprint.core.wsd

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import org.lineageos.pcprint.core.escl.ColorMode
import org.lineageos.pcprint.core.escl.InputCaps
import org.lineageos.pcprint.core.escl.NoMorePagesException
import org.lineageos.pcprint.core.escl.ScanClient
import org.lineageos.pcprint.core.escl.ScanSettings
import org.lineageos.pcprint.core.escl.ScanSource
import org.lineageos.pcprint.core.escl.ScannedDocument
import org.lineageos.pcprint.core.escl.ScannerCaps
import org.lineageos.pcprint.core.escl.ScannerStatus
import org.lineageos.pcprint.core.escl.Xml
import org.lineageos.pcprint.core.http.HttpBody
import org.lineageos.pcprint.core.http.HttpRequest
import org.lineageos.pcprint.core.http.HttpResponse
import org.lineageos.pcprint.core.http.HttpStatusException
import org.lineageos.pcprint.core.http.HttpTransport
import org.w3c.dom.Element

/** Sizes in WS-Scan are thousandths of an inch; the app's are 300ths (eSCL's). */
internal object WsdUnits {
    fun toApp(thousandths: Int): Int = thousandths * 3 / 10

    fun toWsd(threeHundredths: Int): Int = threeHundredths * 10 / 3
}

/**
 * WS-Scan's names for the app's choices, and the image formats it can read back (BitmapFactory reads JPEG,
 * PNG and BMP; a PDF is split into pages like eSCL's).
 */
internal object WsdNames {
    val SOURCES = mapOf(ScanSource.FLATBED to "Platen", ScanSource.FEEDER to "ADF", ScanSource.FEEDER_DUPLEX to "ADFDuplex")
    val COLORS = mapOf("BlackAndWhite1" to ColorMode.BLACK_WHITE, "Grayscale8" to ColorMode.GRAY, "RGB24" to ColorMode.COLOR)

    /** MIME type of each WS-Scan format value the app can use; the first value listed wins for a type. */
    val FORMATS = listOf(
        "jfif" to "image/jpeg",
        "exif" to "image/jpeg",
        "png" to "image/png",
        "dib" to "image/bmp",
        "pdf-a" to "application/pdf",
    )

    fun mimesOf(values: List<String>): List<String> = FORMATS.filter { (name, _) -> name in values }.map { it.second }.distinct()

    fun formatFor(mime: String, values: List<String>): String =
        FORMATS.firstOrNull { (name, type) -> type == mime && name in values }?.first ?: FORMATS.first { it.second == mime }.first
}

/** The magic bytes of what a scanner sends, since many say only application/binary. */
internal object ImageTypes {
    private val SIGNATURES: List<Pair<ByteArray, String>> = listOf(
        byteArrayOf(0xFF.toByte(), 0xD8.toByte()) to "image/jpeg",
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()) to "image/png",
        "BM".toByteArray() to "image/bmp",
        "%PDF".toByteArray() to "application/pdf",
    )

    fun sniff(bytes: ByteArray): String? = SIGNATURES.firstOrNull { (magic, _) ->
        bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it] }
    }?.second
}

/** ScannerConfiguration of a WS-Scan scanner turned into the app's capabilities. */
object WsdCapabilities {
    private const val DEFAULT_RESOLUTION = 300
    private val TRUE_VALUES = setOf("true", "1")

    fun parse(body: Element): ScannerCaps {
        val config = Xml.find(body, "ScannerConfiguration") ?: throw IOException("no ScannerConfiguration")
        val formats = WsdNames.mimesOf(Xml.findAll(config, "FormatValue").map { Xml.text(it) }).ifEmpty { listOf("image/jpeg") }
        val sources = buildMap {
            Xml.find(config, "Platen")?.let { put(ScanSource.FLATBED, parseInput(it, "Platen", formats)) }
            val adf = Xml.find(config, "ADF")
            val front = adf?.let { Xml.find(it, "ADFFront") }
            front?.let { put(ScanSource.FEEDER, parseInput(it, "ADF", formats)) }
            val isDuplex = adf?.let { Xml.childText(it, "ADFSupportsDuplex") } in TRUE_VALUES
            if (front != null && isDuplex) put(ScanSource.FEEDER_DUPLEX, parseInput(front, "ADF", formats))
        }
        return ScannerCaps(
            makeAndModel = Xml.childText(body, "ScannerName").orEmpty(),
            version = "WS-Scan",
            uuid = null,
            adminUri = null,
            iconUri = null,
            sources = sources,
        )
    }

    /** One source: [prefix] is Platen or ADF (PlatenColor, ADFMaximumSize, ...). */
    private fun parseInput(element: Element, prefix: String, formats: List<String>): InputCaps {
        val minimum = Xml.find(element, "${prefix}MinimumSize")
        val maximum = Xml.find(element, "${prefix}MaximumSize")
        val colors = Xml.find(element, "${prefix}Color")?.let { color -> Xml.findAll(color, "ColorEntry").mapNotNull { WsdNames.COLORS[Xml.text(it)] } }.orEmpty()
        val resolutions = Xml.find(element, "${prefix}Resolutions")?.let { Xml.find(it, "Widths") }
            ?.let { widths -> Xml.findAll(widths, "Width").mapNotNull { Xml.text(it).toIntOrNull() } }.orEmpty()
        return InputCaps(
            minWidth = minimum?.let { Xml.childInt(it, "Width") }?.let(WsdUnits::toApp)?.coerceAtLeast(1) ?: MIN_SIDE,
            maxWidth = maximum?.let { Xml.childInt(it, "Width") }?.let(WsdUnits::toApp) ?: LETTER_WIDTH,
            minHeight = minimum?.let { Xml.childInt(it, "Height") }?.let(WsdUnits::toApp)?.coerceAtLeast(1) ?: MIN_SIDE,
            maxHeight = maximum?.let { Xml.childInt(it, "Height") }?.let(WsdUnits::toApp) ?: A4_HEIGHT,
            colorModes = ColorMode.entries.filter { it in colors }.ifEmpty { listOf(ColorMode.COLOR) },
            resolutions = resolutions.distinct().sorted().ifEmpty { listOf(DEFAULT_RESOLUTION) },
            formats = formats,
        )
    }

    private const val MIN_SIDE = 16
    private const val LETTER_WIDTH = 2550
    private const val A4_HEIGHT = 3508
}

/** The parts of a multipart/related (MTOM/XOP) answer, by Content-ID. */
internal object Multipart {
    class Part(val headers: Map<String, String>, val body: ByteArray) {
        val contentId: String? get() = headers["content-id"]?.trim('<', '>', ' ')
    }

    fun boundaryOf(contentType: String): String? =
        contentType.split(';').map { it.trim() }.firstOrNull { it.startsWith("boundary=", ignoreCase = true) }
            ?.substringAfter('=')?.trim('"')

    fun parse(body: ByteArray, boundary: String): List<Part> {
        val delimiter = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val starts = indicesOf(body, delimiter)
        return starts.zipWithNext().mapNotNull { (start, next) -> partOf(body, start + delimiter.size, next) }
    }

    private fun partOf(body: ByteArray, from: Int, to: Int): Part? {
        var start = from
        if (start + 1 < to && body[start] == '\r'.code.toByte() && body[start + 1] == '\n'.code.toByte()) start += 2
        val headerEnd = indexOf(body, "\r\n\r\n".toByteArray(), start, to).takeIf { it >= 0 } ?: return null
        val headers = String(body, start, headerEnd - start, Charsets.ISO_8859_1).split("\r\n").mapNotNull { line ->
            val colon = line.indexOf(':').takeIf { it > 0 } ?: return@mapNotNull null
            line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }.toMap()
        var end = to
        if (end - 2 >= headerEnd + 4 && body[end - 2] == '\r'.code.toByte() && body[end - 1] == '\n'.code.toByte()) end -= 2
        return Part(headers, body.copyOfRange(headerEnd + 4, end))
    }

    private fun indicesOf(body: ByteArray, needle: ByteArray): List<Int> {
        val out = mutableListOf<Int>()
        var at = indexOf(body, needle, 0, body.size)
        while (at >= 0) {
            out += at
            at = indexOf(body, needle, at + needle.size, body.size)
        }
        return out
    }

    private fun indexOf(body: ByteArray, needle: ByteArray, from: Int, to: Int): Int {
        val last = to - needle.size
        var i = from
        while (i <= last) {
            if (needle.indices.all { body[i + it] == needle[it] }) return i
            i++
        }
        return -1
    }
}

/**
 * WS-Scan (Microsoft's Web Services for Devices scan service): the protocol older network multifunction
 * printers speak to Windows. [path] is the scan service's resource; the service's URL is its address.
 */
class WsdScanClient(
    private val transport: HttpTransport,
    path: String,
    private val userName: String,
    private val sleep: (Long) -> Unit = Thread::sleep,
) : ScanClient {
    private val path = "/" + path.trimStart('/')
    private val serviceAddress = "http://${transport.authority}${this.path}"
    private val jobs = ConcurrentHashMap<String, Job>()

    private class Job(val id: String, val token: String)

    override fun capabilities(): ScannerCaps = WsdCapabilities.parse(call("GetScannerElements", elementsRequest("ScannerDescription", "ScannerConfiguration")))

    override fun status(): ScannerStatus {
        val body = call("GetScannerElements", elementsRequest("ScannerStatus"))
        return ScannerStatus(Xml.childText(body, "ScannerState") ?: "Idle", null)
    }

    override fun createJob(settings: ScanSettings): String {
        val formats = Xml.findAll(call("GetScannerElements", elementsRequest("ScannerConfiguration")), "FormatValue").map { Xml.text(it) }
        val format = WsdNames.formatFor(settings.format, formats)
        val body = retryBusy { call("CreateScanJob", ticketOf(settings, format)) }
        val id = Xml.childText(body, "JobId") ?: throw IOException("no JobId")
        val token = Xml.childText(body, "JobToken") ?: throw IOException("no JobToken")
        jobs[id] = Job(id, token)
        return id
    }

    override fun nextDocument(jobPath: String): ScannedDocument {
        val job = jobs[jobPath] ?: throw IOException("unknown job")
        try {
            return documentOf(retryBusy(PAGE_ATTEMPTS) { exchange("RetrieveImage", retrieveRequest(job)) })
        } catch (e: SoapFaultException) {
            if (e.code in END_OF_JOB) throw NoMorePagesException()
            throw e
        }
    }

    override fun deleteJob(jobPath: String) {
        val job = jobs.remove(jobPath) ?: return
        runCatching { exchange("CancelJob", "<wscn:CancelJobRequest><wscn:JobId>${Soap.escape(job.id)}</wscn:JobId></wscn:CancelJobRequest>") }
    }

    private fun elementsRequest(vararg names: String): String = buildString {
        append("<wscn:GetScannerElementsRequest><wscn:RequestedElements>")
        names.forEach { append("<wscn:Name>wscn:$it</wscn:Name>") }
        append("</wscn:RequestedElements></wscn:GetScannerElementsRequest>")
    }

    /** The scan ticket: one image from the glass, everything in the feeder (0 images means all). */
    private fun ticketOf(settings: ScanSettings, format: String): String {
        val region = settings.region
        val side = buildString {
            append("<wscn:ScanRegion>")
            append("<wscn:ScanRegionXOffset>${WsdUnits.toWsd(region.x)}</wscn:ScanRegionXOffset>")
            append("<wscn:ScanRegionYOffset>${WsdUnits.toWsd(region.y)}</wscn:ScanRegionYOffset>")
            append("<wscn:ScanRegionWidth>${WsdUnits.toWsd(region.width)}</wscn:ScanRegionWidth>")
            append("<wscn:ScanRegionHeight>${WsdUnits.toWsd(region.height)}</wscn:ScanRegionHeight>")
            append("</wscn:ScanRegion>")
            append("<wscn:ColorProcessing>${WsdNames.COLORS.entries.first { it.value == settings.colorMode }.key}</wscn:ColorProcessing>")
            append("<wscn:Resolution><wscn:Width>${settings.resolution}</wscn:Width><wscn:Height>${settings.resolution}</wscn:Height></wscn:Resolution>")
        }
        val images = if (settings.source == ScanSource.FLATBED) 1 else 0
        return buildString {
            append("<wscn:CreateScanJobRequest><wscn:ScanTicket>")
            append("<wscn:JobDescription><wscn:JobName>Scan</wscn:JobName>")
            append("<wscn:JobOriginatingUserName>${Soap.escape(userName)}</wscn:JobOriginatingUserName></wscn:JobDescription>")
            append("<wscn:DocumentParameters>")
            append("<wscn:Format>$format</wscn:Format>")
            append("<wscn:ImagesToTransfer>$images</wscn:ImagesToTransfer>")
            append("<wscn:InputSource>${WsdNames.SOURCES.getValue(settings.source)}</wscn:InputSource>")
            append("<wscn:InputSize><wscn:InputMediaSize>")
            append("<wscn:Width>${WsdUnits.toWsd(region.x + region.width)}</wscn:Width>")
            append("<wscn:Height>${WsdUnits.toWsd(region.y + region.height)}</wscn:Height>")
            append("</wscn:InputMediaSize></wscn:InputSize>")
            append("<wscn:MediaSides><wscn:MediaFront>$side</wscn:MediaFront>")
            if (settings.source == ScanSource.FEEDER_DUPLEX) append("<wscn:MediaBack>$side</wscn:MediaBack>")
            append("</wscn:MediaSides>")
            append("</wscn:DocumentParameters></wscn:ScanTicket></wscn:CreateScanJobRequest>")
        }
    }

    private fun retrieveRequest(job: Job): String = buildString {
        append("<wscn:RetrieveImageRequest><wscn:DocumentDescription><wscn:DocumentName>Scan</wscn:DocumentName></wscn:DocumentDescription>")
        append("<wscn:JobId>${Soap.escape(job.id)}</wscn:JobId><wscn:JobToken>${Soap.escape(job.token)}</wscn:JobToken>")
        append("</wscn:RetrieveImageRequest>")
    }

    /** The image of a RetrieveImage answer: the MTOM part the XOP Include points at, else the first one after the SOAP part. */
    private fun documentOf(response: HttpResponse): ScannedDocument {
        val contentType = response.header("content-type").orEmpty()
        val boundary = Multipart.boundaryOf(contentType)
        if (boundary == null) {
            Soap.bodyOf(response.body)
            throw IOException("the answer has no image")
        }
        val parts = Multipart.parse(response.body, boundary)
        val root = parts.firstOrNull() ?: throw IOException("empty answer")
        val body = Soap.bodyOf(root.body)
        val href = Xml.find(body, "Include")?.getAttribute("href").orEmpty().removePrefix("cid:")
        val decoded = java.net.URLDecoder.decode(href, "UTF-8")
        val image = parts.drop(1).firstOrNull { it.contentId == href || it.contentId == decoded } ?: parts.getOrNull(1) ?: throw IOException("the answer has no image")
        val type = ImageTypes.sniff(image.body) ?: throw IOException("the scanner sent a format the app cannot read")
        return ScannedDocument(image.body, type)
    }

    /** POSTs one operation and returns the body of its answer, or throws its fault. */
    private fun call(operation: String, body: String): Element = Soap.bodyOf(exchange(operation, body).body)

    private fun exchange(operation: String, body: String): HttpResponse {
        val envelope = Soap.envelope(serviceAddress, "${Soap.SCAN_NS}/$operation", body).toByteArray(Charsets.UTF_8)
        val response = transport.exchange(HttpRequest("POST", path, HttpBody.of(Soap.CONTENT_TYPE, envelope)))
        if (response.isSuccess || isFault(response)) return response
        throw HttpStatusException(response.status)
    }

    /** SOAP 1.2 faults come with 400 or 500 and an XML body. */
    private fun isFault(response: HttpResponse): Boolean = response.status in FAULT_STATUSES && response.body.isNotEmpty()

    /** The scanner warming up or finishing another job answers with these faults: wait and ask again. */
    private fun <T> retryBusy(attempts: Int = BUSY_ATTEMPTS, call: () -> T): T {
        repeat(attempts - 1) {
            try {
                return checkBusy(call())
            } catch (e: SoapFaultException) {
                if (e.code !in BUSY) throw e
            }
            sleep(BUSY_WAIT_MS)
        }
        return call()
    }

    /** A RetrieveImage answer that is a busy fault throws it, so [retryBusy] waits. */
    private fun <T> checkBusy(result: T): T {
        val response = result as? HttpResponse ?: return result
        if (!response.isSuccess) Soap.bodyOf(response.body)
        return result
    }

    companion object {
        private const val BUSY_ATTEMPTS = 10
        private const val PAGE_ATTEMPTS = 120
        private const val BUSY_WAIT_MS = 1000L
        private val FAULT_STATUSES = setOf(400, 500)
        private val BUSY = setOf("ServerErrorTemporaryError", "ServerErrorNotAcceptingJobs", "ClientErrorJobBusy", "ServerErrorDeviceBusy")
        private val END_OF_JOB = setOf("ClientErrorNoImagesAvailable", "ClientErrorJobIdNotFound")
    }
}
