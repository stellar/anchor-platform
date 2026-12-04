package org.stellar.anchor.util

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class ClientDomainByteCapTest {
  companion object {
    const val LIMIT_MESSAGE = "Response exceeds the connection byte limit of 1048576 bytes"
    const val CALL_TIMEOUT_MS = 1_000L

    fun fetchClient(field: String): OkHttpClient {
      val f = ClientDomainHelper::class.java.getDeclaredField(field)
      f.isAccessible = true
      return f.get(null) as OkHttpClient
    }

    const val LIMIT_BYTES = 1_048_576L

    /**
     * True when the failure was stopped by one of the two bounds: this cap's message, or OkHttp's
     * own line limit (`\n not found: limit=N`) with N no larger than the cap.
     */
    fun stoppedWithinBound(error: Throwable): Boolean {
      if (chainContains(error, LIMIT_MESSAGE)) return true
      val limits =
        generateSequence(error) { it.cause }
          .mapNotNull { Regex("not found: limit=(\\d+)").find(it.message ?: "") }
          .map { it.groupValues[1].toLong() }
      return limits.any { it in 1..LIMIT_BYTES }
    }

    /** True when [message] appears in the message of [error] or any of its causes. */
    fun chainContains(error: Throwable, message: String): Boolean =
      generateSequence(error) { it.cause }.any { it.message?.contains(message) == true }
  }

  private val servers = mutableListOf<WireAttackServer>()

  @AfterEach
  fun tearDown() {
    servers.forEach { runCatching { it.close() } }
  }

  private fun host(server: WireAttackServer): WireAttackServer {
    servers.add(server)
    return server
  }

  private fun url(server: WireAttackServer) =
    "http://127.0.0.1:${server.port}/.well-known/stellar.toml"

  // CDWIRE-01
  @Test
  fun `both client_domain fetch clients carry the byte-limiting socket factory`() {
    for (field in listOf("FETCH_CLIENT", "PUBLIC_FETCH_CLIENT")) {
      val factory = fetchClient(field).socketFactory
      assertTrue(factory is ByteLimitedSocketFactory, "$field uses ${factory.javaClass.name}")
    }
  }

  // CDWIRE-02
  @Test
  fun `an endless chunk-size line with an extension is cut at the byte limit`() {
    val server = host(WireAttackServer.chunkExtension())
    val client = OkHttpUtil.buildClient(Dns.SYSTEM, CALL_TIMEOUT_MS)

    val started = System.nanoTime()
    val error = assertThrows(IOException::class.java) { Sep1Helper.readToml(url(server), client) }
    val elapsedMs = (System.nanoTime() - started) / 1_000_000

    assertTrue(chainContains(error, LIMIT_MESSAGE), "cause chain: ${error.stackTraceToString()}")
    assertTrue(
      elapsedMs < CALL_TIMEOUT_MS,
      "ended after $elapsedMs ms, not before the call timeout"
    )
  }

  /** Fetches from [server] with the production builder; returns the failure and the elapsed ms. */
  private fun failedFetch(server: WireAttackServer): Pair<IOException, Long> {
    val client = OkHttpUtil.buildClient(Dns.SYSTEM, CALL_TIMEOUT_MS)
    val started = System.nanoTime()
    val error = assertThrows(IOException::class.java) { Sep1Helper.readToml(url(server), client) }
    return Pair(error, (System.nanoTime() - started) / 1_000_000)
  }

  // CDWIRE-03
  @Test
  fun `an endless run of chunk-size digits is cut at the byte limit`() {
    val (error, elapsedMs) = failedFetch(host(WireAttackServer.chunkDigits()))
    assertTrue(chainContains(error, LIMIT_MESSAGE), "cause chain: ${error.stackTraceToString()}")
    assertTrue(elapsedMs < CALL_TIMEOUT_MS, "ended after $elapsedMs ms")
  }

  // CDWIRE-04: OkHttp's own 256 KiB header limit reads the trailer, so either bound may stop it
  @Test
  fun `an endless trailer line is stopped within the byte limit`() {
    val (error, elapsedMs) = failedFetch(host(WireAttackServer.trailerLine()))
    assertTrue(stoppedWithinBound(error), "cause chain: ${error.stackTraceToString()}")
    assertTrue(elapsedMs < CALL_TIMEOUT_MS, "ended after $elapsedMs ms")
  }

  // CDWIRE-05
  @Test
  fun `an endless header line is stopped within the byte limit`() {
    val (error, elapsedMs) = failedFetch(host(WireAttackServer.headerLine()))
    assertTrue(stoppedWithinBound(error), "cause chain: ${error.stackTraceToString()}")
    assertTrue(elapsedMs < CALL_TIMEOUT_MS, "ended after $elapsedMs ms")
  }

  // CDWIRE-06
  @Test
  fun `the report's stream inside TLS is cut at the byte limit`() {
    val held = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
    val serverCerts = HandshakeCertificates.Builder().heldCertificate(held).build()
    val clientCerts =
      HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
    val server =
      host(WireAttackServer.chunkExtension(WireAttackServer.tlsServerSocket(serverCerts)))
    // newBuilder() keeps the production builder's socket factory and only adds the test trust store
    val client =
      OkHttpUtil.buildClient(Dns.SYSTEM, CALL_TIMEOUT_MS)
        .newBuilder()
        .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
        .build()

    val started = System.nanoTime()
    val error =
      assertThrows(IOException::class.java) {
        Sep1Helper.readToml(url(server).replace("http://", "https://"), client)
      }
    val elapsedMs = (System.nanoTime() - started) / 1_000_000

    assertTrue(chainContains(error, LIMIT_MESSAGE), "cause chain: ${error.stackTraceToString()}")
    assertTrue(elapsedMs < CALL_TIMEOUT_MS, "ended after $elapsedMs ms")
  }

  // CDWIRE-07
  @Test
  fun `eight concurrent attacker fetches all fail at the byte limit and none by timeout`() {
    val server = host(WireAttackServer.chunkExtension())
    val client = OkHttpUtil.buildClient(Dns.SYSTEM, CALL_TIMEOUT_MS)
    val pool = Executors.newFixedThreadPool(8)
    try {
      val ready = java.util.concurrent.CyclicBarrier(8)
      val results =
        pool
          .invokeAll(
            List(8) {
              Callable {
                ready.await(5, TimeUnit.SECONDS)
                runCatching { Sep1Helper.readToml(url(server), client) }.exceptionOrNull()
              }
            }
          )
          .map { it.get(10, TimeUnit.SECONDS) }

      assertEquals(8, results.size)
      results.forEachIndexed { i, error ->
        assertTrue(error != null, "fetch $i did not fail")
        assertTrue(
          chainContains(error!!, LIMIT_MESSAGE),
          "fetch $i cause chain: ${error.stackTraceToString()}"
        )
      }
    } finally {
      pool.shutdownNow()
    }
  }

  private fun tomlOf(server: WireAttackServer, client: OkHttpClient = fetchOnlyClient()) =
    Sep1Helper.readToml(url(server), client)

  private fun fetchOnlyClient() = OkHttpUtil.buildClient(Dns.SYSTEM, 5_000)

  // CDWIRE-08
  @Test
  fun `a valid response of exactly the limit on the wire is returned`() {
    val server = host(WireAttackServer.exactChunked(LIMIT_BYTES.toInt()))
    assertEquals("bar", tomlOf(server).getString("FOO"))
    assertEquals(LIMIT_BYTES, server.written.get())
  }

  // CDWIRE-09
  @Test
  fun `a valid response one byte over the limit on the wire fails at the byte limit`() {
    val server = host(WireAttackServer.exactChunked(LIMIT_BYTES.toInt() + 1))
    val error = assertThrows(IOException::class.java) { tomlOf(server) }
    assertTrue(chainContains(error, LIMIT_MESSAGE), "cause chain: ${error.stackTraceToString()}")
    assertEquals(LIMIT_BYTES + 1, server.written.get())
  }

  // CDWIRE-10
  @Test
  fun `a reused connection gets a fresh budget for each request`() {
    val server = host(WireAttackServer.keepAlive(wireBytes = 600_000, requests = 2))
    val client = fetchOnlyClient()
    assertEquals("bar", tomlOf(server, client).getString("FOO"))
    assertEquals("bar", tomlOf(server, client).getString("FOO"))
    assertEquals(1, server.accepted.get(), "both fetches must use one connection")
    assertEquals(1_200_000L, server.written.get())
  }

  // CDWIRE-12
  @Test
  fun `a 100 KiB stellar toml is returned unchanged with and without chunked encoding`() {
    val valueLength = 100 * 1024 - "FOO=\"\"\n".length
    val body = "FOO=\"" + "a".repeat(valueLength) + "\"\n"
    assertEquals(100 * 1024, body.length)
    for (chunked in listOf(true, false)) {
      val server = host(WireAttackServer.fixedBody(body, chunked))
      assertEquals("a".repeat(valueLength), tomlOf(server).getString("FOO"), "chunked=$chunked")
    }
  }
}
