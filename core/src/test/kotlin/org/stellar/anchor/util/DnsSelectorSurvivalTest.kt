package org.stellar.anchor.util

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.SimpleResolver
import org.xbill.DNS.TXTRecord
import org.xbill.DNS.Type

/**
 * HackerOne #4295332: dnsjava runs every UDP and TCP query of the process on one static "dnsjava
 * NIO selector" thread. In dnsjava 3.6.5 a TCP write that fails (the nameserver reset the
 * connection while queries were waiting to be written) cancels the key and then calls `interestOps`
 * on it; the `CancelledKeyException` ends the thread and every later lookup in the process waits
 * out its timeout without a packet sent. The trigger below makes the write fail every time: a
 * nameserver that accepts the connection, reads nothing, and resets it while large queries are
 * still queued. A lookup's own query is too small to fill the socket buffers, so the queued queries
 * go through [SimpleResolver] directly; they share the same selector thread.
 *
 * These tests act on a process-wide thread: when one fails on a dnsjava with the defect, the
 * selector of this test JVM is gone and later DNS tests in the same JVM fail too.
 */
class DnsSelectorSurvivalTest {
  private lateinit var healthy: HealthyNameserver

  @BeforeEach
  fun setUp() {
    healthy = HealthyNameserver()
  }

  @AfterEach
  fun tearDown() {
    healthy.close()
  }

  @Test
  fun `test queries waiting to be written fail when the nameserver resets the connection`() {
    val (pending, resetAtNanos) = resetWhileWriting()

    for (future in pending) {
      val ex =
        runCatching { future.get(QUERY_TIMEOUT_SECONDS + 2, TimeUnit.SECONDS) }.exceptionOrNull()
      assertTrue(ex is ExecutionException, "expected the query to fail, got $ex")
      assertTrue(ex!!.cause is IOException, "expected an IOException cause, got ${ex.cause}")
    }
    val afterResetMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - resetAtNanos)
    assertTrue(
      afterResetMs < 2_000,
      "expected the queries to fail on the reset, not on their ${QUERY_TIMEOUT_SECONDS}s " +
        "timeout; took ${afterResetMs}ms",
    )
  }

  @Test
  fun `test a lookup made after the reset still resolves`() {
    awaitAll(resetWhileWriting().first)

    val resolver = BoundedDnsResolver(1_000, healthy.resolver())
    val addresses = resolver.lookup("after-reset.example")

    assertEquals(listOf(HealthyNameserver.ADDRESS), addresses.map { it.hostAddress })
  }

  @Test
  fun `test the selector thread is still alive after the reset and a later lookup`() {
    awaitAll(resetWhileWriting().first)
    assertTrue(selectorAlive(), "the dnsjava NIO selector thread ended after the reset")

    BoundedDnsResolver(1_000, healthy.resolver()).lookup("after-reset.example")
    assertTrue(selectorAlive(), "the dnsjava NIO selector thread ended after a later lookup")
  }

  /**
   * Starts the selector with a healthy lookup, queues [QUERIES] queries of about 57 KiB each on one
   * TCP connection to a server that never reads, waits until the writes are stuck, then resets the
   * connection. Returns the queued queries and the time of the reset.
   */
  private fun resetWhileWriting(): Pair<List<CompletableFuture<Message>>, Long> {
    BoundedDnsResolver(1_000, healthy.resolver()).lookup("before-reset.example")
    assertTrue(selectorAlive(), "the selector thread should run before the reset")

    ServerSocket().use { server ->
      server.receiveBufferSize = 1_024
      server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
      val accepted = CompletableFuture.supplyAsync { server.accept() }

      val stalled =
        SimpleResolver(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort))
      stalled.setTCP(true)
      stalled.timeout = Duration.ofSeconds(QUERY_TIMEOUT_SECONDS)
      val pending =
        (0 until QUERIES).map { stalled.sendAsync(largeQuery(it)).toCompletableFuture() }

      val socket: Socket = accepted.get(5, TimeUnit.SECONDS)
      // let the client fill its send buffer and wait on OP_WRITE
      Thread.sleep(500)
      socket.setSoLinger(true, 0)
      socket.close()
      return pending to System.nanoTime()
    }
  }

  private fun largeQuery(i: Int): Message {
    val query =
      Message.newQuery(Record.newRecord(Name.fromString("big$i.example."), Type.A, DClass.IN))
    val padding = "x".repeat(250)
    repeat(220) {
      query.addRecord(
        TXTRecord(Name.fromString("pad.example."), DClass.IN, 0, padding),
        Section.ADDITIONAL,
      )
    }
    return query
  }

  private fun awaitAll(futures: List<CompletableFuture<Message>>) {
    for (future in futures) {
      runCatching { future.get(QUERY_TIMEOUT_SECONDS + 2, TimeUnit.SECONDS) }
    }
  }

  private fun selectorAlive(): Boolean =
    Thread.getAllStackTraces().keys.any { it.name == "dnsjava NIO selector" && it.isAlive }

  /** A UDP nameserver on the loopback that answers every A query with [ADDRESS]. */
  private class HealthyNameserver : AutoCloseable {
    private val udp = DatagramSocket(0, InetAddress.getLoopbackAddress())

    init {
      Thread { serve() }.apply { isDaemon = true }.start()
    }

    fun resolver(): SimpleResolver {
      val resolver =
        SimpleResolver(InetSocketAddress(InetAddress.getLoopbackAddress(), udp.localPort))
      resolver.timeout = Duration.ofMillis(1_000)
      return resolver
    }

    private fun serve() {
      val buffer = ByteArray(4_096)
      while (!udp.isClosed) {
        try {
          val packet = DatagramPacket(buffer, buffer.size)
          udp.receive(packet)
          val query = Message(buffer.copyOf(packet.length))
          val response = Message(query.header.id)
          response.header.setFlag(Flags.QR.toInt())
          response.header.setFlag(Flags.AA.toInt())
          val question = query.question
          response.addRecord(question, Section.QUESTION)
          if (question.type == Type.A) {
            response.addRecord(
              ARecord(question.name, DClass.IN, 60, InetAddress.getByName(ADDRESS)),
              Section.ANSWER,
            )
          }
          val wire = response.toWire()
          udp.send(DatagramPacket(wire, wire.size, packet.socketAddress))
        } catch (e: Exception) {
          // closed, or a malformed datagram
        }
      }
    }

    override fun close() {
      udp.close()
    }

    companion object {
      const val ADDRESS = "10.0.0.1"
    }
  }

  companion object {
    private const val QUERIES = 40
    private const val QUERY_TIMEOUT_SECONDS = 10L
  }
}
