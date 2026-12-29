package org.stellar.anchor.platform.event

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.util.Optional
import java.util.UUID
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.DataAccessResourceFailureException
import org.stellar.anchor.api.event.AnchorEvent
import org.stellar.anchor.api.platform.GetTransactionResponse
import org.stellar.anchor.api.platform.PlatformTransactionData.Kind
import org.stellar.anchor.api.platform.PlatformTransactionData.Sep.SEP_6
import org.stellar.anchor.api.sep.SepTransactionStatus.PENDING_ANCHOR
import org.stellar.anchor.api.sep.sep12.Sep12GetCustomerResponse
import org.stellar.anchor.api.sep.sep12.Sep12Status
import org.stellar.anchor.api.sep.sep12.Sep12Status.ACCEPTED
import org.stellar.anchor.api.sep.sep12.Sep12Status.NEEDS_INFO
import org.stellar.anchor.client.ClientConfig
import org.stellar.anchor.client.ClientConfig.CallbackUrls
import org.stellar.anchor.client.CustodialClient
import org.stellar.anchor.client.NonCustodialClient
import org.stellar.anchor.platform.config.PropertySecretConfig
import org.stellar.anchor.platform.data.JdbcSep12CallbackStatus
import org.stellar.anchor.platform.data.JdbcSep12CallbackStatusRepo
import org.stellar.anchor.platform.data.JdbcSep12CallbackStatusStore
import org.stellar.anchor.platform.service.Sep6MoreInfoUrlConstructor
import org.stellar.anchor.platform.utils.setupMock
import org.stellar.anchor.util.GsonUtils

/** ANCHOR-793: a customer status reaches a client's SEP-12 callback URL once per change. */
class Sep12CallbackDeduplicationTest {
  private val rows = mutableMapOf<JdbcSep12CallbackStatus.Key, JdbcSep12CallbackStatus>()
  private val repo = mockk<JdbcSep12CallbackStatusRepo>()
  private val wallet = MockWebServer()
  private lateinit var handler: ClientStatusCallbackHandler

  @BeforeEach
  fun setUp() {
    every { repo.findById(any()) } answers { Optional.ofNullable(rows[firstArg()]) }
    every { repo.save(any<JdbcSep12CallbackStatus>()) } answers
      {
        firstArg<JdbcSep12CallbackStatus>().also {
          rows[JdbcSep12CallbackStatus.Key(it.clientName, it.customerId)] = it
        }
      }
    every { repo.deleteById(any()) } answers { rows.remove(firstArg()) }
    every { repo.deleteDeliveredBefore(any()) } returns 0
    wallet.start()
    handler = handlerFor("circle")
  }

  @AfterEach
  fun tearDown() {
    wallet.shutdown()
  }

  private fun handlerFor(clientName: String): ClientStatusCallbackHandler =
    handlerFor(
      CustodialClient.builder()
        .name(clientName)
        .signingKeys(emptySet())
        .callbackUrls(
          CallbackUrls.builder()
            .sep6(wallet.url("/sep6").toString())
            .sep12(wallet.url("/sep12").toString())
            .build()
        )
        .build()
    )

  private fun handlerFor(client: ClientConfig): ClientStatusCallbackHandler {
    val secretConfig = mockk<PropertySecretConfig>()
    secretConfig.setupMock()
    val sep6MoreInfoUrlConstructor = mockk<Sep6MoreInfoUrlConstructor>()
    every { sep6MoreInfoUrlConstructor.construct(any(), any()) } returns "https://example.com"
    return ClientStatusCallbackHandler(
      secretConfig,
      client,
      mockk(),
      sep6MoreInfoUrlConstructor,
      mockk(),
      JdbcSep12CallbackStatusStore(repo, Clock.systemUTC()),
    )
  }

  private fun customerEvent(
    status: Sep12Status?,
    customerId: String? = "c-1",
    clientName: String? = "circle",
    clientDomain: String? = null,
    message: String? = null,
  ): AnchorEvent =
    AnchorEvent.builder()
      .id(UUID.randomUUID().toString())
      .sep("12")
      .type(AnchorEvent.Type.CUSTOMER_UPDATED)
      .clientName(clientName)
      .clientDomain(clientDomain)
      .customer(
        Sep12GetCustomerResponse.builder().id(customerId).status(status).message(message).build()
      )
      .build()

  private fun walletAnswers(vararg codes: Int) =
    codes.forEach { wallet.enqueue(MockResponse().setResponseCode(it)) }

  private fun receivedStatuses(): List<Sep12Status?> =
    List(wallet.requestCount) {
      GsonUtils.getInstance()
        .fromJson(wallet.takeRequest().body.readUtf8(), Sep12GetCustomerResponse::class.java)
        .status
    }

  @Test
  fun `the PUT and RPC events of one change send one callback in either order`() {
    walletAnswers(200, 200, 200, 200)
    // The two emitters may carry different details; only the status counts.
    val put = customerEvent(ACCEPTED)
    val rpc = customerEvent(ACCEPTED, message = "from GET /customer")

    assertTrue(handler.handleEvent(put))
    assertTrue(handler.handleEvent(rpc))
    assertEquals(1, wallet.requestCount)

    rows.clear()
    assertTrue(handler.handleEvent(rpc))
    assertTrue(handler.handleEvent(put))
    assertEquals(2, wallet.requestCount)
  }

  @Test
  fun `every change is delivered, including a return to an earlier status`() {
    walletAnswers(200, 200, 200)

    listOf(ACCEPTED, NEEDS_INFO, ACCEPTED).forEach { handler.handleEvent(customerEvent(it)) }

    assertEquals(listOf<Sep12Status?>(ACCEPTED, NEEDS_INFO, ACCEPTED), receivedStatuses())
  }

  @Test
  fun `customers and clients do not share the last status`() {
    walletAnswers(200, 200, 200)

    handler.handleEvent(customerEvent(ACCEPTED, customerId = "c-1"))
    handler.handleEvent(customerEvent(ACCEPTED, customerId = "c-2"))
    handlerFor("other").handleEvent(customerEvent(ACCEPTED, clientName = "other"))

    assertEquals(3, wallet.requestCount)
  }

  @Test
  fun `events that carry only the client domain are deduplicated under the configured client`() {
    walletAnswers(200, 200)
    val client =
      NonCustodialClient.builder()
        .name("domain-wallet")
        .domains(setOf("wallet.example.com"))
        .callbackUrls(CallbackUrls.builder().sep12(wallet.url("/sep12").toString()).build())
        .build()
    val domainHandler = handlerFor(client)
    val event = customerEvent(ACCEPTED, clientName = null, clientDomain = "wallet.example.com")

    repeat(2) { assertTrue(domainHandler.handleEvent(event)) }

    assertEquals(1, wallet.requestCount)
    assertEquals(setOf(JdbcSep12CallbackStatus.Key("domain-wallet", "c-1")), rows.keys)
  }

  @Test
  fun `a status the wallet refused is delivered by the next event`() {
    walletAnswers(500, 200)

    assertFalse(handler.handleEvent(customerEvent(ACCEPTED)))
    assertTrue(rows.isEmpty())
    assertTrue(handler.handleEvent(customerEvent(ACCEPTED)))

    assertEquals(2, wallet.requestCount)
  }

  @Test
  fun `a return to the earlier status is delivered after a failed delivery in between`() {
    // The wallet may have processed the refused callback, so ACCEPTED is a change for it.
    walletAnswers(200, 500, 200)

    listOf(ACCEPTED, NEEDS_INFO, ACCEPTED).forEach { handler.handleEvent(customerEvent(it)) }

    assertEquals(listOf<Sep12Status?>(ACCEPTED, NEEDS_INFO, ACCEPTED), receivedStatuses())
  }

  @Test
  fun `a return to the earlier status is delivered when the one in between was not recorded`() {
    walletAnswers(200, 200, 200)
    handler.handleEvent(customerEvent(ACCEPTED))
    every { repo.save(any<JdbcSep12CallbackStatus>()) } throws
      DataAccessResourceFailureException("connection lost")

    listOf(NEEDS_INFO, ACCEPTED).forEach { handler.handleEvent(customerEvent(it)) }

    assertEquals(listOf<Sep12Status?>(ACCEPTED, NEEDS_INFO, ACCEPTED), receivedStatuses())
  }

  @Test
  fun `a status whose connection failed is delivered by the next event`() {
    wallet.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    walletAnswers(200)

    assertThrows<IOException> { handler.handleEvent(customerEvent(ACCEPTED)) }
    assertTrue(rows.isEmpty())
    assertTrue(handler.handleEvent(customerEvent(ACCEPTED)))

    assertEquals(2, wallet.requestCount)
  }

  @Test
  fun `the callback is sent when the last status cannot be read`() {
    walletAnswers(200)
    every { repo.findById(any()) } throws DataAccessResourceFailureException("no table")

    assertTrue(handler.handleEvent(customerEvent(ACCEPTED)))

    assertEquals(1, wallet.requestCount)
  }

  @Test
  fun `a delivered event is done even when its status cannot be recorded`() {
    walletAnswers(200)
    every { repo.save(any<JdbcSep12CallbackStatus>()) } throws
      DataAccessResourceFailureException("no table")

    assertTrue(handler.handleEvent(customerEvent(ACCEPTED)))

    assertEquals(1, wallet.requestCount)
  }

  @Test
  fun `an event without a status or a customer id is always sent and never recorded`() {
    walletAnswers(200, 200, 200, 200)

    repeat(2) { handler.handleEvent(customerEvent(null)) }
    repeat(2) { handler.handleEvent(customerEvent(ACCEPTED, customerId = null)) }

    assertEquals(4, wallet.requestCount)
    assertTrue(rows.isEmpty())
  }

  @Test
  fun `repeated transaction events are all sent and never reach the store`() {
    walletAnswers(200, 200)
    val event =
      AnchorEvent.builder()
        .id("e-1")
        .type(AnchorEvent.Type.TRANSACTION_STATUS_CHANGED)
        .transaction(
          GetTransactionResponse.builder()
            .id("txn-1")
            .sep(SEP_6)
            .kind(Kind.DEPOSIT)
            .status(PENDING_ANCHOR)
            .clientName("circle")
            .startedAt(Instant.now())
            .build()
        )
        .customer(Sep12GetCustomerResponse.builder().id("c-1").status(ACCEPTED).build())
        .build()

    repeat(2) { assertTrue(handler.handleEvent(event)) }

    assertEquals(2, wallet.requestCount)
    verify(exactly = 0) { repo.findById(any()) }
    verify(exactly = 0) { repo.save(any<JdbcSep12CallbackStatus>()) }
  }
}
