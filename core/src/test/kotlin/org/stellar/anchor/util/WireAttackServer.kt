package org.stellar.anchor.util

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A loopback host that answers the fetch with a hand-written HTTP/1.1 stream, so a test controls
 * every byte the client reads. Modeled on `.claude/reports/4247814/ChunkProbe.java`.
 *
 * An endless stream stops after [ENDLESS_LIMIT] bytes and then holds the connection open, so a
 * client without a byte cap fails by timeout instead of taking the test JVM's heap.
 */
internal class WireAttackServer(private val handler: (Socket, WireAttackServer) -> Unit) :
  AutoCloseable {
  companion object {
    const val ENDLESS_LIMIT = 64L * 1024 * 1024
    const val CHUNKED_HEAD =
      "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n"

    /** The report's stream: a chunked answer whose chunk-size line never ends. */
    fun chunkExtension() = WireAttackServer { socket, server ->
      server.readRequest(socket)
      server.streamEndless(socket, CHUNKED_HEAD + "1;", 'a')
    }
  }

  private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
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

  /** Writes [prefix] and then [fill] bytes without end (up to [ENDLESS_LIMIT]), then waits. */
  fun streamEndless(socket: Socket, prefix: String, fill: Char) {
    write(socket, prefix)
    val chunk = ByteArray(65_536) { fill.code.toByte() }
    val out = socket.getOutputStream()
    while (written.get() < ENDLESS_LIMIT) {
      out.write(chunk)
      written.addAndGet(chunk.size.toLong())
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
