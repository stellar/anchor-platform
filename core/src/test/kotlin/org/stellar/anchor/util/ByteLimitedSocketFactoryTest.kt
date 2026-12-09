package org.stellar.anchor.util

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class ByteLimitedSocketFactoryTest {
  companion object {
    const val LIMIT = 1_048_576
    const val LIMIT_MESSAGE = "Response exceeds the connection byte limit of 1048576 bytes"
  }

  private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
  private val server = ServerSocket(0, 50, loopback)
  private val accepted = mutableListOf<Socket>()
  private val sockets = mutableListOf<Socket>()
  private val factory = ByteLimitedSocketFactory()

  @AfterEach
  fun tearDown() {
    sockets.forEach { runCatching { it.close() } }
    synchronized(accepted) { accepted.forEach { runCatching { it.close() } } }
    runCatching { server.close() }
  }

  /** Accepts one connection and runs [handler] on it in a daemon thread. */
  private fun serve(handler: (Socket) -> Unit) {
    val thread = Thread {
      try {
        val socket = server.accept()
        synchronized(accepted) { accepted.add(socket) }
        handler(socket)
      } catch (_: IOException) {}
    }
    thread.isDaemon = true
    thread.start()
  }

  private fun serveBytes(count: Int, closeAfter: Boolean) {
    serve { socket ->
      val chunk = ByteArray(65_536) { 'a'.code.toByte() }
      var left = count
      val out = socket.getOutputStream()
      while (left > 0) {
        val n = minOf(left, chunk.size)
        out.write(chunk, 0, n)
        left -= n
      }
      out.flush()
      if (closeAfter) socket.close() else Thread.sleep(10_000)
    }
  }

  private fun connect(): Socket =
    factory.createSocket("127.0.0.1", server.localPort).also { track(it) }

  // A read that should have thrown must fail the test, not hang it.
  private fun track(socket: Socket) {
    socket.soTimeout = 3_000
    sockets.add(socket)
  }

  /** Reads with [bufferSize] reads until an exception or end of stream. */
  private fun readUntilEnd(input: InputStream, bufferSize: Int): Pair<Long, IOException?> {
    val buffer = ByteArray(bufferSize)
    var delivered = 0L
    while (true) {
      val n =
        try {
          input.read(buffer, 0, buffer.size)
        } catch (e: IOException) {
          return Pair(delivered, e)
        }
      if (n < 0) return Pair(delivered, null)
      delivered += n
    }
  }

  // CDWIRE-14
  @Test
  fun `bulk read delivers exactly the limit and then throws`() {
    serveBytes(LIMIT + 1, closeAfter = false)
    val (delivered, error) = readUntilEnd(connect().getInputStream(), 65_536)
    assertEquals(LIMIT.toLong(), delivered)
    assertEquals(LIMIT_MESSAGE, error?.message)
  }

  // CDWIRE-14, exactly the limit sent and the host closes
  @Test
  fun `bulk read of exactly the limit then end of stream throws nothing`() {
    serveBytes(LIMIT, closeAfter = true)
    val (delivered, error) = readUntilEnd(connect().getInputStream(), 65_536)
    assertEquals(LIMIT.toLong(), delivered)
    assertEquals(null, error)
  }

  // CDWIRE-15
  @Test
  fun `single byte read delivers exactly the limit and then throws`() {
    serveBytes(LIMIT + 1, closeAfter = false)
    val input = connect().getInputStream()
    var delivered = 0
    var error: IOException? = null
    try {
      while (input.read() >= 0) delivered++
    } catch (e: IOException) {
      error = e
    }
    assertEquals(LIMIT, delivered)
    assertEquals(LIMIT_MESSAGE, error?.message)
  }

  // CDWIRE-16
  @Test
  fun `skip counts toward the limit`() {
    serveBytes(LIMIT + 2, closeAfter = false)
    val input = connect().getInputStream()
    var skipped = 0L
    while (skipped < LIMIT) skipped += input.skip(LIMIT - skipped)
    assertEquals(LIMIT.toLong(), skipped)
    assertEquals(LIMIT_MESSAGE, assertThrows(IOException::class.java) { input.skip(1) }.message)
    assertEquals(LIMIT_MESSAGE, assertThrows(IOException::class.java) { input.read() }.message)
  }

  // CDWIRE-17, single-byte write path
  @Test
  fun `a single byte write restarts the count`() {
    assertWriteRestartsCount { it.write(1) }
  }

  // CDWIRE-17, bulk write path (the one OkHttp uses for a request)
  @Test
  fun `a bulk write restarts the count`() {
    assertWriteRestartsCount { it.write(ByteArray(16) { 'g'.code.toByte() }, 0, 16) }
  }

  private fun assertWriteRestartsCount(write: (OutputStream) -> Unit) {
    val firstRead = CountDownLatch(1)
    serve { socket ->
      val chunk = ByteArray(65_536) { 'a'.code.toByte() }
      val out = socket.getOutputStream()
      repeat(LIMIT / chunk.size) { out.write(chunk) }
      out.flush()
      // wait for the client's request byte, then send a second full budget
      socket.getInputStream().read()
      firstRead.countDown()
      repeat(LIMIT / chunk.size) { out.write(chunk) }
      out.flush()
      Thread.sleep(10_000)
    }
    val socket = connect()
    val input = socket.getInputStream()
    val buffer = ByteArray(65_536)
    var total = 0L
    while (total < LIMIT) total +=
      input.read(buffer, 0, minOf(buffer.size.toLong(), LIMIT - total).toInt())
    assertEquals(LIMIT.toLong(), total)

    write(socket.getOutputStream())
    socket.getOutputStream().flush()
    assertTrue(firstRead.await(5, TimeUnit.SECONDS))

    var second = 0L
    while (second < LIMIT) second +=
      input.read(buffer, 0, minOf(buffer.size.toLong(), LIMIT - second).toInt())
    assertEquals(LIMIT.toLong(), second)
  }

  // CDWIRE-18: each socket of one factory has its own budget
  @Test
  fun `two sockets of one factory do not share a budget`() {
    serveBytes(LIMIT + 1, closeAfter = false)
    serveBytes(LIMIT + 1, closeAfter = false)
    val a = connect()
    val b = connect()
    val buffer = ByteArray(65_536)

    // A spends its whole budget and stops there.
    var fromA = 0L
    while (fromA < LIMIT) fromA +=
      a.getInputStream().read(buffer, 0, minOf(buffer.size.toLong(), LIMIT - fromA).toInt())
    assertEquals(LIMIT.toLong(), fromA)

    // B reads its own full budget without an exception, although A has spent A's.
    var fromB = 0L
    while (fromB < LIMIT) fromB +=
      b.getInputStream().read(buffer, 0, minOf(buffer.size.toLong(), LIMIT - fromB).toInt())
    assertEquals(LIMIT.toLong(), fromB)

    // A write on B restarts B's count only: A is still at its limit.
    b.getOutputStream().write(1)
    b.getOutputStream().flush()
    assertEquals(
      LIMIT_MESSAGE,
      assertThrows(IOException::class.java) { a.getInputStream().read(buffer) }.message,
    )
  }

  // Edge case: every createSocket overload returns a limited socket
  @Test
  fun `every createSocket overload returns a limited socket`() {
    val port = server.localPort
    val creators: List<() -> Socket> =
      listOf(
        { factory.createSocket("127.0.0.1", port) },
        { factory.createSocket(loopback, port) },
        { factory.createSocket("127.0.0.1", port, loopback, 0) },
        { factory.createSocket(loopback, port, loopback, 0) },
        { factory.createSocket().also { it.connect(java.net.InetSocketAddress(loopback, port)) } },
      )
    for (create in creators) {
      serveBytes(LIMIT + 1, closeAfter = false)
      val socket = create().also { track(it) }
      val (delivered, error) = readUntilEnd(socket.getInputStream(), 65_536)
      assertEquals(LIMIT.toLong(), delivered)
      assertEquals(LIMIT_MESSAGE, error?.message)
      socket.close()
    }
  }
}
