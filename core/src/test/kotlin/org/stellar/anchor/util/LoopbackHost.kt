package org.stellar.anchor.util

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A raw TCP host on loopback that stands in for an attacker-controlled or honest client_domain host
 * without any TLS material.
 *
 * A TLS ClientHello (first byte 0x16) is closed at once in the modes that answer plain HTTP, so the
 * `https://` attempt of a non-public fetch fails and the `http://` retry reaches the mode's
 * behavior. [Mode.TARPIT] never answers and never closes, TLS or not.
 *
 * `accepted` counts every connection; `ended` counts connections whose handler has finished, which
 * for the keep-alive and tarpit modes means the client closed its side (end-of-stream or reset).
 */
internal class LoopbackHost(
  private val mode: Mode,
  private val responseDelayMs: Long = 0,
  private val signingKey: String = "",
) : AutoCloseable {

  enum class Mode {
    /** Reads the request, then closes without answering (the report's failing host). */
    CLOSE_AFTER_REQUEST,
    /** Answers a valid stellar.toml and keeps the connection open (HTTP/1.1 keep-alive). */
    TOML_KEEP_ALIVE,
    /** Answers a stellar.toml without SIGNING_KEY and keeps the connection open. */
    TOML_WITHOUT_KEY,
    /** Never answers and never closes. */
    TARPIT,
  }

  private val server = ServerSocket(0, 256, InetAddress.getByName("127.0.0.1"))
  private val sockets = CopyOnWriteArrayList<Socket>()
  private val acceptedCount = AtomicInteger()
  private val endedCount = AtomicInteger()

  val port: Int
    get() = server.localPort

  val accepted: Int
    get() = acceptedCount.get()

  val ended: Int
    get() = endedCount.get()

  init {
    daemon("loopback-host-accept") {
      while (!server.isClosed) {
        val socket =
          try {
            server.accept()
          } catch (e: Exception) {
            return@daemon
          }
        sockets.add(socket)
        acceptedCount.incrementAndGet()
        daemon("loopback-host-conn") { handle(socket) }
      }
    }
  }

  /** True once every accepted connection has ended, polling for at most [timeoutMs]. */
  fun awaitAllEnded(timeoutMs: Long): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
      if (ended == accepted) return true
      Thread.sleep(10)
    }
    return ended == accepted
  }

  private fun handle(socket: Socket) {
    try {
      val input = socket.getInputStream()
      val buffer = ByteArray(4096)
      val n = input.read(buffer)
      if (n <= 0) return
      val isTls = buffer[0] == 0x16.toByte()
      when (mode) {
        Mode.TARPIT -> drain(input)
        Mode.CLOSE_AFTER_REQUEST -> return
        Mode.TOML_KEEP_ALIVE,
        Mode.TOML_WITHOUT_KEY -> {
          if (isTls) return
          if (responseDelayMs > 0) Thread.sleep(responseDelayMs)
          val body =
            if (mode == Mode.TOML_KEEP_ALIVE) "SIGNING_KEY=\"$signingKey\"\n" else "FOO=\"bar\"\n"
          val response =
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\n\r\n$body"
          socket.getOutputStream().write(response.toByteArray())
          socket.getOutputStream().flush()
          drain(input)
        }
      }
    } catch (e: Exception) {
      // The client closing or resetting the connection ends the handler.
    } finally {
      try {
        socket.close()
      } catch (e: Exception) {}
      sockets.remove(socket)
      endedCount.incrementAndGet()
    }
  }

  private fun drain(input: java.io.InputStream) {
    val buffer = ByteArray(4096)
    while (input.read(buffer) >= 0) {}
  }

  override fun close() {
    try {
      server.close()
    } catch (e: Exception) {}
    sockets.forEach {
      try {
        it.close()
      } catch (e: Exception) {}
    }
  }

  private fun daemon(name: String, block: () -> Unit) {
    val thread = Thread(block, name)
    thread.isDaemon = true
    thread.start()
  }
}
