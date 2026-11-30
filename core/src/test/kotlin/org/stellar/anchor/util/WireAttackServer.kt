package org.stellar.anchor.util

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.tls.HandshakeCertificates

/**
 * A loopback host that answers the fetch with a hand-written HTTP/1.1 stream, so a test controls
 * every byte the client reads. Modeled on `.claude/reports/4247814/ChunkProbe.java`.
 *
 * An endless stream stops after [ENDLESS_LIMIT] bytes and then holds the connection open, so a
 * client without a byte cap fails by timeout instead of taking the test JVM's heap or CPU.
 */
internal class WireAttackServer(
  private val server: ServerSocket = plainServerSocket(),
  private val handler: (Socket, WireAttackServer) -> Unit,
) : AutoCloseable {
  companion object {
    // Four times the cap. Larger is not needed to show the cap acts, and without the cap okio
    // scans buffered chunk-size digits one by one (quadratic), so a big stream would hang a test
    // that should fail.
    const val ENDLESS_LIMIT = 4L * 1024 * 1024
    const val CHUNKED_HEAD =
      "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n"

    fun plainServerSocket() = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    /** A TLS server socket whose certificate [certs] holds; the handshake runs on first I/O. */
    fun tlsServerSocket(certs: HandshakeCertificates): ServerSocket =
      certs
        .sslContext()
        .serverSocketFactory
        .createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    /** The report's stream: a chunked answer whose chunk-size line never ends. */
    fun chunkExtension(socket: ServerSocket = plainServerSocket()) =
      WireAttackServer(socket) { client, server ->
        server.readRequest(client)
        server.streamEndless(client, CHUNKED_HEAD + "1;", 'a')
      }

    /** A chunked answer whose chunk size is endless hexadecimal digits (no `;`, no CRLF). */
    fun chunkDigits() = WireAttackServer { socket, server ->
      server.readRequest(socket)
      server.streamEndless(socket, CHUNKED_HEAD, 'a')
    }

    /** A valid chunk and the last chunk, then a trailer line that never ends. */
    fun trailerLine() = WireAttackServer { socket, server ->
      server.readRequest(socket)
      server.streamEndless(socket, CHUNKED_HEAD + "5\r\nhello\r\n0\r\nX-Trailer: ", 'a')
    }

    /** A status line, then a header line that never ends. */
    fun headerLine() = WireAttackServer { socket, server ->
      server.readRequest(socket)
      server.streamEndless(socket, "HTTP/1.1 200 OK\r\nX-Pad: ", 'a')
    }
  }

  private val sockets = mutableListOf<Socket>()

  /** Connections accepted so far. */
  val accepted = AtomicInteger()

  /** Bytes the server wrote to clients so far. */
  val written = AtomicLong()

  val port: Int
    get() = server.localPort

  init {
    val acceptor = Thread {
      try {
        while (true) {
          val socket = server.accept()
          synchronized(sockets) { sockets.add(socket) }
          accepted.incrementAndGet()
          val worker = Thread {
            try {
              handler(socket, this)
            } catch (_: IOException) {} finally {
              runCatching { socket.close() }
            }
          }
          worker.isDaemon = true
          worker.start()
        }
      } catch (_: IOException) {}
    }
    acceptor.isDaemon = true
    acceptor.start()
  }

  /** Reads the request head (up to the blank line) and returns it. */
  fun readRequest(socket: Socket): String {
    val head = StringBuilder()
    val input = socket.getInputStream()
    while (!head.endsWith("\r\n\r\n")) {
      val b = input.read()
      if (b < 0) break
      head.append(b.toChar())
    }
    return head.toString()
  }

  fun write(socket: Socket, text: String) {
    val bytes = text.toByteArray(Charsets.ISO_8859_1)
    socket.getOutputStream().write(bytes)
    socket.getOutputStream().flush()
    written.addAndGet(bytes.size.toLong())
  }

  /**
   * Writes [prefix] and then [fill] bytes without end (up to [ENDLESS_LIMIT] for this connection),
   * then waits.
   */
  fun streamEndless(socket: Socket, prefix: String, fill: Char) {
    write(socket, prefix)
    val chunk = ByteArray(65_536) { fill.code.toByte() }
    val out = socket.getOutputStream()
    var sent = prefix.length.toLong()
    while (sent < ENDLESS_LIMIT) {
      out.write(chunk)
      written.addAndGet(chunk.size.toLong())
      sent += chunk.size
    }
    out.flush()
    // hold the connection until the client or the test closes it
    socket.soTimeout = 5_000
    runCatching { socket.getInputStream().read() }
  }

  override fun close() {
    runCatching { server.close() }
    synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
  }
}
