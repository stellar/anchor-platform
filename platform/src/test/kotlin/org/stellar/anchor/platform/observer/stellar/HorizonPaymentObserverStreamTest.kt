package org.stellar.anchor.platform.observer.stellar

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.stellar.anchor.ledger.Horizon
import org.stellar.anchor.ledger.PaymentTransferEvent
import org.stellar.anchor.platform.config.PaymentObserverConfig.StellarPaymentObserverConfig
import org.stellar.anchor.platform.observer.PaymentListener
import org.stellar.sdk.KeyPair
import org.stellar.sdk.TOID
import org.stellar.sdk.responses.operations.OperationResponse
import org.stellar.sdk.responses.operations.PaymentOperationResponse

/**
 * ANCHOR-1596 / HackerOne #4247486: the Horizon observer streams payments without the transaction
 * joined, and fetches a transaction only for a payment that names an observed account. The stub
 * Horizon behaves like the real one: the heavy transaction is attached only if the request asks for
 * `join=transactions`.
 */
class HorizonPaymentObserverStreamTest {
  companion object {
    private const val TX_HASH_UNRELATED =
      "1111111111111111111111111111111111111111111111111111111111111111"
    private const val TX_HASH_OBSERVED =
      "4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5"
    private const val ENVELOPE_XDR =
      "AAAAAgAAAAACJQsPAYY4MkKbJBd8Wl742m73Fb648rWVhCuwCcbDzAAAAGQAAAfaAAAH2gAAAAEAAAAAAAAAAAAAAABn2vfCAAAAAQAAAA5IZWxsbyBTdGVsbGFyIQAAAAAAAQAAAAAAAAABAAAAANKw4wpgrtrVoAuJ7zcXgZAOgF0etbzpRfZJhXKBED5VAAAAAAAAAAAAAATOAAAAAAAAAAEJxsPMAAAAQLCaLM0qbpcumir7fw4DUT9JLwH23XaViBTDAAbb6nIQGSMqqZgR1gDHQzL6Ub+IG4JXbzOT8GJVwIvpKr37QAg="
    private const val RESULT_XDR = "AAAAAAAAAGQAAAAAAAAAAQAAAAAAAAABAAAAAAAAAAA="
    // smaller than the 1 MiB meta the stub attaches when the join is asked
    private const val OBSERVER_LIMIT = 256L * 1024
    private val OP_UNRELATED = TOID(100, 1, 1).toInt64()
    private val OP_OBSERVED = TOID(101, 1, 1).toInt64()
  }

  private val unrelatedFrom = KeyPair.random().accountId
  private val unrelatedTo = KeyPair.random().accountId
  private val observedAccount = KeyPair.random().accountId
  private val sender = KeyPair.random().accountId

  private lateinit var server: MockWebServer
  private lateinit var stub: StubHorizon
  private lateinit var store: StellarPaymentStreamerCursorStore
  private lateinit var accounts: PaymentObservingAccountsManager
  private lateinit var listener: PaymentListener
  private lateinit var observer: HorizonPaymentObserver
  private val delivered = CountDownLatch(1)
  private val events = CopyOnWriteArrayList<PaymentTransferEvent>()

  /** Serves the latest-cursor page, one SSE stream with two payments, and the transaction. */
  private inner class StubHorizon : Dispatcher() {
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile var streamServed = false

    override fun dispatch(request: RecordedRequest): MockResponse {
      requests += request
      val url = request.requestUrl!!
      return when {
        url.encodedPath == "/payments" && url.queryParameter("order") == "desc" ->
          MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody(
              """{"_links":{"self":{"href":""},"next":{"href":""},"prev":{"href":""}},"_embedded":{"records":[]}}"""
            )
        url.encodedPath == "/payments" ->
          if (streamServed) {
            MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
          } else {
            streamServed = true
            MockResponse()
              .setHeader("Content-Type", "text/event-stream")
              .setBody(
                "retry: 1000\nevent: open\ndata: \"hello\"\n\n" +
                  sse(
                    OP_UNRELATED,
                    TX_HASH_UNRELATED,
                    unrelatedFrom,
                    unrelatedTo,
                    url.queryParameter("join")
                  ) +
                  sse(
                    OP_OBSERVED,
                    TX_HASH_OBSERVED,
                    sender,
                    observedAccount,
                    url.queryParameter("join")
                  )
              )
          }
        url.encodedPath == "/transactions/$TX_HASH_OBSERVED" ->
          MockResponse().setHeader("Content-Type", "application/json").setBody(transactionJson())
        else -> MockResponse().setResponseCode(404).setBody("{}")
      }
    }

    private fun sse(id: Long, hash: String, from: String, to: String, join: String?): String {
      // Like Horizon: the transaction, with its 1 MiB meta, is attached only when the join is
      // asked.
      val joined =
        if (join == "transactions") {
          ""","transaction":{"id":"$hash","hash":"$hash","ledger":${TOID.fromInt64(id).ledgerSequence},""" +
            """"created_at":"2026-11-28T09:00:00Z","source_account":"$from","successful":true,""" +
            """"result_meta_xdr":"${"A".repeat(1 shl 20)}"}"""
        } else ""
      val payment =
        """{"id":"$id","paging_token":"$id","type":"payment","type_i":1,"transaction_successful":true,""" +
          """"source_account":"$from","created_at":"2026-11-28T09:00:00Z","transaction_hash":"$hash",""" +
          """"from":"$from","to":"$to","asset_type":"native","amount":"10.0000000"$joined}"""
      return "id: $id\nevent: message\ndata: $payment\n\n"
    }

    private fun transactionJson() =
      """{"id":"$TX_HASH_OBSERVED","hash":"$TX_HASH_OBSERVED","ledger":101,"created_at":"2026-11-28T09:00:00Z",""" +
        """"source_account":"$sender","source_account_sequence":"2","paging_token":"${TOID(101, 1, 0).toInt64()}",""" +
        """"successful":true,"envelope_xdr":"$ENVELOPE_XDR","result_xdr":"$RESULT_XDR"}"""
  }

  @BeforeEach
  fun setUp() {
    server = MockWebServer()
    stub = StubHorizon()
    server.dispatcher = stub
    server.start()

    store = mockk(relaxed = true)
    every { store.loadHorizonCursor() } returns null
    accounts = mockk()
    every { accounts.lookupAndUpdate(any()) } returns false
    every { accounts.lookupAndUpdate(observedAccount) } returns true
    listener = mockk(relaxed = true)
    val received = slot<PaymentTransferEvent>()
    every { listener.onReceived(capture(received)) } answers
      {
        events += received.captured
        delivered.countDown()
      }
    observer =
      HorizonPaymentObserver(
        Horizon(server.url("/").toString(), OBSERVER_LIMIT),
        StellarPaymentObserverConfig().apply {
          silenceCheckInterval = 60
          silenceTimeout = 300
          silenceTimeoutRetries = 3
          initialStreamBackoffTime = 1000
          maxStreamBackoffTime = 10000
          initialEventBackoffTime = 500
          maxEventBackoffTime = 5000
        },
        listOf(listener),
        accounts,
        store,
      )
  }

  @AfterEach
  fun tearDown() {
    observer.stopStream()
    server.shutdown()
  }

  /** Runs the observer's stream until the payment after the unrelated one reached the listener. */
  private fun runStream() {
    observer.startStream()
    assertTrue(delivered.await(15, TimeUnit.SECONDS), "the observed payment was not delivered")
    // the cursor of the delivered operation is saved right after the listener returns
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (observer.metricLatestBlockProcessed.get() < 101 && System.nanoTime() < deadline) {
      Thread.sleep(20)
    }
  }

  private fun streamRequest() =
    stub.requests.first {
      it.requestUrl!!.encodedPath == "/payments" && it.requestUrl!!.queryParameter("order") == "asc"
    }

  // STREAM-01
  @Test
  fun `the payments stream request does not ask for the transaction join`() {
    runStream()
    val request = streamRequest()
    assertNull(request.requestUrl!!.queryParameter("join"))
    assertFalse(request.path!!.contains("join"), request.path)
  }

  // STREAM-02 (stream)
  @Test
  fun `the ledger metrics follow the ledger of the operation id`() {
    runStream()
    assertEquals(101L, observer.metricLatestBlockRead.get())
    assertEquals(101L, observer.metricLatestBlockProcessed.get())
  }

  // STREAM-03
  @Test
  fun `an unrelated payment fetches no transaction and its cursor is saved`() {
    runStream()
    assertTrue(
      stub.requests.none { it.path!!.contains(TX_HASH_UNRELATED) },
      "fetched the unrelated tx"
    )
    verify(exactly = 1) { store.saveHorizonCursor(OP_UNRELATED.toString()) }
  }

  // STREAM-04
  @Test
  fun `a payment to an observed account fetches its transaction once and hands it to the listener`() {
    runStream()
    assertEquals(1, stub.requests.count { it.path == "/transactions/$TX_HASH_OBSERVED" })
    assertEquals(1, events.size)
    val event = events[0]
    assertEquals(OP_OBSERVED.toString(), event.operationId)
    assertEquals(observedAccount, event.to)
    assertEquals(TX_HASH_OBSERVED, event.txHash)
    assertNotNull(event.ledgerTransaction)
    assertEquals(TX_HASH_OBSERVED, event.ledgerTransaction.hash)
  }

  // STREAM-05
  @Test
  fun `the payment after a heavy joined transaction is processed and its cursor saved`() {
    runStream()
    // the stub attaches a 1 MiB meta only when the join is asked; the request must not ask
    assertNull(streamRequest().requestUrl!!.queryParameter("join"))
    verify(exactly = 1) { store.saveHorizonCursor(OP_OBSERVED.toString()) }
    assertEquals(1, events.size)
  }

  // STREAM-02 (unit): no transaction on the event, the ledger comes from the id
  @Test
  fun `an event without a joined transaction sets the metrics from the operation id`() {
    val op = mockk<PaymentOperationResponse>()
    every { op.id } returns TOID(77, 3, 2).toInt64()
    every { op.transaction } returns null
    every { op.pagingToken } returns "77"
    every { op.to } returns unrelatedTo
    every { op.from } returns unrelatedFrom

    observer.onStreamEvent(op as OperationResponse)

    assertEquals(77L, observer.metricLatestBlockRead.get())
    assertEquals(77L, observer.metricLatestBlockProcessed.get())
    verify(exactly = 1) { store.saveHorizonCursor("77") }
  }
}
