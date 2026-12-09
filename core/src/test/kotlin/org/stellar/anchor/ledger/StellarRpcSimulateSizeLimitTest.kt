package org.stellar.anchor.ledger

import io.mockk.every
import io.mockk.mockk
import java.lang.management.ManagementFactory
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.stellar.anchor.config.RpcAuthConfig
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.sdk.Account
import org.stellar.sdk.KeyPair
import org.stellar.sdk.Network
import org.stellar.sdk.StrKey
import org.stellar.sdk.Transaction
import org.stellar.sdk.TransactionBuilder
import org.stellar.sdk.operations.InvokeHostFunctionOperation

/**
 * The simulateTransaction answer is held to 1 MiB (ANCHOR-1605, HackerOne #4254022). Real HTTP
 * against a MockWebServer, as LedgerResponseSizeLimitTest: the SDK wraps the refusal, so the tests
 * look for it in the cause chain.
 */
internal class StellarRpcSimulateSizeLimitTest {
  companion object {
    private const val ONE_MIB = 1024L * 1024
    private const val SIXTEEN_MIB = 16L * 1024 * 1024
    // The answer of the report: 14,394,408 bytes of diagnostic events for a 2.3 KB request.
    private const val REPORTED_ANSWER = 14_394_408L
  }

  private lateinit var server: MockWebServer

  @BeforeEach
  fun start() {
    server = MockWebServer()
    server.start()
  }

  @AfterEach
  fun stop() {
    server.shutdown()
  }

  private fun url() = server.url("/").toString()

  private val simulateJson =
    """{"jsonrpc":"2.0","id":"1","result":{"latestLedger":100,"minResourceFee":"100",
      "events":[],"transactionData":"AAAA","results":[]}}"""
      .replace("\n", "")

  /** [json] followed by spaces so the body is exactly [size] bytes. */
  private fun padded(json: String, size: Long): String {
    check(json.length <= size) { "fixture is larger than the size" }
    return json + " ".repeat((size - json.length).toInt())
  }

  private fun declared(body: String) = MockResponse().setBody(Buffer().writeUtf8(body))

  private fun chunked(body: String) = MockResponse().setChunkedBody(Buffer().writeUtf8(body), 4096)

  private fun transaction(): Transaction {
    val source = KeyPair.random().accountId
    val operation =
      InvokeHostFunctionOperation.invokeContractFunctionOperationBuilder(
          StrKey.encodeContract(ByteArray(32)),
          "web_auth_verify",
          listOf(),
        )
        .sourceAccount(source)
        .build()
    return TransactionBuilder(Account(source, 0L), Network.TESTNET)
      .setBaseFee(Transaction.MIN_BASE_FEE)
      .addOperation(operation)
      .setTimeout(300)
      .build()
  }

  private fun assertRefused(rpc: StellarRpc, limit: Long, message: String) {
    val ex = assertThrows<RuntimeException>(message) { rpc.simulateTransaction(transaction()) }
    val refusal = ResponseSizeLimitInterceptor.findRefusal(ex)
    assertNotNull(refusal, message)
    assertEquals(limit, refusal!!.limit, message)
  }

  private val latestLedgerJson =
    """{"jsonrpc":"2.0","id":"1","result":{"id":"abc","protocolVersion":22,"sequence":100}}"""

  /** Another call keeps the 16 MiB limit: 2 MiB is read, 16 MiB + 1 is refused (S45SIM-13). */
  private fun assertOtherCallsKeepTheConfiguredLimit(rpc: StellarRpc, message: String) {
    server.enqueue(declared(padded(latestLedgerJson, 2 * ONE_MIB)))
    assertEquals(100, rpc.getLatestLedger().sequence.toInt(), "$message 2 MiB")
    server.takeRequest()

    server.enqueue(declared(padded(latestLedgerJson, SIXTEEN_MIB + 1)))
    val ex = assertThrows<RuntimeException>("$message 16 MiB + 1") { rpc.getLatestLedger() }
    assertEquals(
      SIXTEEN_MIB,
      ResponseSizeLimitInterceptor.findRefusal(ex)!!.limit,
      "$message 16 MiB + 1",
    )
    server.takeRequest()
  }

  private fun configFor(
    authType: RpcAuthConfig.RpcAuthType,
    maxBytes: Long,
  ): Pair<StellarNetworkConfig, SecretConfig> {
    val config = mockk<StellarNetworkConfig>()
    val secret = mockk<SecretConfig>()
    val rpcAuth = mockk<RpcAuthConfig>()
    every { config.rpcAuth } returns rpcAuth
    every { rpcAuth.type } returns authType
    every { rpcAuth.headerConfig } returns RpcAuthConfig.HeaderConfig("X-Rpc-Key")
    every { secret.rpcAuthSecret } returns "token-1605"
    every { config.rpcUrl } returns url()
    every { config.maxResponseBytes } returns maxBytes
    return config to secret
  }

  // S45SIM-01
  @Test
  fun `simulateTransaction refuses the 14 MB answer of the report without holding it`() {
    val rpc = StellarRpc(url())
    // Warm up, so the class loading of the first call is not counted.
    server.enqueue(declared(simulateJson))
    rpc.simulateTransaction(transaction())

    val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val thread = Thread.currentThread().id
    server.enqueue(declared(padded(simulateJson, REPORTED_ANSWER)))
    val before = mx.getThreadAllocatedBytes(thread)
    assertRefused(rpc, ONE_MIB, "14 MB answer")
    val allocated = mx.getThreadAllocatedBytes(thread) - before

    // Reading the answer takes about 70 MiB; refusing it takes the headers.
    assertTrue(allocated < 4L * 1024 * 1024, "allocated $allocated bytes on the calling thread")
  }

  // S45SIM-02: boundary, declared and chunked
  @Test
  fun `simulateTransaction accepts an answer of exactly 1 MiB, declared and chunked`() {
    val rpc = StellarRpc(url())
    for ((kind, response) in
      listOf(
        "declared" to declared(padded(simulateJson, ONE_MIB)),
        "chunked" to chunked(padded(simulateJson, ONE_MIB)),
      )) {
      server.enqueue(response)
      val answer = rpc.simulateTransaction(transaction())
      assertEquals(100L, answer.latestLedger, kind)
      assertEquals(100L, answer.minResourceFee, kind)
    }
  }

  // S45SIM-03
  @Test
  fun `simulateTransaction refuses a declared answer one byte over 1 MiB`() {
    server.enqueue(declared(padded(simulateJson, ONE_MIB + 1)))
    assertRefused(StellarRpc(url()), ONE_MIB, "declared 1 MiB + 1")
  }

  // S45SIM-04
  @Test
  fun `simulateTransaction refuses a chunked answer that outgrows 1 MiB`() {
    server.enqueue(chunked(padded(simulateJson, ONE_MIB + 1)))
    assertRefused(StellarRpc(url()), ONE_MIB, "chunked 1 MiB + 1")
  }

  // S45SIM-09, S45SIM-10, S45SIM-13: the limit on the config paths, the header on the call, and
  // the other calls keeping the 16 MiB limit
  @Test
  fun `StellarRpc built from the config limits simulateTransaction at 1 MiB for NONE and HEADER`() {
    for (authType in listOf(RpcAuthConfig.RpcAuthType.NONE, RpcAuthConfig.RpcAuthType.HEADER)) {
      val (config, secret) = configFor(authType, SIXTEEN_MIB)
      val rpc = StellarRpc(config, secret)

      server.enqueue(declared(padded(simulateJson, ONE_MIB)))
      rpc.simulateTransaction(transaction())
      val request = server.takeRequest()
      if (authType == RpcAuthConfig.RpcAuthType.HEADER) {
        assertEquals("token-1605", request.getHeader("X-Rpc-Key"), "$authType header")
      } else {
        assertEquals(null, request.getHeader("X-Rpc-Key"), "$authType header")
      }

      server.enqueue(declared(padded(simulateJson, ONE_MIB + 1)))
      assertRefused(rpc, ONE_MIB, "$authType over the limit")
      server.takeRequest() // the refused call's request, so the queue holds only the next calls

      assertOtherCallsKeepTheConfiguredLimit(rpc, "$authType")
    }
  }

  // S45SIM-11, S45SIM-13: built from the URL alone
  @Test
  fun `StellarRpc built from the URL limits simulateTransaction at 1 MiB and keeps 16 MiB for the rest`() {
    val rpc = StellarRpc(url())
    server.enqueue(declared(padded(simulateJson, ONE_MIB + 1)))
    assertRefused(rpc, ONE_MIB, "url only")
    server.takeRequest()
    assertOtherCallsKeepTheConfiguredLimit(rpc, "url only")
  }

  // S45SIM-12: the smaller configured limit wins, on every construction path
  @Test
  fun `a configured limit below 1 MiB applies to simulateTransaction`() {
    val small = 4096L
    val rpcs =
      listOf(
        "url" to StellarRpc(url(), small),
        "none" to
          configFor(RpcAuthConfig.RpcAuthType.NONE, small).let { (c, s) -> StellarRpc(c, s) },
        "header" to
          configFor(RpcAuthConfig.RpcAuthType.HEADER, small).let { (c, s) -> StellarRpc(c, s) },
      )
    for ((kind, rpc) in rpcs) {
      server.enqueue(declared(padded(simulateJson, small)))
      rpc.simulateTransaction(transaction())

      server.enqueue(declared(padded(simulateJson, small + 1)))
      assertRefused(rpc, small, "$kind over the configured limit")
    }
  }
}
