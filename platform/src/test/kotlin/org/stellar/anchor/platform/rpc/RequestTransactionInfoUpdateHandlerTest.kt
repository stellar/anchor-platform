package org.stellar.anchor.platform.rpc

import io.mockk.*
import io.mockk.impl.annotations.MockK
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.event.AnchorEvent
import org.stellar.anchor.api.event.AnchorEvent.Type.TRANSACTION_STATUS_CHANGED
import org.stellar.anchor.api.exception.BadRequestException
import org.stellar.anchor.api.exception.rpc.InvalidParamsException
import org.stellar.anchor.api.exception.rpc.InvalidRequestException
import org.stellar.anchor.api.platform.GetTransactionResponse
import org.stellar.anchor.api.platform.PlatformTransactionData.Kind.WITHDRAWAL
import org.stellar.anchor.api.rpc.method.RpcMethod
import org.stellar.anchor.api.sep.SepTransactionStatus
import org.stellar.anchor.api.sep.SepTransactionStatus.*
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.event.EventService
import org.stellar.anchor.event.EventService.EventQueue.TRANSACTION
import org.stellar.anchor.event.EventService.Session
import org.stellar.anchor.metrics.MetricsService
import org.stellar.anchor.platform.data.JdbcSep24Transaction
import org.stellar.anchor.platform.data.JdbcSep31Transaction
import org.stellar.anchor.platform.data.JdbcSep6Transaction
import org.stellar.anchor.platform.validator.RequestValidator
import org.stellar.anchor.sep24.Sep24TransactionStore
import org.stellar.anchor.sep31.Sep31TransactionStore
import org.stellar.anchor.sep6.Sep6TransactionStore

class RequestTransactionInfoUpdateHandlerTest {
  companion object {
    private const val TX_ID = "testId"
    private const val EMPTY_MESSAGE = "required_info_updates must not be empty"
    private const val BLANK_NAME_MESSAGE =
      "required_info_updates must not contain null or blank field names"
  }

  @MockK(relaxed = true) private lateinit var txn6Store: Sep6TransactionStore
  @MockK(relaxed = true) private lateinit var txn24Store: Sep24TransactionStore
  @MockK(relaxed = true) private lateinit var txn31Store: Sep31TransactionStore
  @MockK(relaxed = true) private lateinit var requestValidator: RequestValidator
  @MockK(relaxed = true) private lateinit var assetService: AssetService
  @MockK(relaxed = true) private lateinit var eventService: EventService
  @MockK(relaxed = true) private lateinit var metricsService: MetricsService
  @MockK(relaxed = true) private lateinit var eventSession: Session

  private lateinit var handler: RequestTransactionInfoUpdateHandler

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    every { eventService.createSession(any(), TRANSACTION) } returns eventSession
    every { txn6Store.findByTransactionId(any()) } returns null
    every { txn24Store.findByTransactionId(any()) } returns null
    every { txn31Store.findByTransactionId(any()) } returns null
    handler =
      RequestTransactionInfoUpdateHandler(
        txn6Store,
        txn24Store,
        txn31Store,
        requestValidator,
        assetService,
        eventService,
        metricsService,
      )
  }

  private fun givenSep6(status: SepTransactionStatus = PENDING_ANCHOR): JdbcSep6Transaction {
    val txn =
      JdbcSep6Transaction().apply {
        id = TX_ID
        this.status = status.toString()
        kind = WITHDRAWAL.kind
        requestAssetCode = "USDC"
      }
    every { txn6Store.findByTransactionId(TX_ID) } returns txn
    return txn
  }

  private fun givenSep31(status: SepTransactionStatus = PENDING_RECEIVER): JdbcSep31Transaction {
    val txn =
      JdbcSep31Transaction().apply {
        id = TX_ID
        this.status = status.toString()
      }
    every { txn31Store.findByTransactionId(TX_ID) } returns txn
    return txn
  }

  /** The parameters as the RPC controller passes them: a map with the wire names. */
  private fun params(vararg extra: Pair<String, Any?>): Map<String, Any?> =
    mapOf("transaction_id" to TX_ID, *extra)

  private fun publishedTransaction(): GetTransactionResponse {
    val events = mutableListOf<AnchorEvent>()
    verify(exactly = 1) { eventSession.publish(capture(events)) }
    assertEquals(TRANSACTION_STATUS_CHANGED, events.single().type)
    return events.single().transaction
  }

  private fun assertNothingSaved() {
    verify(exactly = 0) { txn6Store.save(any()) }
    verify(exactly = 0) { txn24Store.save(any()) }
    verify(exactly = 0) { txn31Store.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test the wire name of the method`() {
    assertEquals(handler.rpcMethod, RpcMethod.from("request_transaction_info_update"))
  }

  @Test
  fun `test SEP-6 stores the requested fields and the message, and publishes them`() {
    val txn = givenSep6()
    val received = Instant.now().minusSeconds(60)
    txn.transferReceivedAt = received
    val requiredBy = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS)

    val result =
      handler.handle(
        params(
          "message" to "wrong bank account",
          "required_info_updates" to listOf("dest", "dest_extra"),
          "user_action_required_by" to requiredBy.toString(),
        )
      ) as GetTransactionResponse

    verify(exactly = 1) { txn6Store.save(txn) }
    assertEquals(PENDING_TRANSACTION_INFO_UPDATE.toString(), txn.status)
    assertEquals(listOf("dest", "dest_extra"), txn.requiredInfoUpdates)
    assertEquals("wrong bank account", txn.requiredInfoMessage)
    assertEquals(requiredBy, txn.userActionRequiredBy)
    assertEquals(received, txn.transferReceivedAt)

    val published = publishedTransaction()
    assertEquals(result, published)
    assertEquals(PENDING_TRANSACTION_INFO_UPDATE, published.status)
    assertEquals(listOf("dest", "dest_extra"), published.requiredInfoUpdates)
    assertEquals("wrong bank account", published.requiredInfoMessage)
  }

  @Test
  fun `test SEP-31 stores supplied metadata and derives missing descriptions`() {
    val txn = givenSep31()

    handler.handle(
      params(
        "message" to "wrong bank account",
        "required_info_updates" to listOf("receiver_account_number", "type", "routing_number"),
        "required_info_updates_fields" to
          mapOf(
            "receiver_account_number" to mapOf("description" to "The account at the bank"),
            "type" to mapOf("choices" to listOf("SEPA", "SWIFT"), "optional" to true),
          ),
      )
    )

    verify(exactly = 1) { txn31Store.save(txn) }
    val expected =
      mapOf(
        "receiver_account_number" to AssetInfo.Field("The account at the bank", null, false),
        "type" to AssetInfo.Field("Type", listOf("SEPA", "SWIFT"), true),
        "routing_number" to AssetInfo.Field("Routing number", null, false),
      )
    assertEquals(PENDING_TRANSACTION_INFO_UPDATE.toString(), txn.status)
    assertEquals(expected, txn.requiredInfoUpdates.transaction)
    assertEquals("wrong bank account", txn.requiredInfoMessage)

    val published = publishedTransaction()
    assertEquals(PENDING_TRANSACTION_INFO_UPDATE, published.status)
    assertEquals(expected.keys, published.requiredInfoUpdates.toSet())
    assertEquals(expected, published.requiredInfoUpdatesFields)
    assertEquals("wrong bank account", published.message)
  }

  @Test
  fun `test a request without a message clears an older one`() {
    val txn6 = givenSep6(PENDING_TRANSACTION_INFO_UPDATE)
    txn6.requiredInfoMessage = "older"
    handler.handle(params("required_info_updates" to listOf("dest")))
    assertNull(txn6.requiredInfoMessage)

    val txn31 = givenSep31(PENDING_SENDER)
    txn31.requiredInfoMessage = "Transaction created"
    handler.handle(params("required_info_updates" to listOf("type")))
    assertNull(txn31.requiredInfoMessage)
  }

  @Test
  fun `test a second request replaces the requested fields`() {
    val txn = givenSep6(PENDING_TRANSACTION_INFO_UPDATE)
    txn.requiredInfoUpdates = listOf("dest")

    handler.handle(params("required_info_updates" to listOf("dest_extra")))

    assertEquals(listOf("dest_extra"), txn.requiredInfoUpdates)
  }

  @Test
  fun `test a missing or empty field list is refused, even with a stored one`() {
    val txn = givenSep6(PENDING_TRANSACTION_INFO_UPDATE)
    txn.requiredInfoUpdates = listOf("dest")

    for (request in listOf(params(), params("required_info_updates" to emptyList<String>()))) {
      val ex = assertThrows<InvalidParamsException> { handler.handle(request) }
      assertEquals(EMPTY_MESSAGE, ex.message)
    }

    assertEquals(listOf("dest"), txn.requiredInfoUpdates)
    assertNothingSaved()
  }

  @ParameterizedTest
  @ValueSource(strings = ["6", "31"])
  fun `test a null or blank field name is refused`(sep: String) {
    if (sep == "6") givenSep6() else givenSep31()

    for (name in listOf(null, "", "  ")) {
      val ex =
        assertThrows<BadRequestException> {
          handler.handle(params("required_info_updates" to listOf("dest", name)))
        }
      assertEquals(BLANK_NAME_MESSAGE, ex.message)
    }

    assertNothingSaved()
  }

  @ParameterizedTest
  @EnumSource(SepTransactionStatus::class)
  fun `test SEP-6 statuses`(status: SepTransactionStatus) {
    givenSep6(status)
    assertSupported(
      status,
      setOf(
        INCOMPLETE,
        PENDING_ANCHOR,
        PENDING_CUSTOMER_INFO_UPDATE,
        PENDING_TRANSACTION_INFO_UPDATE,
      ),
    )
  }

  @ParameterizedTest
  @EnumSource(SepTransactionStatus::class)
  fun `test SEP-31 statuses`(status: SepTransactionStatus) {
    givenSep31(status)
    assertSupported(
      status,
      setOf(
        PENDING_RECEIVER,
        PENDING_SENDER,
        PENDING_CUSTOMER_INFO_UPDATE,
        PENDING_TRANSACTION_INFO_UPDATE,
      ),
    )
  }

  @ParameterizedTest
  @EnumSource(SepTransactionStatus::class)
  fun `test SEP-24 is refused in every status`(status: SepTransactionStatus) {
    val txn =
      JdbcSep24Transaction().apply {
        id = TX_ID
        this.status = status.toString()
        kind = WITHDRAWAL.kind
      }
    every { txn24Store.findByTransactionId(TX_ID) } returns txn
    assertSupported(status, emptySet())
  }

  private fun assertSupported(status: SepTransactionStatus, supported: Set<SepTransactionStatus>) {
    val request = params("message" to "m", "required_info_updates" to listOf("dest"))
    if (status in supported) {
      handler.handle(request)
      assertEquals(PENDING_TRANSACTION_INFO_UPDATE, publishedTransaction().status)
    } else {
      val ex = assertThrows<InvalidRequestException> { handler.handle(request) }
      assert(
        ex.message!!.startsWith(
          "RPC method[request_transaction_info_update] is not supported. Status[$status]"
        )
      ) {
        ex.message!!
      }
      assertNothingSaved()
    }
  }

  @Test
  fun `test a user_action_required_by in the past is refused`() {
    givenSep6()

    val ex =
      assertThrows<InvalidParamsException> {
        handler.handle(
          params(
            "required_info_updates" to listOf("dest"),
            "user_action_required_by" to Instant.now().minusSeconds(60).toString(),
          )
        )
      }

    assertEquals("user_action_required_by can not be in the past", ex.message)
    assertNothingSaved()
  }
}
