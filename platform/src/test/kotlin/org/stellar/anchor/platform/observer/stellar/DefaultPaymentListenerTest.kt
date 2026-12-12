package org.stellar.anchor.platform.observer.stellar

import io.micrometer.core.instrument.Metrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.*
import io.mockk.impl.annotations.MockK
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.InvalidDataAccessResourceUsageException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.transaction.CannotCreateTransactionException
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.event.AnchorEvent
import org.stellar.anchor.api.exception.SepException
import org.stellar.anchor.api.platform.PlatformTransactionData
import org.stellar.anchor.api.sep.SepTransactionStatus
import org.stellar.anchor.api.shared.Amount
import org.stellar.anchor.api.shared.StellarPayment
import org.stellar.anchor.api.shared.StellarTransaction
import org.stellar.anchor.apiclient.PlatformApiClient
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.event.EventService
import org.stellar.anchor.event.EventService.EventQueue
import org.stellar.anchor.ledger.LedgerTransaction
import org.stellar.anchor.ledger.LedgerTransaction.LedgerOperation
import org.stellar.anchor.ledger.PaymentTransferEvent
import org.stellar.anchor.platform.config.RpcConfig
import org.stellar.anchor.platform.data.*
import org.stellar.anchor.platform.event.NoOpSession
import org.stellar.anchor.platform.service.AnchorMetrics
import org.stellar.anchor.platform.utils.AssetValidationUtils
import org.stellar.anchor.platform.utils.PaymentHelper
import org.stellar.anchor.sep24.Sep24Transaction
import org.stellar.anchor.sep31.Sep31Transaction
import org.stellar.anchor.sep6.Sep6Transaction
import org.stellar.anchor.util.AssetHelper.fromXdrAmount
import org.stellar.anchor.util.AssetHelper.getSep11AssetName
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log
import org.stellar.sdk.MuxedAccount
import org.stellar.sdk.StrKey
import org.stellar.sdk.TOID
import org.stellar.sdk.xdr.Asset
import org.stellar.sdk.xdr.AssetType.ASSET_TYPE_POOL_SHARE
import org.stellar.sdk.xdr.Memo
import org.stellar.sdk.xdr.MemoType.MEMO_TEXT
import org.stellar.sdk.xdr.OperationType
import org.stellar.sdk.xdr.XdrString

class DefaultPaymentListenerTest {
  @MockK(relaxed = true)
  private lateinit var paymentObservingAccountsManager: PaymentObservingAccountsManager
  @MockK(relaxed = true) private lateinit var sep31TransactionStore: JdbcSep31TransactionStore
  @MockK(relaxed = true) private lateinit var sep24TransactionStore: JdbcSep24TransactionStore
  @MockK(relaxed = true) private lateinit var sep6TransactionStore: JdbcSep6TransactionStore
  @MockK(relaxed = true) private lateinit var platformApiClient: PlatformApiClient
  @MockK(relaxed = true) private lateinit var rpcConfig: RpcConfig
  @MockK(relaxed = true) private lateinit var assetService: AssetService
  @MockK(relaxed = true) private lateinit var eventService: EventService
  @MockK(relaxed = true) private lateinit var eventSession: EventService.Session
  @MockK(relaxed = true) private lateinit var sacToAssetMapper: SacToAssetMapper

  private lateinit var paymentListener: DefaultPaymentListener

  private lateinit var xdrMemoText: Memo

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxUnitFun = true)

    xdrMemoText = Memo()
    xdrMemoText.discriminant = MEMO_TEXT
    xdrMemoText.text = XdrString("text")

    every { paymentObservingAccountsManager.lookupAndUpdate(any()) } returns true
    every { eventService.createSession(any(), EventQueue.TRANSACTION) } returns eventSession

    paymentListener =
      spyk(
        DefaultPaymentListener(
          paymentObservingAccountsManager,
          sep31TransactionStore,
          sep24TransactionStore,
          sep6TransactionStore,
          platformApiClient,
          rpcConfig,
          assetService,
          eventService,
          sacToAssetMapper,
        )
      )
  }

  @Test
  fun `test validate()`() {
    var event = createTestTransferEvent()
    var ledgerTransaction = event.ledgerTransaction
    // empty hash
    ledgerTransaction.hash = null
    var testPayment = ledgerTransaction.operations[0].paymentOperation

    assertFalse(paymentListener.validate(ledgerTransaction, testPayment, event))

    // null memo
    event = createTestTransferEvent()
    ledgerTransaction = event.ledgerTransaction
    ledgerTransaction.memo = null
    assertFalse(paymentListener.validate(ledgerTransaction, testPayment, event))

    // empty memo
    event = createTestTransferEvent()
    ledgerTransaction = event.ledgerTransaction
    ledgerTransaction.memo = Memo()
    ledgerTransaction.memo.discriminant = MEMO_TEXT
    ledgerTransaction.memo.text = XdrString("")
    assertFalse(paymentListener.validate(ledgerTransaction, testPayment, event))

    // unsupported asset type
    event = createTestTransferEvent()
    ledgerTransaction = event.ledgerTransaction
    testPayment = ledgerTransaction.operations[0].paymentOperation
    testPayment.asset = Asset()
    testPayment.asset.discriminant = ASSET_TYPE_POOL_SHARE
    assertFalse(paymentListener.validate(ledgerTransaction, testPayment, event))
  }

  @Test
  fun `test validate() rejects an invoke-host-function operation with no observed SAC balance change`() {
    val event = createTestInvokeHostFunctionTransferEvent(eventAsset = null)
    val ledgerTransaction = event.ledgerTransaction
    val invokeOp = ledgerTransaction.operations[0].invokeHostFunctionOperation

    assertFalse(paymentListener.validate(ledgerTransaction, invokeOp, event))
  }

  @Test
  fun `test validate() takes the asset and amount from the event for an invoke-host-function operation`() {
    val event =
      createTestInvokeHostFunctionTransferEvent(
        eventAsset = "native",
        ledgerAmount = BigInteger.valueOf(999_999_999_999L),
        eventAmount = BigInteger.valueOf(1),
      )
    val ledgerTransaction = event.ledgerTransaction
    val invokeOp = ledgerTransaction.operations[0].invokeHostFunctionOperation

    assertTrue(paymentListener.validate(ledgerTransaction, invokeOp, event))
    assertEquals("native", getSep11AssetName(invokeOp.getAsset(false)))
    assertEquals(BigInteger.valueOf(1), invokeOp.amount)
  }

  @Test
  fun `test onReceived() credits an invoke-host-function payment using the verified event amount, not the top-level declared amount`() {
    // Regression test for a router-style contract declaring a large top-level amount while only
    // actually forwarding a small verified amount to the real Stellar Asset Contract: the payment
    // must be credited from the verified amount, not rejected or credited from the forged one.
    val event =
      createTestInvokeHostFunctionTransferEvent(
        eventAsset = "native",
        ledgerAmount = BigInteger.valueOf(999_999_999_999L),
        eventAmount = BigInteger.valueOf(1),
      )
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("my_memo_1")
    ledgerTransaction.memo = xdrMemoText

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      listOf(JdbcSep31Transaction())
    every { paymentListener.handleSep31Transaction(any(), any(), any()) } answers {}

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      paymentListener.onReceived(event)

      assertEquals(
        0.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_AMOUNT_ASSET_MISMATCH.toString()).count(),
      )
      verify(exactly = 1) {
        paymentListener.handleSep31Transaction(
          ledgerTransaction,
          match { it.amount == BigInteger.valueOf(1) },
          any(),
        )
      }
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test validate() takes from and to from the event for an invoke-host-function operation`() {
    val event = createTestInvokeHostFunctionTransferEvent(eventAsset = "native")
    val verifiedFrom = "GCKFBEIYTKP5RDBKIXFJMA4GOUBBZ6EE7F6KF4LWE6BJN7KGRCTN6IZH"
    val verifiedTo = "GDRVLGOSWUD3IUZVZKK4QRDT6ZSZAHULP5Y32TDSI2FIRVHZC7QIHVKP"
    event.from = verifiedFrom
    event.to = verifiedTo
    val ledgerTransaction = event.ledgerTransaction
    val invokeOp = ledgerTransaction.operations[0].invokeHostFunctionOperation

    assertTrue(paymentListener.validate(ledgerTransaction, invokeOp, event))
    assertEquals(verifiedFrom, invokeOp.from)
    assertEquals(verifiedTo, invokeOp.to)
  }

  @Test
  fun `test onReceived() propagates a failed platform notification so the payment is retried`() {
    val event = createTestTransferEvent()
    xdrMemoText.text = XdrString("unique_memo")
    event.ledgerTransaction.memo = xdrMemoText

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(JdbcSep24Transaction().apply { id = "sep24-id" })
    every { paymentListener.handleSep24Transaction(any(), any(), any()) } throws
      IOException("platform unavailable")

    assertThrows(IOException::class.java) { paymentListener.onReceived(event) }
  }

  @Test
  fun `test onReceived() skips an event that fails with an unexpected error instead of throwing`() {
    val event = createTestTransferEvent()
    every { paymentListener.validate(any(), any(), any()) } throws IllegalStateException("bad data")

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      assertDoesNotThrow { paymentListener.onReceived(event) }
      assertEquals(
        1.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test onReceived() skips an event without a ledger transaction`() {
    val event = createTestTransferEvent()
    event.ledgerTransaction = null

    assertDoesNotThrow { paymentListener.onReceived(event) }
    verify { sep31TransactionStore wasNot Called }
  }

  @Test
  fun `test unsupported assets should not trigger any process`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    val poolShareAsset = Asset()
    poolShareAsset.discriminant = ASSET_TYPE_POOL_SHARE
    ledgerTransaction.operations[0].paymentOperation.asset = poolShareAsset

    paymentListener.onReceived(event)

    verify { sep31TransactionStore wasNot Called }
    verify { sep24TransactionStore wasNot Called }
    verify { sep6TransactionStore wasNot Called }
  }

  @Test
  fun `test handleSep31Transaction are called properly`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("my_memo_1")
    ledgerTransaction.memo = xdrMemoText

    val slotMemo = slot<String>()
    val slotAccount = slot<String>()
    val slotStatus = slot<String>()

    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        capture(slotAccount),
        capture(slotMemo),
        capture(slotStatus),
      )
    } returns listOf(JdbcSep31Transaction())

    every { paymentListener.handleSep31Transaction(any(), any(), any()) } answers {}

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_1",
        "pending_sender",
      )
    }

    verify(exactly = 1) { paymentListener.handleSep31Transaction(ledgerTransaction, any(), any()) }

    assertEquals("my_memo_1", slotMemo.captured)
    assertEquals("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364", slotAccount.captured)
    assertEquals("pending_sender", slotStatus.captured)
  }

  @Test
  fun `test handleSep24Transaction are called properly`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("my_memo_1")
    ledgerTransaction.memo = xdrMemoText

    val slotMemo = slot<String>()
    val slotAccount = slot<String>()
    val slotStatus = slot<String>()

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()

    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        capture(slotAccount),
        capture(slotMemo),
        capture(slotStatus),
      )
    } returns listOf(JdbcSep24Transaction())

    every { paymentListener.handleSep24Transaction(any(), any(), any()) } answers {}

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_1",
        "pending_user_transfer_start",
      )
    }

    verify(exactly = 1) { paymentListener.handleSep24Transaction(ledgerTransaction, any(), any()) }

    assertEquals("my_memo_1", slotMemo.captured)
    assertEquals("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364", slotAccount.captured)
    assertEquals("pending_user_transfer_start", slotStatus.captured)
  }

  @Test
  fun `test onReceived() ignores a SEP-24 payment whose stored amountExpected is out of range and still processes the next payment`() {
    val event = createTestTransferEvent()
    val payment = event.ledgerTransaction.operations[0].paymentOperation
    xdrMemoText.text = XdrString("my_memo_1")
    event.ledgerTransaction.memo = xdrMemoText

    // 1e20000000 is far above the payment, so checkAssetAmountSufficient tries to format it
    val poisoned = JdbcSep24Transaction()
    poisoned.id = "poisoned"
    poisoned.kind = "withdrawal"
    poisoned.amountInAsset = "stellar:" + getSep11AssetName(payment.asset)
    poisoned.amountExpected = "1e20000000"

    val valid = JdbcSep24Transaction()
    valid.id = "valid"
    valid.kind = "withdrawal"
    valid.amountInAsset = "stellar:" + getSep11AssetName(payment.asset)
    valid.amountExpected = fromXdrAmount(payment.amount)

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(poisoned) andThen listOf(valid)

    assertDoesNotThrow { paymentListener.onReceived(event) }
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }

    // the same listener keeps processing: the next payment, with a valid stored amount, is credited
    assertDoesNotThrow { paymentListener.onReceived(event) }
    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived("valid", any(), any(), any())
    }
    verify(exactly = 0) {
      platformApiClient.notifyOnchainFundsReceived("poisoned", any(), any(), any())
    }
  }

  @Test
  fun `test handleSep6Transaction are called properly`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("my_memo_1")
    ledgerTransaction.memo = xdrMemoText

    val slotMemo = slot<String>()
    val slotAccount = slot<String>()
    val slotStatus = slot<String>()

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns emptyList()
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        capture(slotAccount),
        capture(slotMemo),
        capture(slotStatus),
      )
    } returns listOf(JdbcSep6Transaction())

    every { paymentListener.handleSep6Transaction(any(), any(), any()) } answers {}

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_1",
        "pending_user_transfer_start",
      )
    }

    verify(exactly = 1) { paymentListener.handleSep6Transaction(ledgerTransaction, any(), any()) }

    assertEquals("my_memo_1", slotMemo.captured)
    assertEquals("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364", slotAccount.captured)
    assertEquals("pending_user_transfer_start", slotStatus.captured)
  }

  @Test
  fun `test validate() rejects a text memo containing a NUL byte and counts the skip`() {
    val event = createEventWithTextMemo("ab\u0000c")
    val payment = event.ledgerTransaction.operations[0].paymentOperation

    val registry = withMetrics {
      assertFalse(paymentListener.validate(event.ledgerTransaction, payment, event))
    }

    assertEquals(
      1.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )
  }

  @Test
  fun `test onReceived() does not query any transaction store for a text memo containing a NUL byte`() {
    val event = createEventWithTextMemo("ab\u0000c")

    assertDoesNotThrow { paymentListener.onReceived(event) }

    verify { sep31TransactionStore wasNot Called }
    verify { sep24TransactionStore wasNot Called }
    verify { sep6TransactionStore wasNot Called }
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test onReceived() routes a contract-to-muxed payment with a NUL text memo by the muxed id`() {
    val event = createEventWithTextMemo("ab\u0000c")
    val payment = event.ledgerTransaction.operations[0].paymentOperation
    payment.from = StrKey.encodeContract(ByteArray(32))
    payment.to =
      MuxedAccount(
          "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
          BigInteger.valueOf(42)
        )
        .address
    // The database rejects a NUL in a text parameter.
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), "ab\u0000c", any())
    } throws DataIntegrityViolationException("invalid byte sequence")

    val registry = withMetrics { assertDoesNotThrow { paymentListener.onReceived(event) } }

    verify(exactly = 0) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), "ab\u0000c", any())
    }
    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "42",
        "pending_sender",
      )
    }
    verify(exactly = 1) {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "42",
        "pending_user_transfer_start",
      )
    }
    assertEquals(
      0.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )
  }

  @Test
  fun `test onReceived() still queries the SEP-31 store for an ordinary text memo`() {
    val event = createEventWithTextMemo("ordinary_memo")

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "ordinary_memo",
        "pending_sender",
      )
    }
  }

  @Test
  fun `test onReceived() queries the SEP-31 store with the value of a RETURN memo`() {
    // HackerOne #4298194: a RETURN memo keeps its bytes in the return-hash arm.
    val bytes = ByteArray(32) { 7 }
    val event = createTestTransferEvent()
    event.ledgerTransaction.memo =
      Memo().apply {
        discriminant = org.stellar.sdk.xdr.MemoType.MEMO_RETURN
        retHash = org.stellar.sdk.xdr.Hash(bytes)
      }

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        java.util.Base64.getEncoder().encodeToString(bytes),
        "pending_sender",
      )
    }
  }

  private val underpaidAsset =
    "stellar:FOO:GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364"

  /**
   * A payment of 99 FOO for the memo `my_memo_1`, in a ledger transaction created at a fixed time.
   */
  private fun underpaidEvent(): PaymentTransferEvent {
    val event = createEventWithTextMemo("my_memo_1")
    val amount = BigInteger.valueOf(990_000_000L)
    event.amount = amount
    event.ledgerTransaction.operations[0].paymentOperation.amount = amount
    event.ledgerTransaction.createdAt = Instant.parse("2023-05-10T10:18:20Z")
    return event
  }

  /** A SEP-31 transaction waiting for 100 FOO, matched by [underpaidEvent]'s memo. */
  private fun pendingSep31(
    amountExpected: String? = "100.0000000",
    asset: String = underpaidAsset
  ) =
    JdbcSep31Transaction().apply {
      id = "sep31-underpaid"
      status = SepTransactionStatus.PENDING_SENDER.toString()
      toAccount = "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364"
      stellarMemo = "my_memo_1"
      stellarMemoType = "text"
      amountInAsset = asset
      this.amountExpected = amountExpected
    }

  private fun stubSep31(txn: JdbcSep31Transaction): CapturingSlot<Sep31Transaction> {
    val saved = slot<Sep31Transaction>()
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      listOf(txn)
    every { sep31TransactionStore.save(capture(saved)) } answers { firstArg() }
    return saved
  }

  @Test
  fun `test underpaid SEP-31 payment is appended to stellar_transactions and saved`() {
    val event = underpaidEvent()
    val saved = stubSep31(pendingSep31())

    paymentListener.onReceived(event)

    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    val entries = saved.captured.stellarTransactions
    assertEquals(listOf(event.ledgerTransaction.hash), entries.map { it.id })
    assertEquals(1, entries[0].payments.size)
    val payment = entries[0].payments[0]
    assertEquals(event.operationId, payment.id)
    assertEquals(
      Amount("99.0000000", "FOO:GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364"),
      payment.amount
    )
    assertEquals("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5", payment.sourceAccount)
    assertEquals(
      "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
      payment.destinationAccount
    )
  }

  @Test
  fun `test underpayment leaves status and amounts and transfer fields unchanged`() {
    val event = underpaidEvent()
    val txn =
      pendingSep31().apply {
        amountOut = "95.0000000"
        amountFee = "5.0000000"
        requiredInfoMessage = "waiting for the sender"
      }
    val saved = stubSep31(txn)

    paymentListener.onReceived(event)

    val txnAfter = saved.captured as JdbcSep31Transaction
    assertEquals(SepTransactionStatus.PENDING_SENDER.toString(), txnAfter.status)
    assertEquals("100.0000000", txnAfter.amountExpected)
    assertEquals("95.0000000", txnAfter.amountOut)
    assertEquals("5.0000000", txnAfter.amountFee)
    assertEquals("waiting for the sender", txnAfter.requiredInfoMessage)
    assertNull(txnAfter.amountIn)
    assertNull(txnAfter.transferReceivedAt)
    assertNull(txnAfter.stellarTransactionId)
  }

  @Test
  fun `test underpayment does not call the Platform API`() {
    stubSep31(pendingSep31())

    paymentListener.onReceived(underpaidEvent())

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsSent(any(), any(), any()) }
  }

  @Test
  fun `test underpayment publishes one transaction_status_changed event with the saved transaction`() {
    val event = underpaidEvent()
    stubSep31(pendingSep31())
    val published = slot<AnchorEvent>()
    every { eventSession.publish(capture(published)) } just Runs

    paymentListener.onReceived(event)

    verify(exactly = 1) { eventSession.publish(any()) }
    assertEquals(AnchorEvent.Type.TRANSACTION_STATUS_CHANGED, published.captured.type)
    assertEquals("31", published.captured.sep)
    assertNotEquals("sep31-underpaid", published.captured.id)
    assertDoesNotThrow { UUID.fromString(published.captured.id) }
    val transaction = published.captured.transaction
    assertEquals(PlatformTransactionData.Sep.SEP_31, transaction.sep)
    assertEquals(SepTransactionStatus.PENDING_SENDER, transaction.status)
    assertNull(transaction.amountIn.amount)
    assertEquals(
      listOf(event.ledgerTransaction.hash),
      transaction.stellarTransactions.map { it.id }
    )
  }

  @Test
  fun `test an underpayment past the payment cap is not recorded or published`() {
    val txn =
      pendingSep31().apply {
        stellarTransactions =
          listOf(
            StellarTransaction.builder()
              .id("pre-existing-underpayment-tx")
              .payments(
                (1..DefaultPaymentListener.MAX_RECORDED_UNDERPAYMENT_PAYMENTS).map {
                  StellarPayment.builder().id("p$it").build()
                }
              )
              .build()
          )
      }
    stubSep31(txn)

    paymentListener.onReceived(underpaidEvent())

    verify(exactly = 0) { eventSession.publish(any()) }
    verify(exactly = 0) { sep31TransactionStore.save(any()) }
  }

  @ParameterizedTest
  @ValueSource(ints = [20_000, 8_192])
  fun `test a stream of dust transactions on one withdrawal keeps its row bounded`(
    envelopeLength: Int
  ) {
    val txn = pendingSep31()
    val saved = stubSep31(txn)
    val cap = DefaultPaymentListener.MAX_RECORDED_UNDERPAYMENT_PAYMENTS

    (1..cap + 50).forEach { i ->
      val event = underpaidEvent()
      event.ledgerTransaction.hash = "%064x".format(i)
      event.ledgerTransaction.envelopeXdr = "A".repeat(envelopeLength)
      paymentListener.onReceived(event)
    }

    verify(exactly = cap) { sep31TransactionStore.save(any()) }
    verify(exactly = cap) { eventSession.publish(any()) }
    val entries = saved.captured.stellarTransactions
    assertEquals(cap, entries.size)
    entries.forEach { assertTrue(it.envelope == null || it.envelope.length <= 8_192) }
    assertTrue(GsonUtils.getInstance().toJson(entries).length < 1_000_000)
  }

  @Test
  fun `test underpayment still logs the insufficient amount error and counts it`() {
    val event = underpaidEvent()
    val ledgerTransaction = event.ledgerTransaction
    val payment = ledgerTransaction.operations[0].paymentOperation
    stubSep31(pendingSep31())

    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs

      val registry = withMetrics {
        assertFalse(
          paymentListener.checkAssetAmountSufficient(
            ledgerTransaction,
            payment,
            pendingSep31(),
            true
          )
        )
      }

      verify(exactly = 1) {
        Log.errorF(match { it.contains("amount was insufficient") }, *anyVararg())
      }
      assertEquals(
        1.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_AMOUNT_INSUFFICIENT.toString()).count(),
      )
    } finally {
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test a sufficient payment is credited and records nothing`() {
    val event = underpaidEvent()
    stubSep31(pendingSep31(amountExpected = "99.0000000"))

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "sep31-underpaid",
        event.ledgerTransaction.hash,
        any(),
        any()
      )
    }
    verify(exactly = 0) { sep31TransactionStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test a transaction without amount_expected is credited against amount_in and records nothing`() {
    val event = underpaidEvent()
    stubSep31(pendingSep31(amountExpected = null).apply { amountIn = "99.0000000" })

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "sep31-underpaid",
        event.ledgerTransaction.hash,
        any(),
        any()
      )
    }
    verify(exactly = 0) { sep31TransactionStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test SEP-31 asset mismatch records and publishes nothing`() {
    stubSep31(pendingSep31(asset = "stellar:native"))

    paymentListener.onReceived(underpaidEvent())

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
    verify(exactly = 0) { sep31TransactionStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test recorded underpayment entry equals the entry addStellarTransaction builds`() {
    val event = underpaidEvent()
    val saved = stubSep31(pendingSep31())

    paymentListener.onReceived(event)

    val expected = pendingSep31()
    PaymentHelper.addStellarTransaction(sacToAssetMapper, event.ledgerTransaction, expected)
    assertEquals(expected.stellarTransactions, saved.captured.stellarTransactions)
  }

  private fun stubSep24(txn: JdbcSep24Transaction): CapturingSlot<Sep24Transaction> {
    val saved = slot<Sep24Transaction>()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(txn)
    every { sep24TransactionStore.save(capture(saved)) } answers { firstArg() }
    return saved
  }

  private fun stubSep6(txn: JdbcSep6Transaction): CapturingSlot<Sep6Transaction> {
    val saved = slot<Sep6Transaction>()
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(txn)
    every { sep6TransactionStore.save(capture(saved)) } answers { firstArg() }
    return saved
  }

  private fun pendingSep24Withdrawal() =
    JdbcSep24Transaction().apply {
      id = "sep24-underpaid"
      kind = PlatformTransactionData.Kind.WITHDRAWAL.kind
      status = SepTransactionStatus.PENDING_USR_TRANSFER_START.toString()
      amountInAsset = underpaidAsset
      amountExpected = "100.0000000"
    }

  private fun pendingSep6Withdrawal(kind: String) =
    JdbcSep6Transaction().apply {
      id = "sep6-underpaid"
      this.kind = kind
      status = SepTransactionStatus.PENDING_USR_TRANSFER_START.toString()
      amountInAsset = underpaidAsset
      amountExpected = "100.0000000"
    }

  private fun assertRecordedAndAnnounced(
    hash: String,
    entries: List<StellarTransaction>,
    sep: String,
  ) {
    assertEquals(listOf(hash), entries.map { it.id })
    assertEquals(
      Amount("99.0000000", "FOO:GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364"),
      entries[0].payments[0].amount,
    )
    val published = slot<AnchorEvent>()
    verify(exactly = 1) { eventSession.publish(capture(published)) }
    assertEquals(sep, published.captured.sep)
    assertEquals(
      SepTransactionStatus.PENDING_USR_TRANSFER_START,
      published.captured.transaction.status,
    )
  }

  @Test
  fun `test underpaid SEP-24 withdrawal payment is appended to stellar_transactions and saved`() {
    val event = underpaidEvent()
    val saved = stubSep24(pendingSep24Withdrawal())

    paymentListener.onReceived(event)

    verify(exactly = 1) { sep24TransactionStore.save(any()) }
    assertRecordedAndAnnounced(
      event.ledgerTransaction.hash,
      saved.captured.stellarTransactions,
      "24"
    )
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test underpaid SEP-6 withdrawal payment is appended to stellar_transactions and saved`() {
    val event = underpaidEvent()
    val saved = stubSep6(pendingSep6Withdrawal(PlatformTransactionData.Kind.WITHDRAWAL.kind))

    paymentListener.onReceived(event)

    verify(exactly = 1) { sep6TransactionStore.save(any()) }
    assertRecordedAndAnnounced(
      event.ledgerTransaction.hash,
      saved.captured.stellarTransactions,
      "6"
    )
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test underpaid SEP-6 withdrawal-exchange payment is appended to stellar_transactions and saved`() {
    val event = underpaidEvent()
    val saved =
      stubSep6(pendingSep6Withdrawal(PlatformTransactionData.Kind.WITHDRAWAL_EXCHANGE.kind))

    paymentListener.onReceived(event)

    verify(exactly = 1) { sep6TransactionStore.save(any()) }
    assertRecordedAndAnnounced(
      event.ledgerTransaction.hash,
      saved.captured.stellarTransactions,
      "6"
    )
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test a transaction with neither amount_expected nor amount_in is not credited and records nothing`() {
    stubSep31(pendingSep31(amountExpected = null))

    paymentListener.onReceived(underpaidEvent())

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
    verify(exactly = 0) { sep31TransactionStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test SEP-24 withdrawal without amount_expected is checked against amount_in`() {
    val event = underpaidEvent()
    val saved =
      stubSep24(
        pendingSep24Withdrawal().apply {
          amountExpected = null
          amountIn = "100.0000000"
        }
      )

    paymentListener.onReceived(event)

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
    assertRecordedAndAnnounced(
      event.ledgerTransaction.hash,
      saved.captured.stellarTransactions,
      "24"
    )
  }

  @Test
  fun `test SEP-24 withdrawal with an empty amount_expected is checked against amount_in`() {
    stubSep24(
      pendingSep24Withdrawal().apply {
        amountExpected = ""
        amountIn = "100.0000000"
      }
    )

    paymentListener.onReceived(underpaidEvent())

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test SEP-24 withdrawal paying the full amount_in without amount_expected is credited`() {
    val event = underpaidEvent()
    stubSep24(
      pendingSep24Withdrawal().apply {
        amountExpected = null
        amountIn = "99.0000000"
      }
    )

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "sep24-underpaid",
        event.ledgerTransaction.hash,
        any(),
        any()
      )
    }
  }

  @Test
  fun `test SEP-24 withdrawal with neither amount_expected nor amount_in is not credited`() {
    stubSep24(pendingSep24Withdrawal().apply { amountExpected = null })

    paymentListener.onReceived(underpaidEvent())

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
    verify(exactly = 0) { sep24TransactionStore.save(any()) }
  }

  @Test
  fun `test SEP-6 withdrawal without amount_expected is checked against amount_in`() {
    val event = underpaidEvent()
    val saved =
      stubSep6(
        pendingSep6Withdrawal(PlatformTransactionData.Kind.WITHDRAWAL.kind).apply {
          amountExpected = null
          amountIn = "100.0000000"
        }
      )

    paymentListener.onReceived(event)

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
    assertRecordedAndAnnounced(
      event.ledgerTransaction.hash,
      saved.captured.stellarTransactions,
      "6"
    )
  }

  @Test
  fun `test SEP-6 withdrawal with neither amount_expected nor amount_in is not credited`() {
    stubSep6(
      pendingSep6Withdrawal(PlatformTransactionData.Kind.WITHDRAWAL_EXCHANGE.kind).apply {
        amountExpected = null
      }
    )

    paymentListener.onReceived(underpaidEvent())

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
    verify(exactly = 0) { sep6TransactionStore.save(any()) }
  }

  @Test
  fun `test checkAssetAmountSufficient still accepts an outgoing payment without amounts`() {
    val event = underpaidEvent()
    val payment = event.ledgerTransaction.operations[0].paymentOperation
    val deposit =
      JdbcSep24Transaction().apply {
        id = "sep24-deposit"
        kind = PlatformTransactionData.Kind.DEPOSIT.kind
        amountInAsset = underpaidAsset
      }

    assertTrue(
      paymentListener.checkAssetAmountSufficient(event.ledgerTransaction, payment, deposit, false)
    )
  }

  @Test
  fun `test payment one stroop below amount_expected is recorded`() {
    val event = underpaidEvent()
    val saved = stubSep31(pendingSep31(amountExpected = "99.0000001"))

    paymentListener.onReceived(event)

    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    assertEquals(
      listOf(event.ledgerTransaction.hash),
      saved.captured.stellarTransactions.map { it.id }
    )
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test underpayment matched through the muxed fallback is recorded`() {
    val event = underpaidEvent()
    val muxed =
      MuxedAccount(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        BigInteger.valueOf(1234)
      )
    event.ledgerTransaction.operations[0].paymentOperation.to = muxed.address
    val txn = pendingSep31()
    val saved = slot<Sep31Transaction>()
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "1234",
        any(),
      )
    } returns listOf(txn)
    every { sep31TransactionStore.save(capture(saved)) } answers { firstArg() }

    paymentListener.onReceived(event)

    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    assertEquals(
      muxed.address,
      saved.captured.stellarTransactions[0].payments[0].destinationAccount,
    )
    verify(exactly = 1) { eventSession.publish(any()) }
  }

  @Test
  fun `test underpaying path payment is recorded`() {
    val event = underpaidEvent()
    val payment = event.ledgerTransaction.operations[0].paymentOperation
    event.ledgerTransaction.operations =
      listOf(
        LedgerOperation.builder()
          .type(OperationType.PATH_PAYMENT_STRICT_SEND)
          .pathPaymentOperation(
            LedgerTransaction.LedgerPathPaymentOperation.builder()
              .type(OperationType.PATH_PAYMENT_STRICT_SEND)
              .id(payment.id)
              .asset(payment.asset)
              .amount(payment.amount)
              .sourceAccount(payment.sourceAccount)
              .from(payment.from)
              .to(payment.to)
              .build()
          )
          .build()
      )
    val saved = stubSep31(pendingSep31())

    paymentListener.onReceived(event)

    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    assertEquals(
      StellarPayment.Type.PATH_PAYMENT,
      saved.captured.stellarTransactions[0].payments[0].paymentType,
    )
    verify(exactly = 1) { eventSession.publish(any()) }
  }

  @Test
  fun `test second underpayment is recorded as its own entry without summing`() {
    val first = underpaidEvent()
    val second = underpaidEvent()
    val secondAmount = BigInteger.valueOf(10_000_000L)
    // the hash starts with the first one, so a prefix match would wrongly see it as recorded
    val secondHash = first.ledgerTransaction.hash + "ff"
    second.ledgerTransaction.hash = secondHash
    second.ledgerTransaction.operations[0].paymentOperation.amount = secondAmount
    second.amount = secondAmount
    val txn = pendingSep31()
    val saved = stubSep31(txn)

    paymentListener.onReceived(first)
    paymentListener.onReceived(second)

    verify(exactly = 2) { sep31TransactionStore.save(any()) }
    verify(exactly = 2) { eventSession.publish(any()) }
    val entries = saved.captured.stellarTransactions
    assertEquals(listOf(first.ledgerTransaction.hash, secondHash), entries.map { it.id })
    assertEquals("99.0000000", entries[0].payments[0].amount.amount)
    assertEquals("1.0000000", entries[1].payments[0].amount.amount)
    assertNull(saved.captured.amountIn)
  }

  @Test
  fun `test underpayment entry carries every payment operation of the transaction`() {
    val event = underpaidEvent()
    val first = event.ledgerTransaction.operations[0]
    val other =
      LedgerOperation.builder()
        .type(OperationType.PAYMENT)
        .paymentOperation(
          LedgerTransaction.LedgerPaymentOperation.builder()
            .id("other-operation")
            .asset(first.paymentOperation.asset)
            .amount(BigInteger.valueOf(5_000_000L))
            .sourceAccount(first.paymentOperation.sourceAccount)
            .from(first.paymentOperation.from)
            .to("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7")
            .build()
        )
        .build()
    event.ledgerTransaction.operations = listOf(first, other)
    val saved = stubSep31(pendingSep31())

    paymentListener.onReceived(event)

    assertEquals(
      listOf(first.paymentOperation.id, "other-operation"),
      saved.captured.stellarTransactions[0].payments.map { it.id },
    )
  }

  @Test
  fun `test underpayment save failure throws IOException and publishes nothing`() {
    stubSep31(pendingSep31())
    every { sep31TransactionStore.save(any()) } throws QueryTimeoutException("database down")

    assertThrows(IOException::class.java) { paymentListener.onReceived(underpaidEvent()) }

    verify(exactly = 0) { eventSession.publish(any()) }
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test underpayment publish failure throws IOException and keeps the record`() {
    val event = underpaidEvent()
    val saved = stubSep31(pendingSep31())
    every { eventSession.publish(any()) } throws SepException("queue down")

    assertThrows(IOException::class.java) { paymentListener.onReceived(event) }

    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    assertEquals(
      listOf(event.ledgerTransaction.hash),
      saved.captured.stellarTransactions.map { it.id }
    )
  }

  @Test
  fun `test underpayment failures are plain IOException`() {
    stubSep31(pendingSep31())
    every { sep31TransactionStore.save(any()) } throws QueryTimeoutException("database down")
    val saveFailure =
      assertThrows(IOException::class.java) { paymentListener.onReceived(underpaidEvent()) }

    stubSep31(pendingSep31())
    every { eventSession.publish(any()) } throws SepException("queue down")
    val publishFailure =
      assertThrows(IOException::class.java) { paymentListener.onReceived(underpaidEvent()) }

    assertEquals(IOException::class.java, saveFailure.javaClass)
    assertEquals(IOException::class.java, publishFailure.javaClass)
  }

  @Test
  fun `test underpayment with events disabled is saved without error`() {
    every { eventService.createSession(any(), EventQueue.TRANSACTION) } returns NoOpSession()
    val listener =
      DefaultPaymentListener(
        paymentObservingAccountsManager,
        sep31TransactionStore,
        sep24TransactionStore,
        sep6TransactionStore,
        platformApiClient,
        rpcConfig,
        assetService,
        eventService,
        sacToAssetMapper,
      )
    val event = underpaidEvent()
    val saved = stubSep31(pendingSep31())

    assertDoesNotThrow { listener.onReceived(event) }

    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    assertEquals(
      listOf(event.ledgerTransaction.hash),
      saved.captured.stellarTransactions.map { it.id }
    )
  }

  @Test
  fun `test underpayment optimistic lock conflict holds the cursor and the retry does nothing`() {
    val event = underpaidEvent()
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      listOf(pendingSep31()) andThen
      emptyList()
    every { sep31TransactionStore.save(any()) } throws
      OptimisticLockingFailureException("version changed by a concurrent credit")

    assertThrows(IOException::class.java) { paymentListener.onReceived(event) }
    assertDoesNotThrow { paymentListener.onReceived(event) }

    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test underpayment redelivered after a failed save is recorded and published once`() {
    val event = underpaidEvent()
    val saved = slot<Sep31Transaction>()
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } answers
      {
        listOf(pendingSep31())
      }
    every { sep31TransactionStore.save(capture(saved)) } throws
      QueryTimeoutException("database down") andThenAnswer
      {
        firstArg()
      }

    assertThrows(IOException::class.java) { paymentListener.onReceived(event) }
    verify(exactly = 0) { eventSession.publish(any()) }
    paymentListener.onReceived(event)

    assertEquals(
      listOf(event.ledgerTransaction.hash),
      saved.captured.stellarTransactions.map { it.id }
    )
    verify(exactly = 1) { eventSession.publish(any()) }
  }

  @Test
  fun `test underpayment already recorded is not appended again and is published again`() {
    val event = underpaidEvent()
    val txn = pendingSep31()
    PaymentHelper.recordStellarTransaction(sacToAssetMapper, event.ledgerTransaction, txn)
    val recorded = txn.stellarTransactions.toList()
    stubSep31(txn)

    paymentListener.onReceived(event)

    verify(exactly = 0) { sep31TransactionStore.save(any()) }
    assertEquals(recorded, txn.stellarTransactions)
    verify(exactly = 1) { eventSession.publish(any()) }
  }

  @Test
  fun `test other operations of one underpaying transaction publish a single event`() {
    val first = underpaidEvent()
    val firstOpId = first.ledgerTransaction.operations[0].paymentOperation.id
    val txn = pendingSep31()
    val saved = stubSep31(txn)

    paymentListener.onReceived(first)
    for (opIndex in 2..4) {
      val siblingOpId = TOID(ledgerSequence, applicationOrder, opIndex).toInt64().toString()
      val sibling = underpaidEvent()
      sibling.operationId = siblingOpId
      sibling.ledgerTransaction.operations[0].paymentOperation.id = siblingOpId
      paymentListener.onReceived(sibling)
    }

    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }
    assertEquals(
      listOf(firstOpId),
      saved.captured.stellarTransactions.flatMap { it.payments }.map { it.id },
    )
  }

  @Test
  fun `test underpayment save failing on the transaction manager throws IOException`() {
    stubSep31(pendingSep31())
    every { sep31TransactionStore.save(any()) } throws
      CannotCreateTransactionException("database unreachable")

    val thrown =
      assertThrows(IOException::class.java) { paymentListener.onReceived(underpaidEvent()) }

    assertEquals(IOException::class.java, thrown.javaClass)
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test underpayment publish failing with an unchecked exception throws IOException and keeps the record`() {
    val event = underpaidEvent()
    val saved = stubSep31(pendingSep31())
    every { eventSession.publish(any()) } throws IllegalStateException("producer closed")

    val thrown = assertThrows(IOException::class.java) { paymentListener.onReceived(event) }

    assertEquals(IOException::class.java, thrown.javaClass)
    verify(exactly = 1) { sep31TransactionStore.save(any()) }
    assertEquals(
      listOf(event.ledgerTransaction.hash),
      saved.captured.stellarTransactions.map { it.id }
    )
  }

  @Test
  fun `test underpayment recorded id that is a prefix of the payment hash is still recorded`() {
    val event = underpaidEvent()
    val hash = event.ledgerTransaction.hash
    for (otherId in listOf(hash.substring(0, 10), hash + "ff")) {
      clearMocks(sep31TransactionStore, eventSession, answers = false, recordedCalls = true)
      val txn = pendingSep31()
      txn.stellarTransactions =
        mutableListOf(StellarTransaction.builder().id(otherId).payments(mutableListOf()).build())
      val saved = stubSep31(txn)

      paymentListener.onReceived(event)

      verify(exactly = 1) { sep31TransactionStore.save(any()) }
      assertEquals(listOf(otherId, hash), saved.captured.stellarTransactions.map { it.id })
    }
  }

  /** Runs [block] with a fresh meter registry attached and returns that registry. */
  private fun withMetrics(block: () -> Unit): SimpleMeterRegistry {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      block()
    } finally {
      Metrics.removeRegistry(registry)
    }
    return registry
  }

  private fun createEventWithTextMemo(memo: String): PaymentTransferEvent {
    val event = createTestTransferEvent()
    xdrMemoText.text = XdrString(memo)
    event.ledgerTransaction.memo = xdrMemoText
    return event
  }

  /**
   * Asserts that [onReceived][DefaultPaymentListener.onReceived] fails with an IOException caused
   * by [cause], counts exactly one `lookup_failed` for [sep], and does not count a skipped event.
   */
  private fun assertLookupHeld(event: PaymentTransferEvent, cause: Throwable, sep: String) {
    lateinit var thrown: IOException
    val registry = withMetrics {
      thrown = assertThrows(IOException::class.java) { paymentListener.onReceived(event) }
    }

    assertSame(cause, thrown.cause)
    assertEquals(
      1.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_LOOKUP_FAILED.toString(), "sep", sep).count(),
    )
    assertEquals(
      0.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )
  }

  private val ledgerSequence = 1234567
  private val applicationOrder = 1
  private val testTOID = TOID(ledgerSequence, applicationOrder, 1)

  private fun createTestTransferEvent(): PaymentTransferEvent {
    val testAssetFoo =
      org.stellar.sdk.Asset.create(
        null,
        "FOO",
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
      )

    val ledgerTransaction =
      LedgerTransaction.builder()
        .hash("1ad62e48724426be96cf2cdb65d5dacb8fac2e403e50bedb717bfc8eaf05af30")
        .memo(xdrMemoText)
        .ledger(ledgerSequence.toLong())
        .operations(
          listOf(
            LedgerOperation.builder()
              .type(OperationType.PAYMENT)
              .paymentOperation(
                LedgerTransaction.LedgerPaymentOperation.builder()
                  .id(testTOID.toInt64().toString())
                  .asset(testAssetFoo.toXdr())
                  .amount(BigInteger.valueOf(1))
                  .sourceAccount("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
                  .from("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
                  .to("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364")
                  .build()
              )
              .build()
          )
        )
        .build()

    return PaymentTransferEvent.builder()
      .from("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
      .to("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364")
      .amount(BigInteger.valueOf(1))
      .sep11Asset(getSep11AssetName(testAssetFoo.toXdr()))
      .txHash("1ad62e48724426be96cf2cdb65d5dacb8fac2e403e50bedb717bfc8eaf05af30")
      .operationId(testTOID.toInt64().toString())
      .ledgerTransaction(ledgerTransaction)
      .build()
  }

  private fun createTestPathPaymentTransferEvent(
    eventAmount: BigInteger,
    ledgerAmount: BigInteger,
    eventAsset: String? = "native",
  ): PaymentTransferEvent {
    val nativeAsset = Asset()
    nativeAsset.discriminant = org.stellar.sdk.xdr.AssetType.ASSET_TYPE_NATIVE

    val ledgerTransaction =
      LedgerTransaction.builder()
        .hash("2bd62e48724426be96cf2cdb65d5dacb8fac2e403e50bedb717bfc8eaf05af31")
        .memo(xdrMemoText)
        .ledger(ledgerSequence.toLong())
        .operations(
          listOf(
            LedgerOperation.builder()
              .type(OperationType.PATH_PAYMENT_STRICT_SEND)
              .pathPaymentOperation(
                LedgerTransaction.LedgerPathPaymentOperation.builder()
                  .type(OperationType.PATH_PAYMENT_STRICT_SEND)
                  .id(testTOID.toInt64().toString())
                  .asset(nativeAsset)
                  .amount(ledgerAmount)
                  .sourceAccount("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
                  .from("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
                  .to("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364")
                  .build()
              )
              .build()
          )
        )
        .build()

    return PaymentTransferEvent.builder()
      .from("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
      .to("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364")
      .amount(eventAmount)
      .sep11Asset(eventAsset)
      .txHash("2bd62e48724426be96cf2cdb65d5dacb8fac2e403e50bedb717bfc8eaf05af31")
      .operationId(testTOID.toInt64().toString())
      .ledgerTransaction(ledgerTransaction)
      .build()
  }

  private fun createTestInvokeHostFunctionTransferEvent(
    eventAsset: String?,
    ledgerAmount: BigInteger = BigInteger.valueOf(1),
    eventAmount: BigInteger = BigInteger.valueOf(1),
  ): PaymentTransferEvent {
    val ledgerTransaction =
      LedgerTransaction.builder()
        .hash("3cd62e48724426be96cf2cdb65d5dacb8fac2e403e50bedb717bfc8eaf05af32")
        .memo(xdrMemoText)
        .ledger(ledgerSequence.toLong())
        .operations(
          listOf(
            LedgerOperation.builder()
              .type(OperationType.INVOKE_HOST_FUNCTION)
              .invokeHostFunctionOperation(
                LedgerTransaction.LedgerInvokeHostFunctionOperation.builder()
                  .contractId("CBIELTK6YBZJU5UP2WWQEUCYKLPU6AUNZ2BQ4WWFEIE3USCIHMXQDAMA")
                  .hostFunction("transfer")
                  .id(testTOID.toInt64().toString())
                  .amount(ledgerAmount)
                  .sourceAccount("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
                  .from("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
                  .to("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364")
                  .build()
              )
              .build()
          )
        )
        .build()

    return PaymentTransferEvent.builder()
      .from("GBT7YF22QEVUDUTBUIS2OWLTZMP7Z4J4ON6DCSHR3JXYTZRKCPXVV5J5")
      .to("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364")
      .amount(eventAmount)
      .sep11Asset(eventAsset)
      .txHash("3cd62e48724426be96cf2cdb65d5dacb8fac2e403e50bedb717bfc8eaf05af32")
      .operationId(testTOID.toInt64().toString())
      .ledgerTransaction(ledgerTransaction)
      .build()
  }

  @Test
  fun `test onReceived() processes PATH_PAYMENT_STRICT_SEND when event and ledger amounts and assets agree`() {
    val event =
      createTestPathPaymentTransferEvent(
        eventAmount = BigInteger.valueOf(42),
        ledgerAmount = BigInteger.valueOf(42)
      )
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("my_memo_1")
    ledgerTransaction.memo = xdrMemoText

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      listOf(JdbcSep31Transaction())
    every { paymentListener.handleSep31Transaction(any(), any(), any()) } answers {}

    paymentListener.onReceived(event)

    verify(exactly = 1) { paymentListener.handleSep31Transaction(ledgerTransaction, any(), any()) }
  }

  @Test
  fun `test onReceived() blocks PATH_PAYMENT_STRICT_SEND when ledger amount reflects attacker sendAmount instead of the true received amount`() {
    // Regression test for the PATH_PAYMENT_STRICT_SEND amount-spoofing vulnerability: the
    // ledger-parsed amount (what LedgerClientHelper resolved) claims the full expected amount,
    // but the independently-computed event amount (what the anchor actually received) is dust.
    val event =
      createTestPathPaymentTransferEvent(
        eventAmount = BigInteger.valueOf(1),
        ledgerAmount = BigInteger.valueOf(100_000_000_000L),
      )
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("my_memo_1")
    ledgerTransaction.memo = xdrMemoText

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      paymentListener.onReceived(event)

      verify { sep31TransactionStore wasNot Called }
      verify { sep24TransactionStore wasNot Called }
      verify { sep6TransactionStore wasNot Called }
      verify(exactly = 0) {
        platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any())
      }
      assertEquals(
        1.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_AMOUNT_ASSET_MISMATCH.toString()).count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test onReceived() blocks PATH_PAYMENT_STRICT_SEND when event and ledger assets disagree`() {
    val event =
      createTestPathPaymentTransferEvent(
        eventAmount = BigInteger.valueOf(42),
        ledgerAmount = BigInteger.valueOf(42),
        eventAsset = "USD:GISSUERXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX",
      )
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("my_memo_1")
    ledgerTransaction.memo = xdrMemoText

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      paymentListener.onReceived(event)

      verify { sep31TransactionStore wasNot Called }
      verify { sep24TransactionStore wasNot Called }
      verify { sep6TransactionStore wasNot Called }
      assertEquals(
        1.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_AMOUNT_ASSET_MISMATCH.toString()).count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test if Sep31 findAllByToAccountAndMemoAndStatus throws an exception, we shouldn't trigger any updates`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction

    xdrMemoText.text = XdrString("my_memo_3")
    ledgerTransaction.memo = xdrMemoText

    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_3",
        "pending_sender",
      )
    } throws RuntimeException("Something went wrong")

    val registry = withMetrics { paymentListener.onReceived(event) }

    assertEquals(
      1.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )

    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_3",
        "pending_sender",
      )
    }

    verify(exactly = 0) {
      paymentListener.handleSep31Transaction(
        ledgerTransaction,
        ledgerTransaction.operations[0].paymentOperation,
        any(),
      )
    }
  }

  @Test
  fun `test if Sep24 findAllByWithdrawAnchorAccountAndMemoAndStatus throws an exception, we shouldn't trigger any updates`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction

    xdrMemoText.text = XdrString("my_memo_3")
    ledgerTransaction.memo = xdrMemoText

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_3",
        "pending_user_transfer_start",
      )
    } throws RuntimeException("Something went wrong")

    val registry = withMetrics { paymentListener.onReceived(event) }

    assertEquals(
      1.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )

    verify(exactly = 1) {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_3",
        "pending_user_transfer_start",
      )
    }

    verify(exactly = 0) {
      paymentListener.handleSep24Transaction(
        ledgerTransaction,
        ledgerTransaction.operations[0].paymentOperation,
        any(),
      )
    }
  }

  @Test
  fun `test if Sep6 findAllByWithdrawAnchorAccountAndMemoAndStatus throws an exception, we shouldn't trigger any updates`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction

    xdrMemoText.text = XdrString("my_memo_3")
    ledgerTransaction.memo = xdrMemoText

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns emptyList()
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_3",
        "pending_user_transfer_start",
      )
    } throws RuntimeException("Something went wrong")

    val registry = withMetrics { paymentListener.onReceived(event) }

    assertEquals(
      1.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )

    verify(exactly = 1) {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_3",
        "pending_user_transfer_start",
      )
    }

    verify(exactly = 0) {
      paymentListener.handleSep6Transaction(
        ledgerTransaction,
        ledgerTransaction.operations[0].paymentOperation,
        any(),
      )
    }
  }

  @Test
  fun `test if the Sep31 lookup throws a non-database error, the Sep24 and Sep6 lookups still run`() {
    val event = createEventWithTextMemo("my_memo_3")

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      IllegalArgumentException("bad data")

    val registry = withMetrics { paymentListener.onReceived(event) }

    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any())
    }
    verify(exactly = 1) {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_3",
        "pending_user_transfer_start",
      )
    }
    verify(exactly = 1) {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_3",
        "pending_user_transfer_start",
      )
    }
    assertEquals(
      1.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )
  }

  @Test
  fun `test the lookup failed counter keeps the metric name operators alert on`() {
    assertEquals(
      "payment_observer.lookup_failed",
      AnchorMetrics.PAYMENT_OBSERVER_LOOKUP_FAILED.toString(),
    )
  }

  @Test
  fun `test onReceived() holds the payment when the Sep31 lookup throws a QueryTimeoutException`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = QueryTimeoutException("timeout")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      cause

    assertLookupHeld(event, cause, "31")
  }

  @Test
  fun `test onReceived() holds the payment when the Sep24 lookup throws a QueryTimeoutException`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = QueryTimeoutException("timeout")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } throws cause

    assertLookupHeld(event, cause, "24")
  }

  @Test
  fun `test onReceived() holds the payment when the Sep6 lookup throws a QueryTimeoutException`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = QueryTimeoutException("timeout")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns emptyList()
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } throws cause

    assertLookupHeld(event, cause, "6")
  }

  @Test
  fun `test onReceived() holds the payment on the permission error from the reported PoC and runs no later lookup`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = InvalidDataAccessResourceUsageException("permission denied for table")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      cause

    assertLookupHeld(event, cause, "31")

    verify { sep24TransactionStore wasNot Called }
    verify { sep6TransactionStore wasNot Called }
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test onReceived() holds the payment when the lookup throws a TransactionException`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = CannotCreateTransactionException("could not open connection")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      cause

    assertLookupHeld(event, cause, "31")
  }

  @Test
  fun `test onReceived() holds the payment when the muxed fallback lookup throws a DataAccessException`() {
    val event = createEventWithTextMemo("my_memo_5")
    val muxedTo =
      MuxedAccount(
          "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
          BigInteger.valueOf(42)
        )
        .address
    event.ledgerTransaction.operations[0].paymentOperation.to = muxedTo
    val cause = QueryTimeoutException("timeout")
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(muxedTo, "my_memo_5", any())
    } returns emptyList()
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "42",
        any(),
      )
    } throws cause
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    } throws cause

    assertLookupHeld(event, cause, "31")
  }

  @Test
  fun `test onReceived() credits a payment exactly once when the database recovers on the retry`() {
    val event = createEventWithTextMemo("my_memo_5")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      CannotGetJdbcConnectionException("pool exhausted", SQLException("timeout")) andThen
      listOf(JdbcSep31Transaction().apply { id = "sep31-retried" })
    every { paymentListener.checkAssetAmountSufficient(any(), any(), any(), any()) } returns true

    assertThrows(IOException::class.java) { paymentListener.onReceived(event) }
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "sep31-retried",
        event.ledgerTransaction.hash,
        any(),
        any(),
      )
    }
  }

  @Test
  fun `test onReceived() rethrows a failed platform notification unchanged and does not count a lookup failure`() {
    val event = createEventWithTextMemo("my_memo_5")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      listOf(JdbcSep31Transaction().apply { id = "sep31-id" })
    every { paymentListener.handleSep31Transaction(any(), any(), any()) } throws
      IOException("platform unavailable")

    val registry = withMetrics {
      val thrown = assertThrows(IOException::class.java) { paymentListener.onReceived(event) }
      assertEquals("platform unavailable", thrown.message)
    }

    assertEquals(
      0.0,
      registry
        .counter(AnchorMetrics.PAYMENT_OBSERVER_LOOKUP_FAILED.toString(), "sep", "31")
        .count(),
    )
  }

  @Test
  fun `test onReceived() holds the payment when the probe fails with a non-database error`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = QueryTimeoutException("timeout")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      cause
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    } throws IllegalStateException("probe failed")

    assertLookupHeld(event, cause, "31")
  }

  @Test
  fun `test onReceived() credits the payment without a hold or a skip when the retry succeeds after the probe`() {
    val event = createEventWithTextMemo("my_memo_5")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      QueryTimeoutException("timeout") andThen
      listOf(JdbcSep31Transaction().apply { id = "sep31-blip" })
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    } returns emptyList()
    every { paymentListener.checkAssetAmountSufficient(any(), any(), any(), any()) } returns true

    val registry = withMetrics { paymentListener.onReceived(event) }

    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "sep31-blip",
        event.ledgerTransaction.hash,
        any(),
        any(),
      )
    }
    assertEquals(
      0.0,
      registry
        .counter(AnchorMetrics.PAYMENT_OBSERVER_LOOKUP_FAILED.toString(), "sep", "31")
        .count(),
    )
    assertEquals(
      0.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )
  }

  @Test
  fun `test onReceived() skips a payment whose own input breaks the Sep31 lookup and still runs the later lookups`() {
    val event = createEventWithTextMemo("my_memo_5")
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), "my_memo_5", any())
    } throws DataIntegrityViolationException("bad parameter")
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    } returns emptyList()

    val registry = withMetrics { assertDoesNotThrow { paymentListener.onReceived(event) } }

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
    assertEquals(
      1.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )
    assertEquals(
      0.0,
      registry
        .counter(AnchorMetrics.PAYMENT_OBSERVER_LOOKUP_FAILED.toString(), "sep", "31")
        .count(),
    )
    verify(exactly = 1) {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_5",
        "pending_user_transfer_start",
      )
    }
    verify(exactly = 1) {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_5",
        "pending_user_transfer_start",
      )
    }
  }

  @Test
  fun `test the probe repeats the same Sep24 lookup with the same account and status and the fixed memo`() {
    val event = createEventWithTextMemo("my_memo_5")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        any(),
        "my_memo_5",
        any()
      )
    } throws DataIntegrityViolationException("bad parameter")
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    } returns emptyList()

    paymentListener.onReceived(event)

    verify(exactly = 2) {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        "pending_user_transfer_start",
      )
    }
    verify(exactly = 2) {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_5",
        "pending_user_transfer_start",
      )
    }
  }

  @Test
  fun `test a skipped poison payment is logged at ERROR with its identifiers`() {
    val event = createEventWithTextMemo("my_memo_5")
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), "my_memo_5", any())
    } throws DataIntegrityViolationException("bad parameter")
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    } returns emptyList()

    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs

      paymentListener.onReceived(event)

      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("this payment only") },
          "31",
          event.ledgerTransaction.hash,
          event.operationId,
          "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        )
      }
    } finally {
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test onReceived() runs no probe when the lookup finds nothing`() {
    val event = createEventWithTextMemo("my_memo_5")

    paymentListener.onReceived(event)

    verify(exactly = 0) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    }
    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any())
    }
  }

  @Test
  fun `test onReceived() treats a DataAccessException wrapped in another RuntimeException as a non-database failure`() {
    val event = createEventWithTextMemo("my_memo_5")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      RuntimeException("wrapped", QueryTimeoutException("timeout"))

    val registry = withMetrics { assertDoesNotThrow { paymentListener.onReceived(event) } }

    assertEquals(
      1.0,
      registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
    )
    assertEquals(
      0.0,
      registry
        .counter(AnchorMetrics.PAYMENT_OBSERVER_LOOKUP_FAILED.toString(), "sep", "31")
        .count(),
    )
    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any())
    }
  }

  @Test
  fun `test onReceived() holds the payment when the database fails again on the probe after the retry`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = QueryTimeoutException("timeout")
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), "my_memo_5", any())
    } throws cause
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    } returns emptyList() andThenThrows IllegalStateException("database failed again")

    assertLookupHeld(event, cause, "31")

    verify(exactly = 2) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    }
  }

  @Test
  fun `test onReceived() holds a connection failure on the retry without a second probe`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = CannotGetJdbcConnectionException("pool exhausted", SQLException("timeout"))
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), "my_memo_5", any())
    } throws QueryTimeoutException("timeout") andThenThrows cause
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    } returns emptyList()

    assertLookupHeld(event, cause, "31")

    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    }
  }

  @Test
  fun `test onReceived() holds a connection failure without running a probe`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = CannotGetJdbcConnectionException("pool exhausted", SQLException("timeout"))
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      cause

    assertLookupHeld(event, cause, "31")

    verify(exactly = 0) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        any(),
        DefaultPaymentListener.LOOKUP_PROBE_MEMO,
        any(),
      )
    }
  }

  @Test
  fun `test a held payment logs the root-cause database exception`() {
    val event = createEventWithTextMemo("my_memo_5")
    val cause = QueryTimeoutException("timeout")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } throws
      cause

    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs
      every { Log.errorEx(any<Throwable>()) } just Runs
      every { Log.errorEx(any<String>(), any()) } just Runs

      assertThrows(IOException::class.java) { paymentListener.onReceived(event) }

      verify(exactly = 1) { Log.errorEx(cause) }
      verify(exactly = 1) { Log.errorEx("The probe lookup failed too.", any()) }
    } finally {
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test If asset code from the fetched tx is different, don't trigger event`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction

    xdrMemoText.text = XdrString("my_memo_4")
    ledgerTransaction.memo = xdrMemoText
    val sep31TxMock = JdbcSep31Transaction()
    sep31TxMock.amountInAsset = "BAR"
    sep31TxMock.amountIn = "1"

    val slotMemo = slot<String>()
    val slotAccount = slot<String>()
    val slotStatus = slot<String>()
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        capture(slotAccount),
        capture(slotMemo),
        capture(slotStatus),
      )
    } returns listOf(sep31TxMock)
    paymentListener.onReceived(event)
    verify(exactly = 1) {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "my_memo_4",
        "pending_sender",
      )
    }
    assertEquals("my_memo_4", slotMemo.captured)
    assertEquals("GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364", slotAccount.captured)
    assertEquals("pending_sender", slotStatus.captured)
  }

  @Test
  fun `test handleSep31Transaction`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction

    val testPayment = testTxn.operations[0].paymentOperation
    val testJdbcSepTransaction = JdbcSep31Transaction()
    testJdbcSepTransaction.id = "123"

    every {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    } returns true

    paymentListener.handleSep31Transaction(testTxn, testPayment, testJdbcSepTransaction)

    verify(exactly = 1) {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    }

    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "123",
        testTxn.hash,
        fromXdrAmount(testPayment.amount).toString(),
        any(),
      )
    }
  }

  @Test
  fun `test checkAssetAmountSufficient rejects a payment smaller than amountExpected and increments the metric`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction
    val testPayment = testTxn.operations[0].paymentOperation

    val testJdbcSepTransaction = JdbcSep31Transaction()
    testJdbcSepTransaction.id = "123"
    testJdbcSepTransaction.status = SepTransactionStatus.PENDING_SENDER.toString()
    testJdbcSepTransaction.amountInAsset = "stellar:" + getSep11AssetName(testPayment.asset)
    testJdbcSepTransaction.amountExpected = fromXdrAmount(testPayment.amount + BigInteger.ONE)

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      val sufficient =
        paymentListener.checkAssetAmountSufficient(
          testTxn,
          testPayment,
          testJdbcSepTransaction,
          true,
        )

      assertFalse(sufficient)
      assertEquals(
        1.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_AMOUNT_INSUFFICIENT.toString()).count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test checkAssetAmountSufficient logs the expected and received amounts at full precision`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction
    val testPayment = testTxn.operations[0].paymentOperation

    val testJdbcSepTransaction = JdbcSep31Transaction()
    testJdbcSepTransaction.id = "123"
    testJdbcSepTransaction.status = SepTransactionStatus.PENDING_SENDER.toString()
    testJdbcSepTransaction.amountInAsset = "stellar:" + getSep11AssetName(testPayment.asset)
    val expected = fromXdrAmount(testPayment.amount + BigInteger.ONE)
    testJdbcSepTransaction.amountExpected = expected
    val received = fromXdrAmount(testPayment.amount)

    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs

      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)

      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("amount was insufficient") },
          any(),
          any(),
          any(),
          BigDecimal(expected).toPlainString(),
          BigDecimal(received).toPlainString(),
        )
      }
    } finally {
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test checkAssetAmountSufficient rejects a withdrawal paid in the wrong asset even when the amount is sufficient`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction
    val testPayment = testTxn.operations[0].paymentOperation

    val testJdbcSepTransaction = JdbcSep31Transaction()
    testJdbcSepTransaction.id = "123"
    testJdbcSepTransaction.amountInAsset = "stellar:SRT:GISSUER"
    testJdbcSepTransaction.amountExpected = fromXdrAmount(testPayment.amount)

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      val sufficient =
        paymentListener.checkAssetAmountSufficient(
          testTxn,
          testPayment,
          testJdbcSepTransaction,
          true,
        )

      assertFalse(sufficient)
      assertEquals(
        1.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_AMOUNT_ASSET_MISMATCH.toString()).count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test checkAssetAmountSufficient does not reject a deposit despite the on-chain vs off-chain asset representations differing`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction
    val testPayment = testTxn.operations[0].paymentOperation

    val testJdbcSepTransaction = JdbcSep24Transaction()
    testJdbcSepTransaction.id = "123"
    testJdbcSepTransaction.kind = PlatformTransactionData.Kind.DEPOSIT.kind
    testJdbcSepTransaction.amountInAsset = "iso4217:USD"
    testJdbcSepTransaction.amountExpected = fromXdrAmount(testPayment.amount)

    val sufficient =
      paymentListener.checkAssetAmountSufficient(
        testTxn,
        testPayment,
        testJdbcSepTransaction,
        false
      )

    assertTrue(sufficient)
  }

  @Test
  fun `test handleSep31Transaction does not notify onchain funds received when the payment is insufficient`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction

    val testPayment = testTxn.operations[0].paymentOperation
    val testJdbcSepTransaction = JdbcSep31Transaction()
    testJdbcSepTransaction.id = "123"

    every {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    } returns false

    paymentListener.handleSep31Transaction(testTxn, testPayment, testJdbcSepTransaction)

    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test handleSep24Transaction WITHDRAWAL`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction

    val testPayment = testTxn.operations[0].paymentOperation
    val testJdbcSepTransaction = JdbcSep24Transaction()
    testJdbcSepTransaction.id = "123"
    testJdbcSepTransaction.kind = PlatformTransactionData.Kind.WITHDRAWAL.kind
    every {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    } returns true

    paymentListener.handleSep24Transaction(testTxn, testPayment, testJdbcSepTransaction)

    verify(exactly = 1) {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    }
    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "123",
        testTxn.hash,
        fromXdrAmount(testPayment.amount).toString(),
        any(),
      )
    }
  }

  @Test
  fun `test handleSep24Transaction DEPOSIT`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction

    val testPayment = testTxn.operations[0].paymentOperation
    val testJdbcSepTransaction = JdbcSep24Transaction()
    testJdbcSepTransaction.id = "123"
    testJdbcSepTransaction.kind = PlatformTransactionData.Kind.DEPOSIT.kind

    every {
      paymentListener.checkAssetAmountSufficient(
        testTxn,
        testPayment,
        testJdbcSepTransaction,
        false,
      )
    } returns true

    paymentListener.handleSep24Transaction(testTxn, testPayment, testJdbcSepTransaction)

    verify(exactly = 1) {
      paymentListener.checkAssetAmountSufficient(
        testTxn,
        testPayment,
        testJdbcSepTransaction,
        false,
      )
    }
    verify(exactly = 1) { platformApiClient.notifyOnchainFundsSent("123", testTxn.hash, any()) }
  }

  @Test
  fun `test handleSep6Transaction WITHDRAWAL`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction

    val testPayment = testTxn.operations[0].paymentOperation
    val testJdbcSepTransaction = JdbcSep6Transaction()
    testJdbcSepTransaction.id = "123"

    testJdbcSepTransaction.kind = PlatformTransactionData.Kind.WITHDRAWAL.kind

    every {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    } returns true

    paymentListener.handleSep6Transaction(testTxn, testPayment, testJdbcSepTransaction)

    verify(exactly = 1) {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    }
    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "123",
        testTxn.hash,
        fromXdrAmount(testPayment.amount).toString(),
        any(),
      )
    }
  }

  @Test
  fun `test handleSep6Transaction DEPOSIT`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction
    val testPayment = testTxn.operations[0].paymentOperation
    val testJdbcSepTransaction = JdbcSep6Transaction()
    testJdbcSepTransaction.id = "123"

    testJdbcSepTransaction.kind = PlatformTransactionData.Kind.DEPOSIT.kind

    every {
      paymentListener.checkAssetAmountSufficient(
        testTxn,
        testPayment,
        testJdbcSepTransaction,
        false,
      )
    } returns true

    paymentListener.handleSep6Transaction(testTxn, testPayment, testJdbcSepTransaction)

    verify(exactly = 1) {
      paymentListener.checkAssetAmountSufficient(
        testTxn,
        testPayment,
        testJdbcSepTransaction,
        false,
      )
    }
    verify(exactly = 1) { platformApiClient.notifyOnchainFundsSent("123", testTxn.hash, any()) }
  }

  @Test
  fun `test handleSep6Transaction WITHDRAWAL_EXCHANGE`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction

    val testPayment = testTxn.operations[0].paymentOperation
    val testJdbcSepTransaction = JdbcSep6Transaction()
    testJdbcSepTransaction.id = "123"

    testJdbcSepTransaction.kind = PlatformTransactionData.Kind.WITHDRAWAL_EXCHANGE.kind

    every {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    } returns true

    paymentListener.handleSep6Transaction(testTxn, testPayment, testJdbcSepTransaction)

    verify(exactly = 1) {
      paymentListener.checkAssetAmountSufficient(testTxn, testPayment, testJdbcSepTransaction, true)
    }
    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived(
        "123",
        testTxn.hash,
        fromXdrAmount(testPayment.amount).toString(),
        any(),
      )
    }
  }

  @Test
  fun `test handleSep6Transaction DEPOSIT_EXCHANGE`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction
    val testPayment = testTxn.operations[0].paymentOperation
    val testJdbcSepTransaction = JdbcSep6Transaction()
    testJdbcSepTransaction.id = "123"

    testJdbcSepTransaction.kind = PlatformTransactionData.Kind.DEPOSIT_EXCHANGE.kind

    every {
      paymentListener.checkAssetAmountSufficient(
        testTxn,
        testPayment,
        testJdbcSepTransaction,
        false,
      )
    } returns true

    paymentListener.handleSep6Transaction(testTxn, testPayment, testJdbcSepTransaction)

    verify(exactly = 1) {
      paymentListener.checkAssetAmountSufficient(
        testTxn,
        testPayment,
        testJdbcSepTransaction,
        false,
      )
    }
    verify(exactly = 1) { platformApiClient.notifyOnchainFundsSent("123", testTxn.hash, any()) }
  }

  @Test
  fun `test checkAssetAmountSufficient rejects a withdrawal exchange paid in the wrong asset even when the amount is sufficient`() {
    val event = createTestTransferEvent()
    val testTxn = event.ledgerTransaction
    val testPayment = testTxn.operations[0].paymentOperation

    val testJdbcSepTransaction = JdbcSep6Transaction()
    testJdbcSepTransaction.id = "123"
    testJdbcSepTransaction.kind = PlatformTransactionData.Kind.WITHDRAWAL_EXCHANGE.kind
    testJdbcSepTransaction.amountInAsset = "stellar:SRT:GISSUER"
    testJdbcSepTransaction.amountExpected = fromXdrAmount(testPayment.amount)

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      val sufficient =
        paymentListener.checkAssetAmountSufficient(
          testTxn,
          testPayment,
          testJdbcSepTransaction,
          true,
        )

      assertFalse(sufficient)
      assertEquals(
        1.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_AMOUNT_ASSET_MISMATCH.toString()).count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test ambiguous SEP-24 routing does not route payment and increments metric`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("dup_memo")
    ledgerTransaction.memo = xdrMemoText

    val txn1 = JdbcSep24Transaction().apply { id = "sep24-id-1" }
    val txn2 = JdbcSep24Transaction().apply { id = "sep24-id-2" }

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(txn1, txn2)

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs

      paymentListener.onReceived(event)

      verify(exactly = 0) {
        platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any())
      }
      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("Ambiguous SEP-24") },
          any(),
          any(),
          any(),
          any(),
          any(),
          match { it.toString().contains("sep24-id-1") && it.toString().contains("sep24-id-2") },
        )
      }
      assertEquals(
        1.0,
        registry
          .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", "24")
          .count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test ambiguous SEP-6 routing does not route payment and increments metric`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("dup_memo")
    ledgerTransaction.memo = xdrMemoText

    val txn1 = JdbcSep6Transaction().apply { id = "sep6-id-1" }
    val txn2 = JdbcSep6Transaction().apply { id = "sep6-id-2" }

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns emptyList()
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(txn1, txn2)

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs

      paymentListener.onReceived(event)

      verify(exactly = 0) {
        platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any())
      }
      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("Ambiguous SEP-6") },
          any(),
          any(),
          any(),
          any(),
          any(),
          match { it.toString().contains("sep6-id-1") && it.toString().contains("sep6-id-2") },
        )
      }
      assertEquals(
        1.0,
        registry
          .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", "6")
          .count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test ambiguous SEP-31 routing does not route payment and increments metric`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("dup_memo")
    ledgerTransaction.memo = xdrMemoText

    val txn1 = JdbcSep31Transaction().apply { id = "sep31-id-1" }
    val txn2 = JdbcSep31Transaction().apply { id = "sep31-id-2" }

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      listOf(txn1, txn2)

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs

      paymentListener.onReceived(event)

      verify(exactly = 0) {
        platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any())
      }
      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("Ambiguous SEP-31") },
          any(),
          any(),
          any(),
          any(),
          any(),
          match { it.toString().contains("sep31-id-1") && it.toString().contains("sep31-id-2") },
        )
      }
      assertEquals(
        1.0,
        registry
          .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", "31")
          .count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test single-match SEP-24 routes payment and does not increment ambiguous metric`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("unique_memo")
    ledgerTransaction.memo = xdrMemoText

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(JdbcSep24Transaction().apply { id = "sep24-id-only" })
    every { paymentListener.handleSep24Transaction(any(), any(), any()) } answers {}

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      paymentListener.onReceived(event)

      verify(exactly = 1) {
        paymentListener.handleSep24Transaction(ledgerTransaction, any(), any())
      }
      assertEquals(
        0.0,
        registry
          .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", "24")
          .count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test single-match SEP-6 routes payment and does not increment ambiguous metric`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("unique_memo")
    ledgerTransaction.memo = xdrMemoText

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns emptyList()
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(JdbcSep6Transaction().apply { id = "sep6-id-only" })
    every { paymentListener.handleSep6Transaction(any(), any(), any()) } answers {}

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      paymentListener.onReceived(event)

      verify(exactly = 1) { paymentListener.handleSep6Transaction(ledgerTransaction, any(), any()) }
      assertEquals(
        0.0,
        registry
          .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", "6")
          .count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test single-match SEP-31 routes payment and does not increment ambiguous metric`() {
    val event = createTestTransferEvent()
    val ledgerTransaction = event.ledgerTransaction
    xdrMemoText.text = XdrString("unique_memo")
    ledgerTransaction.memo = xdrMemoText

    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      listOf(JdbcSep31Transaction().apply { id = "sep31-id-only" })
    every { paymentListener.handleSep31Transaction(any(), any(), any()) } answers {}

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      paymentListener.onReceived(event)

      verify(exactly = 1) {
        paymentListener.handleSep31Transaction(ledgerTransaction, any(), any())
      }
      assertEquals(
        0.0,
        registry
          .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", "31")
          .count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  // ---- ANCHOR-1323: one payment is never credited to a row of another protocol ----

  private fun eventWithMemo(memo: String): PaymentTransferEvent {
    val event = createTestTransferEvent()
    xdrMemoText.text = XdrString(memo)
    event.ledgerTransaction.memo = xdrMemoText
    return event
  }

  private fun pendingSep24(id: String, startedAt: java.time.Instant? = null) =
    JdbcSep24Transaction().apply {
      this.id = id
      this.status = "pending_user_transfer_start"
      this.startedAt = startedAt
    }

  private fun pendingSep6(id: String, startedAt: java.time.Instant? = null) =
    JdbcSep6Transaction().apply {
      this.id = id
      this.status = "pending_user_transfer_start"
      this.startedAt = startedAt
    }

  private fun crossCount(registry: SimpleMeterRegistry) =
    registry
      .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", "cross")
      .count()

  private fun stubRoutingHandlers() {
    every { paymentListener.handleSep31Transaction(any(), any(), any()) } answers {}
    every { paymentListener.handleSep24Transaction(any(), any(), any()) } answers {}
    every { paymentListener.handleSep6Transaction(any(), any(), any()) } answers {}
  }

  private fun verifyNoCredit() {
    verify(exactly = 0) { paymentListener.handleSep31Transaction(any(), any(), any()) }
    verify(exactly = 0) { paymentListener.handleSep24Transaction(any(), any(), any()) }
    verify(exactly = 0) { paymentListener.handleSep6Transaction(any(), any(), any()) }
    verify(exactly = 0) { platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any()) }
  }

  @Test
  fun `test cross-protocol ambiguity between SEP-24 and SEP-6 credits neither and counts the cross tag`() {
    val event = eventWithMemo("shared_memo")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(pendingSep24("sep24-id"))
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(pendingSep6("sep6-id"))
    stubRoutingHandlers()

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs

      paymentListener.onReceived(event)

      verifyNoCredit()
      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("across protocols") },
          any(),
          any(),
          any(),
          any(),
          match { it.toString().contains("sep24-id") && it.toString().contains("sep6-id") },
        )
      }
      assertEquals(1.0, crossCount(registry))
      for (sep in listOf("24", "6", "31")) {
        assertEquals(
          0.0,
          registry
            .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", sep)
            .count(),
          "same-protocol counter for SEP-$sep",
        )
      }
    } finally {
      Metrics.removeRegistry(registry)
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test cross-protocol ambiguity involving SEP-31 credits none and counts the cross tag`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    mockkStatic(Log::class)
    try {
      every { Log.debugF(any(), *anyVararg()) } just Runs
      every { Log.errorF(any(), *anyVararg()) } just Runs
      stubRoutingHandlers()
      val event = eventWithMemo("shared_memo")

      // SEP-31 and SEP-24
      every {
        sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any())
      } returns listOf(JdbcSep31Transaction().apply { id = "sep31-id" })
      every {
        sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns listOf(pendingSep24("sep24-id"))
      every {
        sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns emptyList()
      paymentListener.onReceived(event)

      // SEP-31 and SEP-6
      every {
        sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns emptyList()
      every {
        sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns listOf(pendingSep6("sep6-id"))
      paymentListener.onReceived(event)

      verifyNoCredit()
      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("across protocols") },
          any(),
          any(),
          any(),
          any(),
          match { it.toString().contains("sep31-id") && it.toString().contains("sep24-id") },
        )
      }
      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("across protocols") },
          any(),
          any(),
          any(),
          any(),
          match { it.toString().contains("sep31-id") && it.toString().contains("sep6-id") },
        )
      }
      assertEquals(2.0, crossCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test a single match in any one protocol credits it and counts no ambiguity`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      stubRoutingHandlers()
      val event = eventWithMemo("single_memo")

      // SEP-31 only
      every {
        sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any())
      } returns listOf(JdbcSep31Transaction().apply { id = "sep31-only" })
      every {
        sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns emptyList()
      every {
        sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns emptyList()
      paymentListener.onReceived(event)

      // SEP-24 only
      every {
        sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any())
      } returns emptyList()
      every {
        sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns listOf(pendingSep24("sep24-only"))
      paymentListener.onReceived(event)

      // SEP-6 only
      every {
        sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns emptyList()
      every {
        sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
      } returns listOf(pendingSep6("sep6-only"))
      paymentListener.onReceived(event)

      verify(exactly = 1) { paymentListener.handleSep31Transaction(any(), any(), any()) }
      verify(exactly = 1) { paymentListener.handleSep24Transaction(any(), any(), any()) }
      verify(exactly = 1) { paymentListener.handleSep6Transaction(any(), any(), any()) }
      assertEquals(0.0, crossCount(registry))
      for (sep in listOf("24", "6", "31")) {
        assertEquals(
          0.0,
          registry
            .counter(AnchorMetrics.PAYMENT_OBSERVER_AMBIGUOUS_ROUTING.toString(), "sep", sep)
            .count(),
          "same-protocol counter for SEP-$sep",
        )
      }
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test the attacker SEP-24 row cannot take a payment matching the victim SEP-6 memo`() {
    // The attacker's SEP-24 withdrawal declares the memo of the victim's pending SEP-6 withdrawal;
    // the victim then pays the memo the anchor gave them.
    val event = eventWithMemo("victim_memo")
    val attackerRow = pendingSep24("A-ATTACKER-SEP24").apply { webAuthAccount = "GATTACKER" }
    val victimRow = pendingSep6("V-VICTIM-SEP6").apply { webAuthAccount = "GVICTIM" }
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(attackerRow)
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns listOf(victimRow)
    stubRoutingHandlers()

    paymentListener.onReceived(event)

    verifyNoCredit()
    assertEquals("pending_user_transfer_start", victimRow.status)
    assertEquals("pending_user_transfer_start", attackerRow.status)
    assertEquals(null, attackerRow.amountIn)
  }

  @Test
  fun `test a SEP-24 row with a different memo leaves the SEP-6 row to be credited`() {
    val event = eventWithMemo("victim_memo")
    val attackerRow = pendingSep24("A-ATTACKER-SEP24")
    val victimRow = pendingSep6("V-VICTIM-SEP6")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    // The attacker holds another memo, so a lookup for the victim's memo finds only the victim.
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } answers { if (secondArg<String>() == "attacker_memo") listOf(attackerRow) else emptyList() }
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } answers { if (secondArg<String>() == "victim_memo") listOf(victimRow) else emptyList() }
    stubRoutingHandlers()

    paymentListener.onReceived(event)

    verify(exactly = 1) { paymentListener.handleSep6Transaction(any(), any(), victimRow) }
    verify(exactly = 0) { paymentListener.handleSep24Transaction(any(), any(), any()) }
    verify(exactly = 0) { paymentListener.handleSep31Transaction(any(), any(), any()) }
  }

  private val muxedBaseAccount = "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364"

  private fun eventToMuxedDestination(): PaymentTransferEvent {
    val event = eventWithMemo("my_memo_5")
    event.ledgerTransaction.operations[0].paymentOperation.to =
      MuxedAccount(muxedBaseAccount, BigInteger.valueOf(42)).address
    return event
  }

  @Test
  fun `test a payment to a muxed destination reaches the SEP-6 row held under its base account and muxed id`() {
    val event = eventToMuxedDestination()
    val victimRow = pendingSep6("V-VICTIM-SEP6")
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } returns emptyList()
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } answers
      {
        if (
          firstArg<String>() == muxedBaseAccount &&
            secondArg<String>() == "42" &&
            thirdArg<String>() == "pending_user_transfer_start"
        )
          listOf(victimRow)
        else emptyList()
      }
    stubRoutingHandlers()

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        muxedBaseAccount,
        "42",
        "pending_user_transfer_start",
      )
    }
    verify(exactly = 1) { paymentListener.handleSep6Transaction(any(), any(), victimRow) }
    verify(exactly = 0) { paymentListener.handleSep24Transaction(any(), any(), any()) }
    verify(exactly = 0) { paymentListener.handleSep31Transaction(any(), any(), any()) }
  }

  @Test
  fun `test a SEP-24 and a SEP-6 row on the same muxed id count the cross tag and credit neither`() {
    val event = eventToMuxedDestination()
    fun heldUnderMuxedId(account: String, memo: String, status: String) =
      account == muxedBaseAccount && memo == "42" && status == "pending_user_transfer_start"
    every { sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any()) } returns
      emptyList()
    every {
      sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } answers
      {
        if (heldUnderMuxedId(firstArg(), secondArg(), thirdArg())) listOf(pendingSep24("sep24-id"))
        else emptyList()
      }
    every {
      sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
    } answers
      {
        if (heldUnderMuxedId(firstArg(), secondArg(), thirdArg())) listOf(pendingSep6("sep6-id"))
        else emptyList()
      }
    stubRoutingHandlers()

    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      paymentListener.onReceived(event)

      verifyNoCredit()
      assertEquals(1.0, crossCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test the cross-protocol refusal does not depend on which row was created first`() {
    val earlier = java.time.Instant.parse("2026-11-01T10:00:00Z")
    val later = java.time.Instant.parse("2026-11-01T10:05:00Z")
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      stubRoutingHandlers()
      every {
        sep31TransactionStore.findAllByToAccountAndMemoAndStatus(any(), any(), any())
      } returns emptyList()

      for ((sep24StartedAt, sep6StartedAt) in listOf(earlier to later, later to earlier)) {
        every {
          sep24TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
        } returns listOf(pendingSep24("sep24-id", sep24StartedAt))
        every {
          sep6TransactionStore.findAllByWithdrawAnchorAccountAndMemoAndStatus(any(), any(), any())
        } returns listOf(pendingSep6("sep6-id", sep6StartedAt))

        paymentListener.onReceived(eventWithMemo("shared_memo"))
      }

      verifyNoCredit()
      assertEquals(2.0, crossCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  // ---- ANCHOR-1364: credit payments finer than the asset's significant_decimals ----

  private val fooAssetId = "stellar:FOO:GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364"

  private fun fooAsset(decimals: Int?): AssetInfo {
    val asset = mockk<AssetInfo>()
    every { asset.id } returns fooAssetId
    every { asset.significantDecimals } returns decimals
    return asset
  }

  private fun sep31TxnForFoo(): JdbcSep31Transaction {
    val txn = JdbcSep31Transaction()
    txn.id = "123"
    txn.amountInAsset = fooAssetId
    txn.amountExpected = "0.0000001"
    return txn
  }

  /** The event's payment with the on-chain amount set in stroops (7 decimals). */
  private fun eventWithStroops(stroops: Long): PaymentTransferEvent {
    val event = createTestTransferEvent()
    event.amount = BigInteger.valueOf(stroops)
    event.ledgerTransaction.operations[0].paymentOperation.amount = BigInteger.valueOf(stroops)
    return event
  }

  /** Handles the event's payment with [handle] and returns the notified amount, if any. */
  private fun notifiedAmount(
    event: PaymentTransferEvent,
    assets: List<AssetInfo>,
    handle: (LedgerTransaction, LedgerTransaction.LedgerPayment) -> Unit,
  ): String? {
    every { assetService.assets } returns assets
    val txn = event.ledgerTransaction
    val operation = txn.operations[0]
    val payment = operation.paymentOperation ?: operation.pathPaymentOperation
    val amount = slot<String>()
    every {
      platformApiClient.notifyOnchainFundsReceived(any(), any(), capture(amount), any())
    } just Runs

    handle(txn, payment)

    return if (amount.isCaptured) amount.captured else null
  }

  /** Handles a SEP-31 payment and returns the amount passed to the notification, if any. */
  private fun notifiedAmountSep31(stroops: Long, assets: List<AssetInfo>): String? =
    notifiedAmount(eventWithStroops(stroops), assets) { txn, payment ->
      paymentListener.handleSep31Transaction(txn, payment, sep31TxnForFoo())
    }

  private fun sep24TxnForFoo(kind: PlatformTransactionData.Kind) =
    JdbcSep24Transaction().apply {
      id = "123"
      amountInAsset = fooAssetId
      amountExpected = "0.0000001"
      this.kind = kind.kind
    }

  private fun sep6TxnForFoo(kind: PlatformTransactionData.Kind) =
    JdbcSep6Transaction().apply {
      id = "123"
      amountInAsset = fooAssetId
      amountExpected = "0.0000001"
      this.kind = kind.kind
    }

  private fun truncatedCount(registry: SimpleMeterRegistry) =
    registry.counter(AnchorMetrics.PAYMENT_OBSERVER_AMOUNT_TRUNCATED.toString()).count()

  @Test
  fun `test handleSep31Transaction truncates 1_2345678 to 1_23 for a 2-decimal asset`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      assertEquals("1.23", notifiedAmountSep31(12345678, listOf(fooAsset(2))))
      assertEquals(1.0, truncatedCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction truncates 1_2345678 to 1_2345 for a 4-decimal asset`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      assertEquals("1.2345", notifiedAmountSep31(12345678, listOf(fooAsset(4))))
      assertEquals(1.0, truncatedCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction rounds down, never up`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      // 1.2399999 must become 1.23, not 1.24
      assertEquals("1.23", notifiedAmountSep31(12399999, listOf(fooAsset(2))))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction keeps the amount for a 7-decimal asset and does not count a truncation`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      assertEquals("1.2345678", notifiedAmountSep31(12345678, listOf(fooAsset(7))))
      assertEquals(0.0, truncatedCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction passes 1_23 for an exactly representable 1_2300000 and does not count a truncation`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      assertEquals("1.23", notifiedAmountSep31(12300000, listOf(fooAsset(2))))
      assertEquals(0.0, truncatedCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction notifies an amount the platform validator accepts and that is not above the on-chain amount`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      for (decimals in 0..7) {
        val asset = fooAsset(decimals)
        val notified = notifiedAmountSep31(98765432109L, listOf(asset))!!
        assertDoesNotThrow { AssetValidationUtils.valiateAssetDecimals(listOf(asset), notified) }
        assertTrue(BigDecimal(notified) <= BigDecimal("9876.5432109"), "decimals=$decimals")
      }
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction passes the on-chain amount when the asset is not configured`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      assertEquals("1.2345678", notifiedAmountSep31(12345678, emptyList()))
      assertEquals(0.0, truncatedCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction passes the on-chain amount when the asset id matches more than one configured asset`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      val assets = listOf(fooAsset(2), fooAsset(4))
      assertEquals("1.2345678", notifiedAmountSep31(12345678, assets))
      assertEquals(0.0, truncatedCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction passes the on-chain amount when significant_decimals is null`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      assertEquals("1.2345678", notifiedAmountSep31(12345678, listOf(fooAsset(null))))
      assertEquals(0.0, truncatedCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test handleSep31Transaction logs a warning with the amounts when it truncates`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    mockkStatic(Log::class)
    try {
      every { Log.warnF(any(), *anyVararg()) } just Runs
      every { Log.debugF(any(), *anyVararg()) } just Runs

      notifiedAmountSep31(12345678, listOf(fooAsset(2)))

      verify(exactly = 1) {
        Log.warnF(
          match { it.contains("truncat") },
          any(),
          any(),
          fooAssetId,
          "1.2345678",
          "1.23",
        )
      }
    } finally {
      Metrics.removeRegistry(registry)
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test handleSep31Transaction skips a payment that truncates to zero without notifying the platform`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    mockkStatic(Log::class)
    try {
      every { Log.errorF(any(), *anyVararg()) } just Runs
      every { Log.debugF(any(), *anyVararg()) } just Runs

      // 0.0000001 at 2 decimals
      val amount = notifiedAmountSep31(1, listOf(fooAsset(2)))

      assertEquals(null, amount)
      verify(exactly = 0) {
        platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any())
      }
      verify(exactly = 1) {
        Log.errorF(
          match { it.contains("truncates to zero") },
          any(),
          any(),
          fooAssetId,
          "0.0000001"
        )
      }
      assertEquals(
        1.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `test onReceived truncates the amount when the SEP-31 match comes from the muxed-account fallback`() {
    every { assetService.assets } returns listOf(fooAsset(2))
    val muxedTo =
      MuxedAccount(
          "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
          BigInteger.valueOf(123)
        )
        .address
    val event = eventWithStroops(12345678)
    event.to = muxedTo
    event.ledgerTransaction.operations[0].paymentOperation.to = muxedTo
    xdrMemoText.text = XdrString("my_memo")
    event.ledgerTransaction.memo = xdrMemoText

    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(muxedTo, any(), any())
    } returns emptyList()
    every {
      sep31TransactionStore.findAllByToAccountAndMemoAndStatus(
        "GBZ4HPSEHKEEJ6MOZBSVV2B3LE27EZLV6LJY55G47V7BGBODWUXQM364",
        "123",
        any(),
      )
    } returns listOf(sep31TxnForFoo())

    paymentListener.onReceived(event)

    verify(exactly = 1) {
      platformApiClient.notifyOnchainFundsReceived("123", any(), "1.23", any())
    }
  }

  @Test
  fun `test handleSep24Transaction truncates a withdrawal amount to the asset precision`() {
    val amount =
      notifiedAmount(eventWithStroops(12345678), listOf(fooAsset(2))) { txn, payment ->
        paymentListener.handleSep24Transaction(
          txn,
          payment,
          sep24TxnForFoo(PlatformTransactionData.Kind.WITHDRAWAL),
        )
      }
    assertEquals("1.23", amount)
  }

  @Test
  fun `test handleSep6Transaction truncates a withdrawal amount to the asset precision`() {
    val amount =
      notifiedAmount(eventWithStroops(12345678), listOf(fooAsset(2))) { txn, payment ->
        paymentListener.handleSep6Transaction(
          txn,
          payment,
          sep6TxnForFoo(PlatformTransactionData.Kind.WITHDRAWAL),
        )
      }
    assertEquals("1.23", amount)
  }

  @Test
  fun `test handleSep6Transaction truncates a withdrawal-exchange amount to the asset precision`() {
    val amount =
      notifiedAmount(eventWithStroops(12345678), listOf(fooAsset(2))) { txn, payment ->
        paymentListener.handleSep6Transaction(
          txn,
          payment,
          sep6TxnForFoo(PlatformTransactionData.Kind.WITHDRAWAL_EXCHANGE),
        )
      }
    assertEquals("1.23", amount)
  }

  @Test
  fun `test handleSep24Transaction truncates a PATH_PAYMENT_STRICT_SEND amount like a PAYMENT`() {
    val nativeAsset =
      mockk<AssetInfo> {
        every { id } returns "stellar:native"
        every { significantDecimals } returns 2
      }
    val event =
      createTestPathPaymentTransferEvent(
        eventAmount = BigInteger.valueOf(12345678),
        ledgerAmount = BigInteger.valueOf(12345678),
      )
    val amount =
      notifiedAmount(event, listOf(nativeAsset)) { txn, payment ->
        paymentListener.handleSep24Transaction(
          txn,
          payment,
          sep24TxnForFoo(PlatformTransactionData.Kind.WITHDRAWAL).apply {
            amountInAsset = "stellar:native"
          },
        )
      }
    assertEquals("1.23", amount)
  }

  @Test
  fun `test deposits are not truncated or altered`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      every { assetService.assets } returns listOf(fooAsset(2))
      val event = eventWithStroops(12345678)
      val txn = event.ledgerTransaction
      val payment = txn.operations[0].paymentOperation

      paymentListener.handleSep24Transaction(
        txn,
        payment,
        sep24TxnForFoo(PlatformTransactionData.Kind.DEPOSIT),
      )
      paymentListener.handleSep6Transaction(
        txn,
        payment,
        sep6TxnForFoo(PlatformTransactionData.Kind.DEPOSIT),
      )

      verify(exactly = 2) { platformApiClient.notifyOnchainFundsSent("123", txn.hash, any()) }
      verify(exactly = 0) {
        platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any())
      }
      assertEquals(0.0, truncatedCount(registry))
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  fun `test SEP-24 and SEP-6 withdrawals pass the on-chain amount when the asset is not configured`() {
    val sep24 =
      notifiedAmount(eventWithStroops(12345678), emptyList()) { txn, payment ->
        paymentListener.handleSep24Transaction(
          txn,
          payment,
          sep24TxnForFoo(PlatformTransactionData.Kind.WITHDRAWAL),
        )
      }
    val sep6 =
      notifiedAmount(eventWithStroops(12345678), emptyList()) { txn, payment ->
        paymentListener.handleSep6Transaction(
          txn,
          payment,
          sep6TxnForFoo(PlatformTransactionData.Kind.WITHDRAWAL),
        )
      }
    assertEquals("1.2345678", sep24)
    assertEquals("1.2345678", sep6)
  }

  @Test
  fun `test SEP-24 and SEP-6 withdrawals that truncate to zero are skipped without notifying`() {
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      val sep24 =
        notifiedAmount(eventWithStroops(1), listOf(fooAsset(2))) { txn, payment ->
          paymentListener.handleSep24Transaction(
            txn,
            payment,
            sep24TxnForFoo(PlatformTransactionData.Kind.WITHDRAWAL),
          )
        }
      val sep6 =
        notifiedAmount(eventWithStroops(1), listOf(fooAsset(2))) { txn, payment ->
          paymentListener.handleSep6Transaction(
            txn,
            payment,
            sep6TxnForFoo(PlatformTransactionData.Kind.WITHDRAWAL),
          )
        }

      assertEquals(null, sep24)
      assertEquals(null, sep6)
      verify(exactly = 0) {
        platformApiClient.notifyOnchainFundsReceived(any(), any(), any(), any())
      }
      assertEquals(
        2.0,
        registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).count(),
      )
    } finally {
      Metrics.removeRegistry(registry)
    }
  }
}
