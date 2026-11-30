package org.stellar.anchor.util

import java.io.IOException
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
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
}
