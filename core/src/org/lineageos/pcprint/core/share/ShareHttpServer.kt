package org.lineageos.pcprint.core.share

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread
import org.lineageos.pcprint.core.http.HttpServerWire
import org.lineageos.pcprint.core.http.ServerRequest
import org.lineageos.pcprint.core.http.ServerResponse
import org.lineageos.pcprint.core.ipp.IppCodec
import org.lineageos.pcprint.core.ipp.IppGroup
import org.lineageos.pcprint.core.ipp.PrinterDescription
import org.lineageos.pcprint.core.ipp.PrinterState

/**
 * The HTTP side of printer sharing: IPP requests (POST to a printer's resource), a small web page (GET),
 * on a plain port and a TLS port. Connections from outside this computer's networks are closed at once.
 * Each connection has a thread and is kept open between requests (HTTP/1.1 keep-alive).
 */
class ShareHttpServer(private val ipp: IppShareServer, private val backend: ShareBackend, private val upTime: () -> Int) {
    private val pool: ExecutorService = Executors.newCachedThreadPool { task -> Thread(task, "PcPrint-share").apply { isDaemon = true } }
    private val slots = Semaphore(MAX_CONNECTIONS)
    private val listening = mutableListOf<ServerSocket>()

    @Volatile var ports: ServerPorts = ServerPorts(0, null)
        private set

    /** One request on a connection, and whether its body may still be read. */
    private class Exchange(val request: ServerRequest, val socket: Socket, val isTls: Boolean, private val output: OutputStream) {
        private var hasContinued = false

        /** The body; a client that waits for 100 Continue gets it first. */
        fun openBody(): InputStream {
            if (request.expectsContinue && !hasContinued) {
                HttpServerWire.writeContinue(output)
                hasContinued = true
            }
            return request.body
        }

        /** Whether the whole body was read, so the next request can follow on the same connection. */
        fun isBodyDone(): Boolean {
            if (request.expectsContinue && !hasContinued) return false
            return request.body.read() < 0
        }
    }

    private val methods: Map<String, (Exchange) -> ServerResponse> = mapOf(
        "POST" to ::respondIpp,
        "GET" to ::respondPage,
        "HEAD" to ::respondPage,
        "OPTIONS" to { _ -> ServerResponse(200, null, ByteArray(0), mapOf("Allow" to ALLOW)) },
    )

    @Synchronized
    fun start(plain: ServerSocket, tls: ServerSocket?) {
        stop()
        ports = ServerPorts(plain.localPort, tls?.localPort)
        listOfNotNull(plain to false, tls?.let { it to true }).forEach { (socket, isTls) ->
            listening += socket
            thread(name = "PcPrint-share-accept", isDaemon = true) { acceptAll(socket, isTls) }
        }
    }

    @Synchronized
    fun stop() {
        listening.forEach { runCatching { it.close() } }
        listening.clear()
    }

    val isRunning: Boolean
        @Synchronized get() = listening.isNotEmpty()

    private fun acceptAll(server: ServerSocket, isTls: Boolean) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                if (server.isClosed) return
                Thread.sleep(ACCEPT_BACKOFF_MS)
                continue
            }
            if (!backend.isLocal(client.inetAddress) || !slots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            pool.execute {
                try {
                    serve(client, isTls)
                } finally {
                    slots.release()
                }
            }
        }
    }

    private fun serve(socket: Socket, isTls: Boolean) = socket.use {
        try {
            socket.soTimeout = IDLE_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), BUFFER)
            val output = BufferedOutputStream(socket.getOutputStream(), BUFFER)
            while (serveOne(socket, input, output, isTls)) Unit
        } catch (e: IOException) {
            // The client went away, waited too long, or sent something that is not HTTP: the connection ends.
        }
    }

    /** Answers one request; false when the connection ends after it. */
    private fun serveOne(socket: Socket, input: InputStream, output: OutputStream, isTls: Boolean): Boolean {
        val request = HttpServerWire.readRequest(input) ?: return false
        val exchange = Exchange(request, socket, isTls, output)
        val response = methods[request.method]?.invoke(exchange) ?: ServerResponse(405, null, ByteArray(0), mapOf("Allow" to ALLOW))
        val keepAlive = request.isKeepAlive && exchange.isBodyDone()
        HttpServerWire.writeResponse(output, response, keepAlive, withBody = request.method != "HEAD")
        return keepAlive
    }

    private fun respondIpp(exchange: Exchange): ServerResponse {
        val request = exchange.request
        val type = request.header("content-type")?.lowercase().orEmpty()
        if (!type.startsWith(IPP_TYPE)) return emptyAnswer(400)
        val printer = backend.printerAt(request.path) ?: return emptyAnswer(404)
        val body = BufferedInputStream(exchange.openBody(), BUFFER)
        val message = try {
            IppCodec.decode(IppCodec.readHead(body))
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            return emptyAnswer(400)
        }
        val socket = exchange.socket
        val context = RequestContext(HostHeaders.hostOf(request.header("host"), socket.localAddress), ports, exchange.isTls, socket.inetAddress, upTime())
        val reply = ipp.handle(message, body, printer, context)
        return ServerResponse(200, IPP_TYPE, IppCodec.encode(reply))
    }

    private fun respondPage(exchange: Exchange): ServerResponse {
        val path = exchange.request.path
        if (path != "/" && backend.printerAt(path) == null) return emptyAnswer(404)
        val rows = backend.printers().map { printer -> printer to stateWordOf(backend.targetAttributes(printer)) }
        return ServerResponse(200, "text/html; charset=utf-8", SharePage.render(rows).toByteArray(Charsets.UTF_8))
    }

    private fun stateWordOf(target: IppGroup?): String {
        target ?: return SharePage.OFFLINE
        return SharePage.STATES[PrinterDescription.parse(target).state] ?: SharePage.OFFLINE
    }

    private fun emptyAnswer(status: Int) = ServerResponse(status, null, ByteArray(0))

    private companion object {
        const val IPP_TYPE = "application/ipp"
        const val ALLOW = "GET, HEAD, OPTIONS, POST"
        const val MAX_CONNECTIONS = 32
        const val IDLE_TIMEOUT_MS = 60_000
        const val ACCEPT_BACKOFF_MS = 200L
        const val BUFFER = 64 * 1024
    }
}

/** The web page of the shared printers (the adminurl of their records): names and states, nothing to change. */
object SharePage {
    const val OFFLINE = "Not answering"

    val STATES: Map<PrinterState, String> = mapOf(
        PrinterState.IDLE to "Ready",
        PrinterState.PROCESSING to "Printing",
        PrinterState.STOPPED to "Stopped",
    )

    fun render(printers: List<Pair<ShareIdentity, String>>): String {
        val rows = printers.joinToString("") { (printer, state) ->
            "<li><b>${escape(printer.name)}</b><br>${escape(printer.model)}<br>${escape(state)}</li>"
        }
        return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\">" +
            "<title>Printers</title></head><body style=\"font-family:sans-serif;margin:24px\"><h1>Printers</h1><ul>$rows</ul></body></html>"
    }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
