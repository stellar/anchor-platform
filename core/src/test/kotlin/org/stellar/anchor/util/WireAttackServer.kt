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

    const val SMALL_BODY = "SIGNING_KEY=\"bar\"\n"

    /**
     * A valid chunked answer of exactly [wireBytes] bytes on the wire: the status line and headers,
     * one chunk holding [body], and the last chunk, with a chunk extension as padding.
     */
    fun chunkedResponse(wireBytes: Int, body: String = SMALL_BODY): String {
      val hex = Integer.toHexString(body.length)
      val tail = "\r\n$body\r\n0\r\n\r\n"
      val fixed = CHUNKED_HEAD.length + hex.length + ";pad=".length + tail.length
      require(wireBytes >= fixed) { "wire size $wireBytes is below the minimum $fixed" }
      return CHUNKED_HEAD + hex + ";pad=" + "x".repeat(wireBytes - fixed) + tail
    }

    /** One valid answer of exactly [wireBytes] bytes, then the connection stays open. */
    fun exactChunked(wireBytes: Int) = WireAttackServer { client, server ->
      server.readRequest(client)
      server.write(client, chunkedResponse(wireBytes))
      server.holdOpen(client)
    }

    /** Answers [requests] requests on one connection, each with a valid answer of [wireBytes]. */
    fun keepAlive(wireBytes: Int, requests: Int) = WireAttackServer { client, server ->
      repeat(requests) {
        if (server.readRequest(client).isNotEmpty()) {
          server.write(client, chunkedResponse(wireBytes))
        }
      }
      server.holdOpen(client)
    }

    /** A valid stellar.toml [body], chunked or with a Content-Length. */
    fun fixedBody(body: String, chunked: Boolean) = WireAttackServer { client, server ->
      server.readRequest(client)
      if (chunked) {
        server.write(
          client,
          CHUNKED_HEAD + Integer.toHexString(body.length) + "\r\n" + body + "\r\n0\r\n\r\n",
        )
      } else {
        server.write(
          client,
          "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\n\r\n$body",
        )
      }
      server.holdOpen(client)
    }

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
    // A TLS ClientHello (https attempt against this plain host) ends the connection at once, as a
    // plain-HTTP server that does not speak TLS would, instead of waiting for a request.
    val first = input.read()
    if (first == 0x16) throw IOException("TLS handshake sent to a plain-HTTP host")
    if (first >= 0) head.append(first.toChar())
    while (first >= 0 && !head.endsWith("\r\n\r\n")) {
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
    holdOpen(socket)
  }

  /** Holds the connection until the client or the test closes it. */
  fun holdOpen(socket: Socket) {
    socket.soTimeout = 5_000
    runCatching { socket.getInputStream().read() }
  }

  /**
   * Closes the listener and every connection. A TLS socket blocked in a write holds the lock its
   * own `close()` needs, so each close runs on a daemon thread and is waited for at most a second:
   * a failing test must end, not hang in teardown.
   */
  override fun close() {
    runCatching { server.close() }
    val open = synchronized(sockets) { sockets.toList() }
    val closers =
      open.map { socket ->
        Thread { runCatching { socket.close() } }
          .also {
            it.isDaemon = true
            it.start()
          }
      }
    closers.forEach { it.join(1_000) }
  }
}
