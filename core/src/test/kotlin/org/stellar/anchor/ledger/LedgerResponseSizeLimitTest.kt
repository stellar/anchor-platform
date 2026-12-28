package org.stellar.anchor.ledger

import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.api.exception.LedgerException
import org.stellar.anchor.api.exception.LedgerResponseTooLargeException
import org.stellar.anchor.config.RpcAuthConfig
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.sdk.Asset
import org.stellar.sdk.KeyPair
import org.stellar.sdk.Network
import org.stellar.sdk.TOID
import org.stellar.sdk.TransactionBuilder
import org.stellar.sdk.operations.PaymentOperation
import org.stellar.sdk.requests.EventListener
import org.stellar.sdk.responses.operations.OperationResponse
import org.stellar.sdk.responses.sorobanrpc.SendTransactionResponse

/**
 * The Horizon and RPC clients refuse an answer larger than the configured limit, declared or
 * chunked, and accept one of exactly the limit. Real HTTP against a MockWebServer: the SDK wraps
 * the interceptor's refusal, and these tests show what `getTransaction` makes of it.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
internal class LedgerResponseSizeLimitTest {
  companion object {
    private const val HORIZON_LIMIT = 4096L
    private const val RPC_LIMIT = 8192L
    private val HASH = "4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5"
    private const val ENVELOPE_XDR =
      "AAAAAgAAAAACJQsPAYY4MkKbJBd8Wl742m73Fb648rWVhCuwCcbDzAAAAGQAAAfaAAAH2gAAAAEAAAAAAAAAAAAAAABn2vfCAAAAAQAAAA5IZWxsbyBTdGVsbGFyIQAAAAAAAQAAAAAAAAABAAAAANKw4wpgrtrVoAuJ7zcXgZAOgF0etbzpRfZJhXKBED5VAAAAAAAAAAAAAATOAAAAAAAAAAEJxsPMAAAAQLCaLM0qbpcumir7fw4DUT9JLwH23XaViBTDAAbb6nIQGSMqqZgR1gDHQzL6Ub+IG4JXbzOT8GJVwIvpKr37QAg="
    private const val RESULT_XDR = "AAAAAAAAAGQAAAAAAAAAAQAAAAAAAAABAAAAAAAAAAA="
    private const val G = TestAccounts.DIRECT_PAYMENT_ACCOUNT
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

  /** [json] followed by spaces so the body is exactly [size] bytes. */
  private fun padded(json: String, size: Long): String {
    check(json.length <= size) { "fixture is larger than the test limit" }
    return json + " ".repeat((size - json.length).toInt())
  }

  private fun declared(body: String) = MockResponse().setBody(Buffer().writeUtf8(body))

  private fun chunked(body: String) = MockResponse().setChunkedBody(Buffer().writeUtf8(body), 1024)

  private fun both(body: String): List<Pair<String, MockResponse>> =
    listOf("declared" to declared(body), "chunked" to chunked(body))

  // ---- Horizon ----

  private fun horizonTransactionJson() =
    """{"id":"$HASH","hash":"$HASH","ledger":100,"created_at":"2026-09-23T00:00:00Z",
      "source_account":"$G","source_account_sequence":"2",
      "paging_token":"${TOID(100, 1, 0).toInt64()}","successful":true,
      "envelope_xdr":"$ENVELOPE_XDR","result_xdr":"$RESULT_XDR"}"""
      .replace("\n", "")

  // LIM-01, LIM-06
  @Test
  fun `Horizon getTransaction refuses a declared answer one byte over the limit`() {
    server.enqueue(declared(padded(horizonTransactionJson(), HORIZON_LIMIT + 1)))
    val ex =
      assertThrows<LedgerResponseTooLargeException> {
        Horizon(url(), HORIZON_LIMIT).getTransaction(HASH)
      }
    assertTrue(ex.message!!.contains(HASH))
    assertTrue(ex.message!!.contains(HORIZON_LIMIT.toString()))
  }

  // LIM-02, LIM-06
  @Test
  fun `Horizon getTransaction refuses a chunked answer one byte over the limit`() {
    server.enqueue(chunked(padded(horizonTransactionJson(), HORIZON_LIMIT + 1)))
    val ex =
      assertThrows<LedgerResponseTooLargeException> {
        Horizon(url(), HORIZON_LIMIT).getTransaction(HASH)
      }
    assertTrue(ex.message!!.contains(HASH))
  }

  // LIM-03
  @Test
  fun `Horizon getTransaction accepts an answer of exactly the limit, declared and chunked`() {
    for ((kind, response) in both(padded(horizonTransactionJson(), HORIZON_LIMIT))) {
      server.enqueue(response)
      val txn = Horizon(url(), HORIZON_LIMIT).getTransaction(HASH)
      assertNotNull(txn, kind)
      assertEquals(HASH, txn.hash, kind)
      assertEquals(1, txn.operations.size, kind)
    }
  }

  // Edge case: a failure that is not a refusal keeps its type
  @Test
  fun `Horizon getTransaction keeps reporting an ordinary server error as a LedgerException`() {
    server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
    val ex = assertThrows<LedgerException> { Horizon(url(), HORIZON_LIMIT).getTransaction(HASH) }
    assertFalse(ex is LedgerResponseTooLargeException)
  }

  // LIM-09: the submit client
  @Test
  fun `Horizon submit client refuses an answer over the limit and accepts exactly the limit`() {
    val transaction =
      KeyPair.random().let { source ->
        TransactionBuilder(org.stellar.sdk.Account(source.accountId, 1L), Network.TESTNET)
          .addOperation(
            PaymentOperation.builder()
              .destination(KeyPair.random().accountId)
              .asset(Asset.createNativeAsset())
              .amount(java.math.BigDecimal("10"))
              .build()
          )
          .setBaseFee(100)
          .setTimeout(0L)
          .build()
          .also { it.sign(source) }
      }
    val accepted = """{"tx_status":"PENDING","hash":"$HASH"}"""
    val horizon = Horizon(url(), HORIZON_LIMIT)
    // The SDK looks up the destination account for the memo-required check before it submits.
    val submitSize = java.util.concurrent.atomic.AtomicLong(HORIZON_LIMIT)
    server.dispatcher =
      object : okhttp3.mockwebserver.Dispatcher() {
        override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
          if (request.path!!.startsWith("/accounts/")) {
            MockResponse().setResponseCode(404).setBody("{}")
          } else {
            declared(padded(accepted, submitSize.get()))
          }
      }

    assertEquals(
      SendTransactionResponse.SendTransactionStatus.PENDING,
      horizon.submitTransaction(transaction).status,
    )

    submitSize.set(HORIZON_LIMIT + 1)
    val ex = assertThrows<RuntimeException> { horizon.submitTransaction(transaction) }
    assertNotNull(ResponseSizeLimitInterceptor.findRefusal(ex))
  }

  // LIM-05: a stream is not limited
  @Test
  fun `Horizon event stream delivers an event larger than the limit`() {
    val payment =
      """{"id":"1","paging_token":"1","type":"payment","type_i":1,"transaction_successful":true,
        "source_account":"$G","created_at":"2026-11-28T09:00:00Z","transaction_hash":"abc",
        "from":"$G","to":"$G","asset_type":"native","amount":"0.0000001"}"""
        .replace("\n", "")
    val event = "id: 1\nevent: message\ndata: ${padded(payment, HORIZON_LIMIT * 3)}\n\n"
    server.enqueue(
      MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody("retry: 1000\nevent: open\ndata: \"hello\"\n\n$event")
    )
    val received = CountDownLatch(1)
    val stream =
      Horizon(url(), HORIZON_LIMIT)
        .server
        .payments()
        .cursor("now")
        .stream(
          object : EventListener<OperationResponse> {
            override fun onEvent(op: OperationResponse) {
              received.countDown()
            }

            override fun onFailure(
              error: java.util.Optional<Throwable>,
              responseCode: java.util.Optional<Int>,
            ) {}
          }
        )
    try {
      assertTrue(received.await(10, TimeUnit.SECONDS), "the event was not delivered")
    } finally {
      stream.close()
    }
  }

  // CFG-02 (Horizon half): the limit comes from the config
  @Test
  fun `Horizon built from the config uses its max response bytes`() {
    val config = mockk<StellarNetworkConfig>()
    every { config.horizonUrl } returns url()
    every { config.maxResponseBytes } returns HORIZON_LIMIT
    val horizon = Horizon(config)

    server.enqueue(declared(padded(horizonTransactionJson(), HORIZON_LIMIT)))
    assertEquals(HASH, horizon.getTransaction(HASH).hash)

    server.enqueue(declared(padded(horizonTransactionJson(), HORIZON_LIMIT + 1)))
    assertThrows<LedgerResponseTooLargeException> { horizon.getTransaction(HASH) }
  }

  // LIM-04
  @Test
  fun `Horizon getTransaction delivers a small answer unchanged`() {
    server.enqueue(declared(horizonTransactionJson()))
    val txn = Horizon(url(), HORIZON_LIMIT).getTransaction(HASH)
    assertEquals(HASH, txn.hash)
    assertEquals(1, txn.operations.size)
  }

  // Edge case: a redirected call is limited on the response the caller receives
  @Test
  fun `Horizon getTransaction refuses an oversize answer reached through a redirect`() {
    server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/moved")))
    server.enqueue(declared(padded(horizonTransactionJson(), HORIZON_LIMIT + 1)))
    assertThrows<LedgerResponseTooLargeException> {
      Horizon(url(), HORIZON_LIMIT).getTransaction(HASH)
    }
  }

  // Edge case: a failure that is not a refusal is not swallowed (the RuntimeException branch)
  @Test
  fun `Horizon getTransaction does not swallow a malformed answer`() {
    server.enqueue(declared("this is not json"))
    val ex = assertThrows<RuntimeException> { Horizon(url(), HORIZON_LIMIT).getTransaction(HASH) }
    assertFalse(ex is LedgerResponseTooLargeException)
  }

  // ---- RPC ----

  private fun rpcResult(result: String) = """{"jsonrpc":"2.0","id":"1","result":$result}"""

  private val rpcSuccess =
    """{"status":"SUCCESS","txHash":"$HASH","latestLedger":1708646,"latestLedgerCloseTime":1742403537,
      "oldestLedger":1587687,"oldestLedgerCloseTime":1741798177,"applicationOrder":5,"feeBump":false,
      "envelopeXdr":"$ENVELOPE_XDR","resultXdr":"$RESULT_XDR","ledger":1708638,"createdAt":1742403497}"""
      .replace("\n", "")

  // LIM-07
  @Test
  fun `StellarRpc getTransaction refuses an answer one byte over the limit, declared and chunked`() {
    for ((kind, response) in both(padded(rpcResult(rpcSuccess), RPC_LIMIT + 1))) {
      server.enqueue(response)
      val ex =
        assertThrows<LedgerResponseTooLargeException>(kind) {
          StellarRpc(url(), RPC_LIMIT).getTransaction(HASH)
        }
      assertTrue(ex.message!!.contains(HASH), kind)
      assertTrue(ex.message!!.contains(RPC_LIMIT.toString()), kind)
    }
  }

  // LIM-03
  @Test
  fun `StellarRpc getTransaction accepts an answer of exactly the limit, declared and chunked`() {
    for ((kind, response) in both(padded(rpcResult(rpcSuccess), RPC_LIMIT))) {
      server.enqueue(response)
      val txn = StellarRpc(url(), RPC_LIMIT).getTransaction(HASH)
      assertNotNull(txn, kind)
      assertEquals(HASH, txn.hash, kind)
    }
  }

  // LIM-04
  @Test
  fun `StellarRpc getTransaction delivers a small answer unchanged`() {
    val notFound =
      """{"status":"NOT_FOUND","txHash":"$HASH","latestLedger":1708637,"latestLedgerCloseTime":1742403492,
        "oldestLedger":1587678,"oldestLedgerCloseTime":1741798132,"applicationOrder":0,"feeBump":false,
        "ledger":0,"createdAt":0}"""
        .replace("\n", "")
    server.enqueue(declared(rpcResult(notFound)))
    assertNull(StellarRpc(url(), RPC_LIMIT).getTransaction(HASH))
  }

  // LIM-08: the limit comes from the config on the no-auth and the header-auth paths
  @Test
  fun `StellarRpc built from the config limits the no-auth and the header-auth server`() {
    for (authType in listOf(RpcAuthConfig.RpcAuthType.NONE, RpcAuthConfig.RpcAuthType.HEADER)) {
      val config = mockk<StellarNetworkConfig>()
      val secret = mockk<SecretConfig>()
      val rpcAuth = mockk<RpcAuthConfig>()
      every { config.rpcAuth } returns rpcAuth
      every { rpcAuth.type } returns authType
      every { rpcAuth.headerConfig } returns RpcAuthConfig.HeaderConfig("Authorization")
      every { secret.rpcAuthSecret } returns "token"
      every { config.rpcUrl } returns url()
      every { config.maxResponseBytes } returns RPC_LIMIT
      val rpc = StellarRpc(config, secret)

      server.enqueue(declared(padded(rpcResult(rpcSuccess), RPC_LIMIT)))
      assertNotNull(rpc.getTransaction(HASH), "$authType exact limit")

      server.enqueue(declared(padded(rpcResult(rpcSuccess), RPC_LIMIT + 1)))
      assertThrows<LedgerResponseTooLargeException>("$authType over the limit") {
        rpc.getTransaction(HASH)
      }
    }
  }

  // LIM-04
  @Test
  fun `StellarRpc getTransaction delivers a small successful answer unchanged`() {
    server.enqueue(declared(rpcResult(rpcSuccess)))
    assertEquals(HASH, StellarRpc(url(), RPC_LIMIT).getTransaction(HASH).hash)
  }

  // Edge case: a failure that is not a refusal is not swallowed
  @Test
  fun `StellarRpc getTransaction does not swallow a server error or a malformed answer`() {
    val rpc = StellarRpc(url(), RPC_LIMIT)
    for ((kind, response) in
      listOf(
        "http 500" to MockResponse().setResponseCode(500).setBody("boom"),
        "malformed" to declared("this is not json"),
      )) {
      server.enqueue(response)
      val ex = assertThrows<RuntimeException>(kind) { rpc.getTransaction(HASH) }
      assertFalse(ex is LedgerResponseTooLargeException, kind)
    }
  }
}
