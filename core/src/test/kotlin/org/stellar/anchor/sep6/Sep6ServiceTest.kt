package org.stellar.anchor.sep6

import com.google.gson.Gson
import io.mockk.*
import io.mockk.impl.annotations.MockK
import java.time.Instant
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.skyscreamer.jsonassert.JSONAssert
import org.skyscreamer.jsonassert.JSONCompareMode
import org.stellar.anchor.MoreInfoUrlConstructor
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.TestConstants.Companion.TEST_ACCOUNT
import org.stellar.anchor.TestConstants.Companion.TEST_ASSET
import org.stellar.anchor.TestConstants.Companion.TEST_ASSET_SEP38_FORMAT
import org.stellar.anchor.TestConstants.Companion.TEST_MEMO
import org.stellar.anchor.TestConstants.Companion.TEST_QUOTE_ID
import org.stellar.anchor.TestHelper
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.asset.StellarAssetInfo
import org.stellar.anchor.api.event.AnchorEvent
import org.stellar.anchor.api.exception.BadRequestException
import org.stellar.anchor.api.exception.NotFoundException
import org.stellar.anchor.api.exception.SepNotAuthorizedException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.sep.sep6.*
import org.stellar.anchor.api.shared.Amount
import org.stellar.anchor.api.shared.FeeDetails
import org.stellar.anchor.api.shared.RefundPayment
import org.stellar.anchor.api.shared.Refunds
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.asset.DefaultAssetService
import org.stellar.anchor.client.ClientService
import org.stellar.anchor.client.CustodialClient
import org.stellar.anchor.config.LanguageConfig
import org.stellar.anchor.config.Sep6Config
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.anchor.event.EventService
import org.stellar.anchor.util.ExchangeAmountsCalculator
import org.stellar.anchor.util.ExchangeAmountsCalculator.Amounts
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.SepLanguageHelper
import org.stellar.anchor.util.SepRequestValidator

class Sep6ServiceTest {
  companion object {
    // ANCHOR-1646: one shared copy, not one per test instance
    private val OVER_LONG_ACCOUNT = "M" + "A".repeat(99_999)
    val gson: Gson = GsonUtils.getInstance()
    val token = TestHelper.createWebAuthJwt(TEST_ACCOUNT, TEST_MEMO)
  }

  private val assetService: AssetService = DefaultAssetService.fromJsonResource("test_assets.json")

  @MockK(relaxed = true) lateinit var languageConfig: LanguageConfig
  @MockK(relaxed = true) lateinit var stellarNetworkConfig: StellarNetworkConfig
  @MockK(relaxed = true) lateinit var sep6Config: Sep6Config
  @MockK(relaxed = true) lateinit var requestValidator: SepRequestValidator
  @MockK(relaxed = true) lateinit var clientService: ClientService
  @MockK(relaxed = true) lateinit var txnStore: Sep6TransactionStore
  @MockK(relaxed = true) lateinit var exchangeAmountsCalculator: ExchangeAmountsCalculator
  @MockK(relaxed = true) lateinit var eventService: EventService
  @MockK(relaxed = true) lateinit var eventSession: EventService.Session
  @MockK(relaxed = true) lateinit var sep6MoreInfoUrlConstructor: MoreInfoUrlConstructor

  private lateinit var sep6Service: Sep6Service
  private lateinit var sep6ServiceWithRealValidator: Sep6Service

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    every { sep6Config.features.isAccountCreation } returns false
    every { sep6Config.features.isClaimableBalances } returns false
    token.clientName = "vibrant"
    every { txnStore.newInstance() } returns PojoSep6Transaction()
    every { eventService.createSession(any(), any()) } returns eventSession
    every { requestValidator.getDepositAsset(TEST_ASSET) } returns asset
    every { requestValidator.getWithdrawAsset(TEST_ASSET) } returns asset
    every { sep6MoreInfoUrlConstructor.construct(any(), any()) } returns
      "https://example.com/more_info"
    sep6Service =
      Sep6Service(
        languageConfig,
        sep6Config,
        assetService,
        requestValidator,
        txnStore,
        exchangeAmountsCalculator,
        eventService,
        sep6MoreInfoUrlConstructor,
      )
    val realValidator = spyk(SepRequestValidator(assetService, clientService))
    every { realValidator.getDepositAsset(TEST_ASSET) } returns asset
    every { realValidator.getWithdrawAsset(TEST_ASSET) } returns asset
    sep6ServiceWithRealValidator =
      Sep6Service(
        languageConfig,
        sep6Config,
        assetService,
        realValidator,
        txnStore,
        exchangeAmountsCalculator,
        eventService,
        sep6MoreInfoUrlConstructor,
      )
  }

  private val asset = assetService.getAsset(TEST_ASSET) as StellarAssetInfo

  @Test
  fun `test info response`() {
    val infoResponse = sep6Service.info
    assertEquals(
      gson.fromJson(Sep6ServiceTestData.infoJson, InfoResponse::class.java),
      infoResponse,
    )
  }

  @Test
  fun `test deposit`() {
    val deadline = 100L
    every { sep6Config.initialUserDeadlineSeconds }.returns(deadline)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(TEST_ACCOUNT)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    val response = sep6Service.deposit(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.deposit.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        asset.code,
        asset.significantDecimals,
        asset.sep6.deposit.minAmount,
        asset.sep6.deposit.maxAmount,
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositTxnJson,
      gson.toJson(slotTxn.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotTxn.captured.id.isNotEmpty())
    assertNotNull(slotTxn.captured.startedAt)
    val dbDeadline = slotTxn.captured.userActionRequiredBy.epochSecond
    val expectedDeadline = Instant.now().plusSeconds(deadline).epochSecond
    Assertions.assertTrue(
      dbDeadline >= expectedDeadline - 2,
      "Expected $expectedDeadline got $dbDeadline}",
    )
    Assertions.assertTrue(
      dbDeadline <= expectedDeadline,
      "Expected $expectedDeadline got $dbDeadline}",
    )

    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositTxnEventJson,
      gson.toJson(slotEvent.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotEvent.captured.id.isNotEmpty())
    assert(slotEvent.captured.transaction.id.isNotEmpty())
    assertNotNull(slotEvent.captured.transaction.startedAt)

    // Verify response
    assertEquals(slotTxn.captured.id, response.id)
    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositResJson,
      gson.toJson(response),
      JSONCompareMode.LENIENT,
    )
  }

  @Test
  fun `test deposit without amount or type`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request = StartDepositRequest.builder().assetCode(TEST_ASSET).account(TEST_ACCOUNT).build()
    val response = sep6Service.deposit(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositTxnJsonWithoutAmountOrType,
      gson.toJson(slotTxn.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotTxn.captured.id.isNotEmpty())
    assertNotNull(slotTxn.captured.startedAt)

    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositTxnEventWithoutAmountOrTypeJson,
      gson.toJson(slotEvent.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotEvent.captured.id.isNotEmpty())
    assert(slotEvent.captured.transaction.id.isNotEmpty())
    assertNotNull(slotEvent.captured.transaction.startedAt)

    // Verify response
    assertEquals(slotTxn.captured.id, response.id)
    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositResJson,
      gson.toJson(response),
      JSONCompareMode.LENIENT,
    )
  }

  @Test
  fun `test deposit rejects unauthorized destination account`() {
    val attackerAccount = "GATTACKER00000000000000000000000000000000000000000000000000"
    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(attackerAccount)
        .fundingMethod("bank_account")
        .build()
    every { requestValidator.validateDestinationAccount(token, attackerAccount) } throws
      SepValidationException("Provided 'account' is not allowed")

    assertThrows<SepValidationException> { sep6Service.deposit(token, request) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test depositExchange rejects unauthorized destination account`() {
    val attackerAccount = "GATTACKER00000000000000000000000000000000000000000000000000"
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .account(attackerAccount)
        .fundingMethod("SWIFT")
        .build()
    every { requestValidator.validateDestinationAccount(token, attackerAccount) } throws
      SepValidationException("Provided 'account' is not allowed")

    assertThrows<SepValidationException> { sep6Service.depositExchange(token, request) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw rejects unauthorized source account`() {
    val attackerAccount = "GATTACKER00000000000000000000000000000000000000000000000000"
    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .account(attackerAccount)
        .fundingMethod("bank_account")
        .build()
    every { requestValidator.validateDestinationAccount(token, attackerAccount) } throws
      SepValidationException("'account' does not match the one in the token")

    assertThrows<SepValidationException> { sep6Service.withdraw(token, request) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdrawExchange rejects unauthorized source account`() {
    val attackerAccount = "GATTACKER00000000000000000000000000000000000000000000000000"
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .amount("100")
        .account(attackerAccount)
        .fundingMethod("bank_account")
        .build()
    every { requestValidator.validateDestinationAccount(token, attackerAccount) } throws
      SepValidationException("'account' does not match the one in the token")

    assertThrows<SepValidationException> { sep6Service.withdrawExchange(token, request) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw with empty account defaults to token subject`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .account("")
        .fundingMethod("bank_account")
        .build()
    sep6Service.withdraw(token, request)

    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }
    assertEquals(TEST_ACCOUNT, slotTxn.captured.fromAccount)
  }

  @Test
  fun `test deposit with empty account defaults to token subject`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartDepositRequest.builder().assetCode(TEST_ASSET).account("").fundingMethod("SWIFT").build()
    sep6Service.deposit(token, request)

    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }
    assertEquals(TEST_ACCOUNT, slotTxn.captured.toAccount)
  }

  @Test
  fun `test deposit with null account defaults to token subject`() {
    // Unlike the empty-string case above, a null account also exercises that
    // StartDepositRequest.account itself is buildable without one -- a Lombok @NonNull on that
    // field would throw here even before reaching Sep6Service, independent of the empty-string
    // path above.
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request = assertDoesNotThrow {
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(null)
        .fundingMethod("SWIFT")
        .build()
    }
    sep6Service.deposit(token, request)

    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }
    assertEquals(TEST_ACCOUNT, slotTxn.captured.toAccount)
  }

  @Test
  fun `test depositExchange with empty account defaults to token subject`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .account("")
        .fundingMethod("SWIFT")
        .build()
    sep6Service.depositExchange(token, request)

    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }
    assertEquals(TEST_ACCOUNT, slotTxn.captured.toAccount)
  }

  @Test
  fun `test depositExchange with null account defaults to token subject`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request = assertDoesNotThrow {
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .account(null)
        .fundingMethod("SWIFT")
        .build()
    }
    sep6Service.depositExchange(token, request)

    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }
    assertEquals(TEST_ACCOUNT, slotTxn.captured.toAccount)
  }

  @Test
  fun `test deposit with legacy memo JWT and both account and memo omitted defaults memo to token subject`() {
    // Regression test: falling back entirely to the JWT's own identity must also default the
    // memo (not just the account), or the created deposit is addressed to the shared base
    // account with no memo distinguishing this JWT's specific sub-account. `token` (the default
    // fixture) already carries a legacy `G...:memo` subject -- see setUp().
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request = StartDepositRequest.builder().assetCode(TEST_ASSET).fundingMethod("SWIFT").build()
    sep6Service.deposit(token, request)

    assertEquals(TEST_MEMO, slotTxn.captured.memo)
    assertEquals("id", slotTxn.captured.memoType)
  }

  @Test
  fun `test deposit with legacy memo JWT and omitted account keeps an explicitly requested memo`() {
    // The default-to-token-memo behavior above must not override a memo the caller did supply.
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .fundingMethod("SWIFT")
        .memo("999")
        .memoType("id")
        .build()
    sep6Service.deposit(token, request)

    assertEquals("999", slotTxn.captured.memo)
  }

  @Test
  fun `test deposit with muxed JWT and both account and memo omitted does not default a memo`() {
    // getAccountMemo() is never set for a muxed subject -- the muxed M-address already carries
    // its own sub-account identifier, so no memo should be synthesized.
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request = StartDepositRequest.builder().assetCode(TEST_ASSET).fundingMethod("SWIFT").build()
    sep6Service.deposit(muxedJwt, request)

    Assertions.assertNull(slotTxn.captured.memo)
  }

  @Test
  fun `test depositExchange with legacy memo JWT and both account and memo omitted defaults memo to token subject`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .fundingMethod("SWIFT")
        .build()
    sep6Service.depositExchange(token, request)

    assertEquals(TEST_MEMO, slotTxn.captured.memo)
    assertEquals("id", slotTxn.captured.memoType)
  }

  @Test
  fun `test withdrawExchange with empty account defaults to token subject`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .amount("100")
        .account("")
        .fundingMethod("bank_account")
        .build()
    sep6Service.withdrawExchange(token, request)

    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }
    assertEquals(TEST_ACCOUNT, slotTxn.captured.fromAccount)
  }

  @Test
  fun `test deposit with unsupported asset`() {
    val unsupportedAsset = "??"
    val request =
      StartDepositRequest.builder()
        .assetCode(unsupportedAsset)
        .account(TEST_ACCOUNT)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    every { requestValidator.getDepositAsset(unsupportedAsset) } throws
      SepValidationException("unsupported asset")

    assertThrows<SepValidationException> { sep6Service.deposit(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(unsupportedAsset) }

    // Verify effects
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test deposit with unsupported type`() {
    val unsupportedType = "??"
    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(TEST_ACCOUNT)
        .fundingMethod(unsupportedType)
        .amount("100")
        .build()
    every { requestValidator.validateTypes(unsupportedType, TEST_ASSET, any()) } throws
      SepValidationException("unsupported type")

    assertThrows<SepValidationException> { sep6Service.deposit(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes(unsupportedType, TEST_ASSET, asset.sep6.deposit.methods)
    }

    // Verify effects
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test deposit with bad amount`() {
    val badAmount = "0"
    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(TEST_ACCOUNT)
        .fundingMethod("bank_account")
        .amount(badAmount)
        .build()
    every { requestValidator.validateAmount(badAmount, TEST_ASSET, any(), any(), any()) } throws
      SepValidationException("bad amount")

    assertThrows<SepValidationException> { sep6Service.deposit(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", TEST_ASSET, asset.sep6.deposit.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        badAmount,
        TEST_ASSET,
        asset.significantDecimals,
        asset.sep6.deposit.minAmount,
        asset.sep6.deposit.maxAmount,
      )
    }

    // Verify effects
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test deposit does not send event if transaction fails to save`() {
    every { txnStore.save(any()) } throws RuntimeException("unexpected failure")

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(TEST_ACCOUNT)
        .fundingMethod("bank_account")
        .amount("100")
        .build()

    assertThrows<java.lang.RuntimeException> { sep6Service.deposit(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.deposit.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        asset.code,
        asset.significantDecimals,
        asset.sep6.deposit.minAmount,
        asset.sep6.deposit.maxAmount,
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify { eventSession wasNot called }
  }

  @Test
  fun `test deposit-exchange with quote`() {
    val deadline = 100L
    every { sep6Config.initialUserDeadlineSeconds }.returns(deadline)
    val sourceAsset = "iso4217:USD"
    val destinationAsset = TEST_ASSET
    val amount = "100"

    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset(sourceAsset)
        .amountOut("98")
        .amountOutAsset(TEST_ASSET_SEP38_FORMAT)
        .feeDetails(FeeDetails("2", TEST_ASSET_SEP38_FORMAT))
        .build()

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(destinationAsset)
        .sourceAsset(sourceAsset)
        .quoteId(TEST_QUOTE_ID)
        .amount(amount)
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()
    val usdAsset = assetService.getAssetById(sourceAsset)
    val response = sep6Service.depositExchange(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("SWIFT", asset.code, asset.sep6.deposit.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        usdAsset.code,
        usdAsset.significantDecimals,
        null,
        null
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        "100",
        any(),
        any()
      )
    }
    verify(exactly = 1) { txnStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositExchangeTxnJson,
      gson.toJson(slotTxn.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotTxn.captured.id.isNotEmpty())
    assertNotNull(slotTxn.captured.startedAt)
    val dbDeadline = slotTxn.captured.userActionRequiredBy.epochSecond
    val expectedDeadline = Instant.now().plusSeconds(deadline).epochSecond
    Assertions.assertTrue(
      dbDeadline >= expectedDeadline - 2,
      "Expected $expectedDeadline got $dbDeadline}",
    )
    Assertions.assertTrue(
      dbDeadline <= expectedDeadline,
      "Expected $expectedDeadline got $dbDeadline}",
    )

    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositExchangeTxnEventJson,
      gson.toJson(slotEvent.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotEvent.captured.id.isNotEmpty())
    assert(slotEvent.captured.transaction.id.isNotEmpty())
    assertNotNull(slotEvent.captured.transaction.startedAt)

    // Verify response
    assertEquals(slotTxn.captured.id, response.id)
    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositResJson,
      gson.toJson(response),
      JSONCompareMode.LENIENT,
    )
  }

  @Test
  fun `test deposit-exchange with quote passes the resolved destination asset as buyAsset`() {
    val sourceAsset = "iso4217:USD"
    val destinationAsset = TEST_ASSET

    every { txnStore.save(any()) } returns null
    every { eventSession.publish(any()) } returns Unit

    val slotBuyAsset = slot<AssetInfo>()
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        capture(slotBuyAsset),
        any(),
        any(),
        any(),
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset(sourceAsset)
        .amountOut("98")
        .amountOutAsset(TEST_ASSET_SEP38_FORMAT)
        .feeDetails(FeeDetails("2", TEST_ASSET_SEP38_FORMAT))
        .build()

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(destinationAsset)
        .sourceAsset(sourceAsset)
        .quoteId(TEST_QUOTE_ID)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()
    sep6Service.depositExchange(token, request)

    assertEquals(asset, slotBuyAsset.captured)
  }

  @Test
  fun `test deposit-exchange without quote`() {
    val sourceAsset = "iso4217:USD"
    val destinationAsset = TEST_ASSET
    val amount = "100"

    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(destinationAsset)
        .sourceAsset(sourceAsset)
        .amount(amount)
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()
    val usdAsset = assetService.getAssetById(sourceAsset)
    val response = sep6Service.depositExchange(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("SWIFT", asset.code, asset.sep6.deposit.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        usdAsset.code,
        usdAsset.significantDecimals,
        null,
        null
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositExchangeTxnWithoutQuoteJson,
      gson.toJson(slotTxn.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotTxn.captured.id.isNotEmpty())
    assertNotNull(slotTxn.captured.startedAt)

    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositExchangeTxnEventWithoutQuoteJson,
      gson.toJson(slotEvent.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotEvent.captured.id.isNotEmpty())
    assert(slotEvent.captured.transaction.id.isNotEmpty())
    assertNotNull(slotEvent.captured.transaction.startedAt)

    // Verify response
    assertEquals(slotTxn.captured.id, response.id)
    JSONAssert.assertEquals(
      Sep6ServiceTestData.depositResJson,
      gson.toJson(response),
      JSONCompareMode.LENIENT,
    )
  }

  @Test
  fun `test deposit-exchange with unsupported destination asset`() {
    val unsupportedAsset = "??"
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(unsupportedAsset)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()
    every { requestValidator.getDepositAsset(unsupportedAsset) } throws
      SepValidationException("unsupported asset")

    assertThrows<SepValidationException> { sep6Service.depositExchange(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(unsupportedAsset) }

    // Verify effects
    verify { exchangeAmountsCalculator wasNot Called }
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test deposit-exchange with unsupported source asset`() {
    val unsupportedAsset = "??"
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset(unsupportedAsset)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()

    assertThrows<SepValidationException> { sep6Service.depositExchange(token, request) }

    // Verify effects
    verify { exchangeAmountsCalculator wasNot Called }
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test deposit-exchange with unsupported type`() {
    val unsupportedType = "??"
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod(unsupportedType)
        .build()
    every { requestValidator.validateTypes(unsupportedType, TEST_ASSET, any()) } throws
      SepValidationException("unsupported type")

    assertThrows<SepValidationException> { sep6Service.depositExchange(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes(unsupportedType, TEST_ASSET, asset.sep6.deposit.methods)
    }

    // Verify effects
    verify { exchangeAmountsCalculator wasNot Called }
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test deposit-exchange with bad amount`() {
    val sourceAsset = "iso4217:USD"
    val destinationAsset = TEST_ASSET
    val badAmount = "100"
    val usdAsset = assetService.getAssetById(sourceAsset)

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(destinationAsset)
        .sourceAsset(sourceAsset)
        .amount(badAmount)
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()
    every { requestValidator.validateAmount(badAmount, usdAsset.code, any(), any(), any()) } throws
      SepValidationException("bad amount")

    assertThrows<SepValidationException> { sep6Service.depositExchange(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("SWIFT", TEST_ASSET, asset.sep6.deposit.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        badAmount,
        usdAsset.code,
        usdAsset.significantDecimals,
        null,
        null,
      )
    }

    // Verify effects
    verify { exchangeAmountsCalculator wasNot Called }
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test deposit-exchange does not send event if transaction fails`() {
    every { txnStore.save(any()) } throws RuntimeException("unexpected failure")

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val sourceAsset = "iso4217:USD"
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset(sourceAsset)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()
    val usdAsset = assetService.getAssetById(sourceAsset)
    assertThrows<java.lang.RuntimeException> { sep6Service.depositExchange(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getDepositAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("SWIFT", asset.code, asset.sep6.deposit.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        usdAsset.code,
        usdAsset.significantDecimals,
        null,
        null
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify { eventSession wasNot called }
  }

  @Test
  fun `test withdraw`() {
    val deadline = 100L
    every { sep6Config.initialUserDeadlineSeconds }.returns(deadline)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .fundingMethod("bank_account")
        .amount("100")
        .refundMemo("some text")
        .refundMemoType("text")
        .build()

    val response = sep6Service.withdraw(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.withdraw.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        asset.code,
        asset.significantDecimals,
        asset.sep6.withdraw.minAmount,
        asset.sep6.withdraw.maxAmount,
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawTxnJson,
      gson.toJson(slotTxn.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotTxn.captured.id.isNotEmpty())
    assertNotNull(slotTxn.captured.startedAt)
    val dbDeadline = slotTxn.captured.userActionRequiredBy.epochSecond
    val expectedDeadline = Instant.now().plusSeconds(deadline).epochSecond
    Assertions.assertTrue(
      dbDeadline >= expectedDeadline - 2,
      "Expected $expectedDeadline got $dbDeadline}",
    )
    Assertions.assertTrue(
      dbDeadline <= expectedDeadline,
      "Expected $expectedDeadline got $dbDeadline}",
    )

    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawTxnEventJson,
      gson.toJson(slotEvent.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotEvent.captured.id.isNotEmpty())
    assert(slotEvent.captured.transaction.id.isNotEmpty())
    assertNotNull(slotEvent.captured.transaction.startedAt)

    // Verify response
    assertEquals(slotTxn.captured.id, response.id)
    assertEquals(slotTxn.captured.memo, response.memo)
    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawResJson,
      gson.toJson(response),
      JSONCompareMode.LENIENT,
    )
  }

  @ParameterizedTest
  @CsvSource(
    value =
      [
        "some text|''|refund_memo and refund_memo_type must both be specified or both be omitted|true",
        "''|text|refund_memo and refund_memo_type must both be specified or both be omitted|true",
        "abc|foo|Invalid memo type: foo|true",
        "abc|id|Invalid memo abc of type: MEMO_ID|true",
        "abc|return|Invalid refund_memo/refund_memo_type: |false",
        "not-valid-base64!!|hash|Invalid refund_memo/refund_memo_type: |false",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa|text|Invalid refund_memo/refund_memo_type: |false",
      ],
    delimiter = '|',
  )
  fun `test withdraw rejects a malformed refund memo`(
    refundMemo: String,
    refundMemoType: String,
    expectedMessage: String,
    exact: Boolean,
  ) {
    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .fundingMethod("bank_account")
        .amount("100")
        .refundMemo(refundMemo)
        .refundMemoType(refundMemoType)
        .build()

    val ex = assertThrows<SepValidationException> { sep6Service.withdraw(token, request) }
    if (exact) {
      assertEquals(expectedMessage, ex.message)
    } else {
      Assertions.assertTrue(ex.message!!.startsWith(expectedMessage)) {
        "Expected message to start with '$expectedMessage' but was '${ex.message}'"
      }
    }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  /** Creates a transaction through [endpoint] and returns the stored transaction and the event. */
  private fun createWithLocation(
    endpoint: String,
    locationId: String?,
  ): Pair<Sep6Transaction, AnchorEvent> {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    when (endpoint) {
      "deposit" ->
        sep6Service.deposit(
          token,
          StartDepositRequest.builder()
            .assetCode(TEST_ASSET)
            .fundingMethod("bank_account")
            .amount("100")
            .locationId(locationId)
            .build(),
        )
      "deposit-exchange" ->
        sep6Service.depositExchange(
          token,
          StartDepositExchangeRequest.builder()
            .sourceAsset("iso4217:USD")
            .destinationAsset(TEST_ASSET)
            .fundingMethod("bank_account")
            .amount("100")
            .locationId(locationId)
            .build(),
        )
      "withdraw" ->
        sep6Service.withdraw(
          token,
          StartWithdrawRequest.builder()
            .assetCode(TEST_ASSET)
            .fundingMethod("bank_account")
            .amount("100")
            .locationId(locationId)
            .build(),
        )
      else ->
        sep6Service.withdrawExchange(
          token,
          StartWithdrawExchangeRequest.builder()
            .sourceAsset(TEST_ASSET)
            .destinationAsset("iso4217:USD")
            .fundingMethod("bank_account")
            .amount("100")
            .locationId(locationId)
            .build(),
        )
    }
    return slotTxn.captured to slotEvent.captured
  }

  private fun transactionJson(event: AnchorEvent) =
    gson.toJsonTree(event).asJsonObject.getAsJsonObject("transaction")

  // LOC-01, LOC-02, LOC-03, LOC-10, LOC-11
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "deposit-exchange", "withdraw", "withdraw-exchange"])
  fun `test every start endpoint stores location_id and publishes it in the event`(
    endpoint: String
  ) {
    val (txn, event) = createWithLocation(endpoint, " Loja São Paulo/42 ")

    assertEquals(" Loja São Paulo/42 ", txn.locationId)
    assertEquals(AnchorEvent.Type.TRANSACTION_CREATED, event.type)
    assertEquals(" Loja São Paulo/42 ", transactionJson(event).get("location_id").asString)
  }

  // LOC-05
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "deposit-exchange", "withdraw", "withdraw-exchange"])
  fun `test every start endpoint without location_id publishes no location`(endpoint: String) {
    val (txn, event) = createWithLocation(endpoint, null)

    Assertions.assertNull(txn.locationId)
    Assertions.assertFalse(transactionJson(event).has("location_id"))
  }

  // LOC-08
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "deposit-exchange", "withdraw", "withdraw-exchange"])
  fun `test every start endpoint accepts a location_id of 255 characters`(endpoint: String) {
    val (txn, _) = createWithLocation(endpoint, "a".repeat(255))

    assertEquals("a".repeat(255), txn.locationId)
  }

  // LOC-08
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "deposit-exchange", "withdraw", "withdraw-exchange"])
  fun `test every start endpoint refuses a location_id of 256 characters`(endpoint: String) {
    val ex = assertThrows<SepValidationException> { createWithLocation(endpoint, "a".repeat(256)) }

    assertEquals("location_id exceeds 255 characters", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  // LOC-09
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "deposit-exchange", "withdraw", "withdraw-exchange"])
  fun `test every start endpoint refuses a location_id with a NUL character`(endpoint: String) {
    val ex = assertThrows<SepValidationException> { createWithLocation(endpoint, "\u0000a") }

    assertEquals("location_id contains a NUL character", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test withdraw from requested account`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .account("requested_account")
        .refundMemo("some text")
        .refundMemoType("text")
        .build()
    sep6Service.withdraw(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, "requested_account") }

    // Verify effects
    assertEquals("requested_account", slotTxn.captured.fromAccount)
    assertEquals("requested_account", slotEvent.captured.transaction.sourceAccount)
  }

  @Test
  fun `test withdraw without amount or type`() {
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .refundMemo("some text")
        .refundMemoType("text")
        .build()
    val response = sep6Service.withdraw(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawTxnWithoutAmountOrTypeJson,
      gson.toJson(slotTxn.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotTxn.captured.id.isNotEmpty())
    assertNotNull(slotTxn.captured.startedAt)

    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawTxnEventWithoutAmountOrTypeJson,
      gson.toJson(slotEvent.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotEvent.captured.id.isNotEmpty())
    assert(slotEvent.captured.transaction.id.isNotEmpty())
    assertNotNull(slotEvent.captured.transaction.startedAt)

    // Verify response
    assertEquals(slotTxn.captured.id, response.id)
    assertEquals(slotTxn.captured.memo, response.memo)
    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawResJson,
      gson.toJson(response),
      JSONCompareMode.LENIENT,
    )
  }

  @Test
  fun `test withdraw with unsupported asset`() {
    val unsupportedAsset = "??"
    val request =
      StartWithdrawRequest.builder()
        .assetCode(unsupportedAsset)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    every { requestValidator.getWithdrawAsset(unsupportedAsset) } throws
      SepValidationException("unsupported asset")

    assertThrows<SepValidationException> { sep6Service.withdraw(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(unsupportedAsset) }

    // Verify effects
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test withdraw with unsupported type`() {
    val unsupportedType = "??"
    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .fundingMethod(unsupportedType)
        .amount("100")
        .build()
    every { requestValidator.getWithdrawAsset(TEST_ASSET) } returns
      assetService.getAsset(TEST_ASSET) as StellarAssetInfo
    every { requestValidator.validateTypes(unsupportedType, TEST_ASSET, any()) } throws
      SepValidationException("unsupported type")

    assertThrows<SepValidationException> { sep6Service.withdraw(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes(unsupportedType, asset.code, asset.sep6.withdraw.methods)
    }

    // Verify effects
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test withdraw with bad amount`() {
    val badAmount = "0"
    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .fundingMethod("bank_account")
        .amount(badAmount)
        .build()
    every { requestValidator.validateAmount(badAmount, TEST_ASSET, any(), any(), any()) } throws
      SepValidationException("bad amount")

    assertThrows<SepValidationException> { sep6Service.withdraw(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.withdraw.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        badAmount,
        asset.code,
        asset.significantDecimals,
        asset.sep6.withdraw.minAmount,
        asset.sep6.withdraw.maxAmount,
      )
    }

    // Verify effects
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test withdraw does not send event if transaction fails to save`() {
    every { txnStore.save(any()) } throws RuntimeException("unexpected failure")

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .fundingMethod("bank_account")
        .amount("100")
        .build()

    assertThrows<java.lang.RuntimeException> { sep6Service.withdraw(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.withdraw.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        asset.code,
        asset.significantDecimals,
        asset.sep6.withdraw.minAmount,
        asset.sep6.withdraw.maxAmount,
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify { eventSession wasNot called }
  }

  @Test
  fun `test withdraw-exchange with quote`() {
    val sourceAsset = TEST_ASSET
    val destinationAsset = "iso4217:USD"

    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset(TEST_ASSET_SEP38_FORMAT)
        .amountOut("98")
        .amountOutAsset(destinationAsset)
        .feeDetails(FeeDetails("2", destinationAsset))
        .build()

    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(sourceAsset)
        .destinationAsset(destinationAsset)
        .quoteId(TEST_QUOTE_ID)
        .fundingMethod("bank_account")
        .amount("100")
        .refundMemo("some text")
        .refundMemoType("text")
        .build()
    val response = sep6Service.withdrawExchange(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.withdraw.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        asset.code,
        asset.significantDecimals,
        asset.sep6.withdraw.minAmount,
        asset.sep6.withdraw.maxAmount,
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        "100",
        any(),
        any()
      )
    }
    verify(exactly = 1) { txnStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawExchangeTxnJson,
      gson.toJson(slotTxn.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotTxn.captured.id.isNotEmpty())
    assertNotNull(slotTxn.captured.startedAt)

    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawExchangeTxnEventJson,
      gson.toJson(slotEvent.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotEvent.captured.id.isNotEmpty())
    assert(slotEvent.captured.transaction.id.isNotEmpty())
    assertNotNull(slotEvent.captured.transaction.startedAt)

    // Verify response
    assertEquals(slotTxn.captured.id, response.id)
    assertEquals(slotTxn.captured.memo, response.memo)
    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawResJson,
      gson.toJson(response),
      JSONCompareMode.LENIENT,
    )
  }

  @Test
  fun `test withdraw-exchange with quote passes the resolved destination asset as buyAsset`() {
    val sourceAsset = TEST_ASSET
    val destinationAsset = "iso4217:USD"

    every { txnStore.save(any()) } returns null
    every { eventSession.publish(any()) } returns Unit

    val slotBuyAsset = slot<AssetInfo>()
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        capture(slotBuyAsset),
        any(),
        any(),
        any(),
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset(TEST_ASSET_SEP38_FORMAT)
        .amountOut("98")
        .amountOutAsset(destinationAsset)
        .feeDetails(FeeDetails("2", destinationAsset))
        .build()

    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(sourceAsset)
        .destinationAsset(destinationAsset)
        .quoteId(TEST_QUOTE_ID)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    sep6Service.withdrawExchange(token, request)

    assertEquals(assetService.getAssetById(destinationAsset), slotBuyAsset.captured)
  }

  @Test
  fun `test withdraw-exchange without quote`() {
    val deadline = 100L
    every { sep6Config.initialUserDeadlineSeconds }.returns(deadline)
    val sourceAsset = TEST_ASSET
    val destinationAsset = "iso4217:USD"

    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(sourceAsset)
        .destinationAsset(destinationAsset)
        .fundingMethod("bank_account")
        .amount("100")
        .refundMemo("some text")
        .refundMemoType("text")
        .build()
    val response = sep6Service.withdrawExchange(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.withdraw.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        asset.code,
        asset.significantDecimals,
        asset.sep6.withdraw.minAmount,
        asset.sep6.withdraw.maxAmount,
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawExchangeTxnWithoutQuoteJson,
      gson.toJson(slotTxn.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotTxn.captured.id.isNotEmpty())
    assertNotNull(slotTxn.captured.startedAt)
    val dbDeadline = slotTxn.captured.userActionRequiredBy.epochSecond
    val expectedDeadline = Instant.now().plusSeconds(deadline).epochSecond
    Assertions.assertTrue(
      dbDeadline >= expectedDeadline - 2,
      "Expected $expectedDeadline got $dbDeadline}",
    )
    Assertions.assertTrue(
      dbDeadline <= expectedDeadline,
      "Expected $expectedDeadline got $dbDeadline}",
    )

    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawExchangeTxnWithoutQuoteEventJson,
      gson.toJson(slotEvent.captured),
      JSONCompareMode.LENIENT,
    )
    assert(slotEvent.captured.id.isNotEmpty())
    assert(slotEvent.captured.transaction.id.isNotEmpty())
    assertNotNull(slotEvent.captured.transaction.startedAt)

    // Verify response
    assertEquals(slotTxn.captured.id, response.id)
    assertEquals(slotTxn.captured.memo, response.memo)
    JSONAssert.assertEquals(
      Sep6ServiceTestData.withdrawResJson,
      gson.toJson(response),
      JSONCompareMode.LENIENT,
    )
  }

  @ParameterizedTest
  @CsvSource(
    value =
      [
        "some text|''|refund_memo and refund_memo_type must both be specified or both be omitted|true",
        "''|text|refund_memo and refund_memo_type must both be specified or both be omitted|true",
        "abc|foo|Invalid memo type: foo|true",
        "abc|id|Invalid memo abc of type: MEMO_ID|true",
        "abc|return|Invalid refund_memo/refund_memo_type: |false",
        "not-valid-base64!!|hash|Invalid refund_memo/refund_memo_type: |false",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa|text|Invalid refund_memo/refund_memo_type: |false",
      ],
    delimiter = '|',
  )
  fun `test withdraw-exchange rejects a malformed refund memo`(
    refundMemo: String,
    refundMemoType: String,
    expectedMessage: String,
    exact: Boolean,
  ) {
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .fundingMethod("bank_account")
        .amount("100")
        .refundMemo(refundMemo)
        .refundMemoType(refundMemoType)
        .build()

    val ex = assertThrows<SepValidationException> { sep6Service.withdrawExchange(token, request) }
    if (exact) {
      assertEquals(expectedMessage, ex.message)
    } else {
      Assertions.assertTrue(ex.message!!.startsWith(expectedMessage)) {
        "Expected message to start with '$expectedMessage' but was '${ex.message}'"
      }
    }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw-exchange from requested account`() {
    val sourceAsset = TEST_ASSET
    val destinationAsset = "iso4217:USD"

    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(sourceAsset)
        .destinationAsset(destinationAsset)
        .fundingMethod("bank_account")
        .amount("100")
        .account("requested_account")
        .refundMemo("some text")
        .refundMemoType("text")
        .build()
    sep6Service.withdrawExchange(token, request)

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, "requested_account") }

    // Verify effects
    assertEquals("requested_account", slotTxn.captured.fromAccount)
    assertEquals("requested_account", slotEvent.captured.transaction.sourceAccount)
  }

  @Test
  fun `test withdraw-exchange with unsupported source asset`() {
    val unsupportedAsset = "??"
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(unsupportedAsset)
        .destinationAsset("iso4217:USD")
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    every { requestValidator.getWithdrawAsset(unsupportedAsset) } throws
      SepValidationException("unsupported asset")

    assertThrows<SepValidationException> { sep6Service.withdrawExchange(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(unsupportedAsset) }

    // Verify effects
    verify { exchangeAmountsCalculator wasNot Called }
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test withdraw-exchange with unsupported destination asset`() {
    val unsupportedAsset = "??"
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset(unsupportedAsset)
        .fundingMethod("bank_account")
        .amount("100")
        .build()

    assertThrows<SepValidationException> { sep6Service.withdrawExchange(token, request) }
    verify { exchangeAmountsCalculator wasNot Called }
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test withdraw-exchange with unsupported type`() {
    val unsupportedType = "??"
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .fundingMethod(unsupportedType)
        .amount("100")
        .build()
    every { requestValidator.validateTypes(unsupportedType, TEST_ASSET, any()) } throws
      SepValidationException("unsupported type")

    assertThrows<SepValidationException> { sep6Service.withdrawExchange(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes(unsupportedType, asset.code, asset.sep6.withdraw.methods)
    }

    // Verify effects
    verify { exchangeAmountsCalculator wasNot Called }
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test withdraw-exchange with bad amount`() {
    val badAmount = "??"
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .fundingMethod("bank_account")
        .amount(badAmount)
        .build()
    every { requestValidator.getWithdrawAsset(TEST_ASSET) } returns
      assetService.getAsset(TEST_ASSET) as StellarAssetInfo
    every { requestValidator.validateAmount(badAmount, TEST_ASSET, any(), any(), any()) } throws
      SepValidationException("bad amount")

    assertThrows<SepValidationException> { sep6Service.withdrawExchange(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.withdraw.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        badAmount,
        asset.code,
        asset.significantDecimals,
        asset.sep6.withdraw.minAmount,
        asset.sep6.withdraw.maxAmount,
      )
    }

    // Verify effects
    verify { exchangeAmountsCalculator wasNot Called }
    verify { txnStore wasNot Called }
    verify { eventSession wasNot Called }
  }

  @Test
  fun `test withdraw-exchange does not send event if transaction fails to save`() {
    every { txnStore.save(any()) } throws RuntimeException("unexpected failure")

    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    every { requestValidator.getWithdrawAsset(TEST_ASSET) } returns
      assetService.getAsset(TEST_ASSET) as StellarAssetInfo

    assertThrows<java.lang.RuntimeException> { sep6Service.withdrawExchange(token, request) }

    // Verify validations
    verify(exactly = 1) { requestValidator.getWithdrawAsset(TEST_ASSET) }
    verify(exactly = 1) {
      requestValidator.validateTypes("bank_account", asset.code, asset.sep6.withdraw.methods)
    }
    verify(exactly = 1) {
      requestValidator.validateAmount(
        "100",
        asset.code,
        asset.significantDecimals,
        asset.sep6.withdraw.minAmount,
        asset.sep6.withdraw.maxAmount,
      )
    }
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, TEST_ACCOUNT) }

    // Verify effects
    verify(exactly = 1) { txnStore.save(any()) }
    verify { eventSession wasNot called }
  }

  @Test
  fun `test find transaction by id`() {
    val depositTxn = createDepositTxn(TEST_ACCOUNT)
    val request = GetTransactionRequest.builder().id(depositTxn.id).lang("en-US").build()
    every { txnStore.findByTransactionId(depositTxn.id) } returns depositTxn

    sep6Service.findTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    verify { txnStore.findByTransactionId(depositTxn.id) }
  }

  @Test
  fun `test find transaction by stellar transaction id`() {
    val depositTxn = createDepositTxn(TEST_ACCOUNT)
    val request =
      GetTransactionRequest.builder()
        .stellarTransactionId(depositTxn.stellarTransactionId)
        .lang("en-US")
        .build()
    every { txnStore.findByStellarTransactionId(depositTxn.stellarTransactionId) } returns
      depositTxn

    sep6Service.findTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    verify { txnStore.findByStellarTransactionId(depositTxn.stellarTransactionId) }
  }

  @Test
  fun `test find transaction by external transaction id`() {
    val depositTxn = createDepositTxn(TEST_ACCOUNT)
    val request =
      GetTransactionRequest.builder()
        .externalTransactionId(depositTxn.externalTransactionId)
        .lang("en-US")
        .build()
    every { txnStore.findByExternalTransactionId(depositTxn.externalTransactionId) } returns
      depositTxn

    sep6Service.findTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    verify { txnStore.findByExternalTransactionId(depositTxn.externalTransactionId) }
  }

  @Test
  fun `test find transaction missing ids`() {
    val request = GetTransactionRequest.builder().lang("en-US").build()

    assertThrows<SepValidationException> {
      sep6Service.findTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
    }
    verify { txnStore wasNot Called }
  }

  @Test
  fun `test find transaction with non-existent id`() {
    val request =
      GetTransactionRequest.builder().id(UUID.randomUUID().toString()).lang("en-US").build()
    every { txnStore.findByTransactionId(any()) } returns null

    assertThrows<NotFoundException> {
      sep6Service.findTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
    }

    verify { txnStore.findByTransactionId(any()) }
  }

  @Test
  fun `test find transaction belonging to different account`() {
    val depositTxn = createDepositTxn("other-account")
    val request = GetTransactionRequest.builder().id(depositTxn.id).lang("en-US").build()
    every { txnStore.findByTransactionId(depositTxn.id) } returns depositTxn

    assertThrows<NotFoundException> {
      sep6Service.findTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
    }

    verify { txnStore.findByTransactionId(depositTxn.id) }
  }

  @Test
  fun `test find transaction with different account memo`() {
    val depositTxn = createDepositTxn(TEST_ACCOUNT, "other-memo")
    val request = GetTransactionRequest.builder().id(depositTxn.id).lang("en-US").build()
    every { txnStore.findByTransactionId(depositTxn.id) } returns depositTxn

    val ex =
      assertThrows<NotFoundException> {
        sep6Service.findTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
      }
    assertEquals("transaction not found", ex.message)

    verify { txnStore.findByTransactionId(depositTxn.id) }
  }

  @Test
  fun `test find transactions with account mismatch`() {
    val request =
      GetTransactionsRequest.builder()
        .assetCode(TEST_ASSET)
        .account(TEST_ACCOUNT)
        .noOlderThan(Instant.now().toString())
        .limit(10)
        .kind("deposit")
        .pagingId("1")
        .lang("en-US")
        .build()

    assertThrows<SepNotAuthorizedException> {
      sep6Service.findTransactions(TestHelper.createWebAuthJwt("other-account"), request)
    }
    verify { txnStore wasNot Called }
  }

  // Runs the block with the real language helper and the given language list; mockk records the
  // helper's calls (an unstubbed call runs the original).
  private fun <T> withRealLanguageHelper(languages: List<String>, block: () -> T): T {
    SepLanguageHelper.reset()
    every { languageConfig.languages } returns languages
    mockkStatic(SepLanguageHelper::class)
    try {
      return block()
    } finally {
      unmockkStatic(SepLanguageHelper::class)
      SepLanguageHelper.reset()
    }
  }

  // LANGB-11
  @ParameterizedTest
  @ValueSource(ints = [0, 1, 3])
  fun `test find transactions validates the language once per request`(rows: Int) {
    val txns = (1..rows).map { createDepositTxn(TEST_ACCOUNT) }
    assertEquals(rows, txns.size)
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any()) } returns txns
    val request =
      GetTransactionsRequest.builder().assetCode(TEST_ASSET).limit(10).lang("en-US").build()

    withRealLanguageHelper(listOf("en", "en-US")) {
      val response =
        sep6Service.findTransactions(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

      assertEquals(rows, response.transactions.size)
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), any()) }
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), "en-US") }
    }
  }

  // LANGB-12
  @Test
  fun `test find transactions builds every row with the resolved language`() {
    val txns = (1..3).map { createDepositTxn(TEST_ACCOUNT) }
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any()) } returns txns
    val request =
      GetTransactionsRequest.builder().assetCode(TEST_ASSET).limit(10).lang("fr-BE").build()

    withRealLanguageHelper(listOf("en", "en-US", "fr-FR")) {
      val response =
        sep6Service.findTransactions(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

      assertEquals(3, response.transactions.size)
      verify(exactly = 3) { sep6MoreInfoUrlConstructor.construct(any(), "fr-FR") }
      verify(exactly = 0) { sep6MoreInfoUrlConstructor.construct(any(), neq("fr-FR")) }
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), any()) }
    }
  }

  @Test
  fun `test find transactions with omitted account queries store with token account`() {
    val depositTxn = createDepositTxn(TEST_ACCOUNT)
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any()) } returns listOf(depositTxn)
    val request =
      GetTransactionsRequest.builder().assetCode(TEST_ASSET).limit(10).lang("en-US").build()

    val response = sep6Service.findTransactions(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    verify(exactly = 1) { txnStore.findTransactions(TEST_ACCOUNT, null, request) }
    assertEquals(1, response.transactions.size)
  }

  @Test
  fun `test find transactions with blank account behaves like omitted account`() {
    val depositTxn = createDepositTxn(TEST_ACCOUNT)
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any()) } returns listOf(depositTxn)
    val request =
      GetTransactionsRequest.builder()
        .assetCode(TEST_ASSET)
        .account("")
        .limit(10)
        .lang("en-US")
        .build()

    val response = assertDoesNotThrow {
      sep6Service.findTransactions(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
    }

    verify(exactly = 1) { txnStore.findTransactions(TEST_ACCOUNT, null, request) }
    assertEquals(1, response.transactions.size)
  }

  @Test
  fun `test find transactions with unsupported asset`() {
    val request =
      GetTransactionsRequest.builder()
        .assetCode("???")
        .account(TEST_ACCOUNT)
        .noOlderThan(Instant.now().toString())
        .limit(10)
        .kind("deposit")
        .pagingId("1")
        .lang("en-US")
        .build()

    assertThrows<SepValidationException> {
      sep6Service.findTransactions(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
    }
    verify { txnStore wasNot Called }
  }

  @Test
  fun `test find transactions`() {
    val depositTxn = createDepositTxn(TEST_ACCOUNT)
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any()) } returns listOf(depositTxn)
    val request =
      GetTransactionsRequest.builder()
        .assetCode(TEST_ASSET)
        .account(TEST_ACCOUNT)
        .noOlderThan(Instant.now().toString())
        .limit(10)
        .kind("deposit")
        .pagingId("1")
        .lang("en-US")
        .build()
    val response = sep6Service.findTransactions(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    verify(exactly = 1) { txnStore.findTransactions(TEST_ACCOUNT, null, request) }

    JSONAssert.assertEquals(Sep6ServiceTestData.transactionsJson, gson.toJson(response), true)
  }

  @Test
  fun `test deposit with muxed token stores muxed address as webAuthAccount`() {
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(TEST_ACCOUNT)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    sep6Service.deposit(muxedJwt, request)

    assertEquals(muxedJwt.muxedAccount, slotTxn.captured.webAuthAccount)
    Assertions.assertNotEquals(TEST_ACCOUNT, slotTxn.captured.webAuthAccount)
  }

  @Test
  fun `test deposit with muxed token and omitted account uses muxed address as destination`() {
    // Regression test: the empty/omitted-account fallback must prefer getOwnerAccount() (which
    // returns the muxed M-address when present) over getAccount() (always the demuxed base
    // account), or a muxed JWT's own sub-account destination is silently lost.
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request = StartDepositRequest.builder().assetCode(TEST_ASSET).fundingMethod("SWIFT").build()
    sep6Service.deposit(muxedJwt, request)

    assertEquals(muxedJwt.muxedAccount, slotTxn.captured.toAccount)
    Assertions.assertNotEquals(TEST_ACCOUNT, slotTxn.captured.toAccount)
  }

  @Test
  fun `test depositExchange with muxed token and omitted account uses muxed address as destination`() {
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .fundingMethod("SWIFT")
        .build()
    sep6Service.depositExchange(muxedJwt, request)

    assertEquals(muxedJwt.muxedAccount, slotTxn.captured.toAccount)
    Assertions.assertNotEquals(TEST_ACCOUNT, slotTxn.captured.toAccount)
  }

  @Test
  fun `test withdraw with muxed token stores muxed address as webAuthAccount`() {
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    sep6Service.withdraw(muxedJwt, request)

    assertEquals(muxedJwt.muxedAccount, slotTxn.captured.webAuthAccount)
    Assertions.assertNotEquals(TEST_ACCOUNT, slotTxn.captured.webAuthAccount)
  }

  @Test
  fun `test withdraw with muxed token and omitted account uses muxed address as source`() {
    // Regression test: the empty/omitted-account fallback must prefer getOwnerAccount() (which
    // returns the muxed M-address when present) over getAccount() (always the demuxed base
    // account), or a muxed JWT's own sub-account source is silently lost.
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    sep6Service.withdraw(muxedJwt, request)

    assertEquals(muxedJwt.muxedAccount, slotTxn.captured.fromAccount)
    Assertions.assertNotEquals(TEST_ACCOUNT, slotTxn.captured.fromAccount)
  }

  @Test
  fun `test withdrawExchange with muxed token and omitted account uses muxed address as source`() {
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val slotTxn = slot<Sep6Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .amount("100")
        .fundingMethod("bank_account")
        .build()
    sep6Service.withdrawExchange(muxedJwt, request)

    assertEquals(muxedJwt.muxedAccount, slotTxn.captured.fromAccount)
    Assertions.assertNotEquals(TEST_ACCOUNT, slotTxn.captured.fromAccount)
  }

  @Test
  fun `test find transaction rejects different muxed sub-id on same underlying account`() {
    val muxedAJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val muxedBJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 22L)

    val depositTxn = createDepositTxn(muxedAJwt.muxedAccount)
    val request = GetTransactionRequest.builder().id(depositTxn.id).lang("en-US").build()
    every { txnStore.findByTransactionId(depositTxn.id) } returns depositTxn

    // Muxed A can read its own transaction.
    sep6Service.findTransaction(muxedAJwt, request)
    // Muxed B (same underlying G) cannot.
    assertThrows<NotFoundException> { sep6Service.findTransaction(muxedBJwt, request) }
  }

  @Test
  fun `test find transaction allows muxed user to read own legacy G-stored row by ID`() {
    // Backwards-compat path for transactions created before muxed-aware storage:
    // webAuthAccount was stored as the underlying G-account. A muxed token reading
    // such a legacy row by ID is admitted via the G-fallback branch.
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)

    val legacyTxn = createDepositTxn(TEST_ACCOUNT) // legacy: G-stored, no muxed info
    val request = GetTransactionRequest.builder().id(legacyTxn.id).lang("en-US").build()
    every { txnStore.findByTransactionId(legacyTxn.id) } returns legacyTxn

    sep6Service.findTransaction(muxedJwt, request)

    verify { txnStore.findByTransactionId(legacyTxn.id) }
  }

  @Test
  fun `test find transactions only queries store for muxed account, not underlying G`() {
    val muxedAJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val depositTxn = createDepositTxn(muxedAJwt.muxedAccount)
    every { txnStore.findTransactions(muxedAJwt.muxedAccount, any(), any()) } returns
      listOf(depositTxn)

    val request =
      GetTransactionsRequest.builder()
        .assetCode(TEST_ASSET)
        .account(muxedAJwt.muxedAccount)
        .noOlderThan(Instant.now().toString())
        .limit(10)
        .kind("deposit")
        .pagingId("1")
        .lang("en-US")
        .build()

    sep6Service.findTransactions(muxedAJwt, request)

    verify(exactly = 1) { txnStore.findTransactions(muxedAJwt.muxedAccount, null, request) }
    verify(exactly = 0) { txnStore.findTransactions(TEST_ACCOUNT, null, request) }
  }

  @Test
  fun `test find transactions rejects request using underlying G when authenticated as muxed`() {
    val muxedAJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)

    val request =
      GetTransactionsRequest.builder()
        .assetCode(TEST_ASSET)
        .account(TEST_ACCOUNT)
        .noOlderThan(Instant.now().toString())
        .limit(10)
        .kind("deposit")
        .pagingId("1")
        .lang("en-US")
        .build()

    assertThrows<SepNotAuthorizedException> { sep6Service.findTransactions(muxedAJwt, request) }
    verify { txnStore wasNot Called }
  }

  private fun createDepositTxn(
    webAuthAccount: String,
    webAuthAccountMemo: String? = null,
  ): Sep6Transaction {
    val txn = PojoSep6Transaction()

    val payment = RefundPayment()
    payment.id = "refund-payment-id"
    payment.idType = RefundPayment.IdType.EXTERNAL
    payment.amount = Amount.create("100", "USD")
    payment.fee = Amount.create("0", "USD")

    val refunds = Refunds()
    refunds.amountRefunded = Amount.create("100", "USD")
    refunds.amountFee = Amount.create("0", "USD")
    refunds.payments = arrayOf(payment)

    txn.id = "2cb630d3-030b-4a0e-9d9d-f26b1df25d12"
    txn.kind = "deposit"
    txn.status = "complete"
    txn.statusEta = 5
    txn.amountIn = "100"
    txn.amountInAsset = "USD"
    txn.amountOut = "98"
    txn.amountOutAsset = "USDC"
    txn.amountFee = "2"
    txn.amountOutAsset = "stellar:USDC:GABCD"
    txn.webAuthAccount = webAuthAccount
    txn.webAuthAccountMemo = webAuthAccountMemo
    txn.fromAccount = "GABCD"
    txn.toAccount = "GABCD"
    txn.memo = "some memo"
    txn.memoType = "text"
    txn.startedAt = Instant.ofEpochMilli(1690908800000L)
    txn.updatedAt = Instant.ofEpochMilli(1690908800000L)
    txn.completedAt = Instant.ofEpochMilli(1690908800000L)
    txn.stellarTransactionId = "stellar-id"
    txn.externalTransactionId = "external-id"
    txn.message = "some message"
    txn.refunds = refunds
    txn.requiredInfoMessage = "some info message"
    txn.requiredInfoUpdates = listOf("first_name", "last_name")

    return txn
  }

  @Test
  fun `test depositExchange rejects already-bound quote`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } throws BadRequestException("quote(id=$TEST_QUOTE_ID) has already been used")
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()
    val ex = assertThrows<BadRequestException> { sep6Service.depositExchange(token, request) }
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test depositExchange bind failure rejects second use`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset("iso4217:USD")
        .amountOut("98")
        .amountOutAsset(TEST_ASSET_SEP38_FORMAT)
        .feeDetails(FeeDetails("2", TEST_ASSET_SEP38_FORMAT))
        .build()
    every { txnStore.save(any()) } returns null
    every { exchangeAmountsCalculator.bindQuoteToTransaction(TEST_QUOTE_ID, any()) } throws
      BadRequestException("quote(id=$TEST_QUOTE_ID) has already been used")
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()
    val ex = assertThrows<BadRequestException> { sep6Service.depositExchange(token, request) }
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test withdrawExchange rejects already-bound quote`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } throws BadRequestException("quote(id=$TEST_QUOTE_ID) has already been used")
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    val ex = assertThrows<BadRequestException> { sep6Service.withdrawExchange(token, request) }
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test withdrawExchange bind failure rejects second use`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset(TEST_ASSET_SEP38_FORMAT)
        .amountOut("98")
        .amountOutAsset("iso4217:USD")
        .feeDetails(FeeDetails("2", "iso4217:USD"))
        .build()
    every { txnStore.save(any()) } returns null
    every { exchangeAmountsCalculator.bindQuoteToTransaction(TEST_QUOTE_ID, any()) } throws
      BadRequestException("quote(id=$TEST_QUOTE_ID) has already been used")
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .fundingMethod("bank_account")
        .amount("100")
        .build()
    val ex = assertThrows<BadRequestException> { sep6Service.withdrawExchange(token, request) }
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test depositExchange passes the funding method as the sell delivery method`() {
    every { txnStore.save(any()) } returns null
    every { eventSession.publish(any()) } returns Unit
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset("iso4217:USD")
        .amountOut("98")
        .amountOutAsset(TEST_ASSET_SEP38_FORMAT)
        .feeDetails(FeeDetails("2", TEST_ASSET_SEP38_FORMAT))
        .build()
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()

    sep6Service.depositExchange(token, request)

    verify(exactly = 1) {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        "SWIFT",
        null
      )
    }
  }

  @Test
  fun `test withdrawExchange passes the funding method as the buy delivery method`() {
    every { txnStore.save(any()) } returns null
    every { eventSession.publish(any()) } returns Unit
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset(TEST_ASSET_SEP38_FORMAT)
        .amountOut("98")
        .amountOutAsset("iso4217:USD")
        .feeDetails(FeeDetails("2", "iso4217:USD"))
        .build()
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .fundingMethod("bank_account")
        .amount("100")
        .build()

    sep6Service.withdrawExchange(token, request)

    verify(exactly = 1) {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        null,
        "bank_account",
      )
    }
  }

  @Test
  fun `test depositExchange propagates a funding-method conflict and persists nothing`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } throws
      BadRequestException("funding_method(SWIFT) does not match quote sell delivery method(WIRE)")
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()

    val ex = assertThrows<BadRequestException> { sep6Service.depositExchange(token, request) }
    assertEquals(
      "funding_method(SWIFT) does not match quote sell delivery method(WIRE)",
      ex.message,
    )
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { exchangeAmountsCalculator.bindQuoteToTransaction(any(), any()) }
  }

  @Test
  fun `test withdrawExchange propagates a funding-method conflict and persists nothing`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } throws
      BadRequestException(
        "funding_method(bank_account) does not match quote buy delivery method(WIRE)"
      )
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .fundingMethod("bank_account")
        .amount("100")
        .build()

    val ex = assertThrows<BadRequestException> { sep6Service.withdrawExchange(token, request) }
    assertEquals(
      "funding_method(bank_account) does not match quote buy delivery method(WIRE)",
      ex.message,
    )
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { exchangeAmountsCalculator.bindQuoteToTransaction(any(), any()) }
  }

  @Test
  fun `test deposit enforces destination policy — rejects account not on allowlist`() {
    val allowedAccount = TestAccounts.USDC_ISSUER
    val attackerAccount = TestAccounts.OTHER_USER_ACCOUNT
    every { clientService.getClientConfigBySigningKey(TEST_ACCOUNT) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf(TEST_ACCOUNT))
        .allowAnyDestination(false)
        .destinationAccounts(setOf(allowedAccount))
        .build()

    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(attackerAccount)
        .fundingMethod("SWIFT")
        .build()

    assertThrows<SepValidationException> { sep6ServiceWithRealValidator.deposit(token, request) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test deposit enforces destination policy — allows account on allowlist`() {
    val whitelistedAccount = TestAccounts.USDC_ISSUER
    every { clientService.getClientConfigBySigningKey(TEST_ACCOUNT) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf(TEST_ACCOUNT))
        .allowAnyDestination(false)
        .destinationAccounts(setOf(whitelistedAccount))
        .build()
    every { txnStore.save(any()) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(whitelistedAccount)
        .fundingMethod("SWIFT")
        .build()

    val response = sep6ServiceWithRealValidator.deposit(token, request)
    assertNotNull(response.id)
    verify(exactly = 1) { txnStore.save(any()) }
  }

  @Test
  fun `test depositExchange enforces destination policy — rejects account not on allowlist`() {
    val allowedAccount = TestAccounts.USDC_ISSUER
    val attackerAccount = TestAccounts.OTHER_USER_ACCOUNT
    every { clientService.getClientConfigBySigningKey(TEST_ACCOUNT) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf(TEST_ACCOUNT))
        .allowAnyDestination(false)
        .destinationAccounts(setOf(allowedAccount))
        .build()

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .account(attackerAccount)
        .fundingMethod("SWIFT")
        .build()

    assertThrows<SepValidationException> {
      sep6ServiceWithRealValidator.depositExchange(token, request)
    }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test deposit allows any destination when allowAnyDestination is true`() {
    val anyAccount = TestAccounts.OTHER_USER_ACCOUNT
    every { clientService.getClientConfigBySigningKey(TEST_ACCOUNT) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf(TEST_ACCOUNT))
        .allowAnyDestination(true)
        .build()
    every { txnStore.save(any()) } returns null
    every { eventSession.publish(any()) } returns Unit

    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(anyAccount)
        .fundingMethod("SWIFT")
        .build()

    val response = sep6ServiceWithRealValidator.deposit(token, request)
    assertNotNull(response.id)
    verify(exactly = 1) { txnStore.save(any()) }
  }

  @Test
  fun `test depositExchange rejects a quote whose credited amount exceeds max_amount`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset("iso4217:USD")
        .amountOut("1000000")
        .amountOutAsset(TEST_ASSET_SEP38_FORMAT)
        .feeDetails(FeeDetails("0", TEST_ASSET_SEP38_FORMAT))
        .build()

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()

    val ex =
      assertThrows<SepValidationException> {
        sep6ServiceWithRealValidator.depositExchange(token, request)
      }
    assert(ex.message!!.contains("invalid amount 1000000 for asset $TEST_ASSET"))
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test depositExchange rejects a quote whose credited amount is below min_amount`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("100")
        .amountInAsset("iso4217:USD")
        .amountOut("0.5")
        .amountOutAsset(TEST_ASSET_SEP38_FORMAT)
        .feeDetails(FeeDetails("0", TEST_ASSET_SEP38_FORMAT))
        .build()

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .amount("100")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()

    val ex =
      assertThrows<SepValidationException> {
        sep6ServiceWithRealValidator.depositExchange(token, request)
      }
    assert(ex.message!!.contains("invalid amount 0.5 for asset $TEST_ASSET"))
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test depositExchange succeeds when the credited amount is within limits`() {
    // The source amount (10001) is outside the destination asset's [1, 10000] deposit range, but
    // the request is denominated in the source asset, and the quoted, credited destination amount
    // (98) is within range — this must succeed, not be rejected on the source/destination mismatch.
    every { txnStore.save(any()) } returns null
    every { eventSession.publish(any()) } returns Unit
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns
      Amounts.builder()
        .amountIn("10001")
        .amountInAsset("iso4217:USD")
        .amountOut("98")
        .amountOutAsset(TEST_ASSET_SEP38_FORMAT)
        .feeDetails(FeeDetails("2", TEST_ASSET_SEP38_FORMAT))
        .build()

    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .quoteId(TEST_QUOTE_ID)
        .amount("10001")
        .account(TEST_ACCOUNT)
        .fundingMethod("SWIFT")
        .build()

    val response = sep6ServiceWithRealValidator.depositExchange(token, request)
    assertNotNull(response.id)
    verify(exactly = 1) { txnStore.save(any()) }
  }

  @Test
  fun `test validatePatchTransactionFields rejects null requested list`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.requiredInfoUpdates = null
    val request =
      Sep6PatchTransactionRequest.builder().id(txn.id).transaction(mapOf("dest" to "12345")).build()

    val ex =
      assertThrows<BadRequestException> { sep6Service.validatePatchTransactionFields(txn, request) }
    assertEquals("Transaction (${txn.id}) is not expecting any updates", ex.message)
  }

  @Test
  fun `test validatePatchTransactionFields rejects empty requested list`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.requiredInfoUpdates = emptyList()
    val request =
      Sep6PatchTransactionRequest.builder().id(txn.id).transaction(mapOf("dest" to "12345")).build()

    val ex =
      assertThrows<BadRequestException> { sep6Service.validatePatchTransactionFields(txn, request) }
    assertEquals("Transaction (${txn.id}) is not expecting any updates", ex.message)
  }

  @Test
  fun `test validatePatchTransactionFields rejects null transaction`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.requiredInfoUpdates = listOf("dest")
    val request = Sep6PatchTransactionRequest.builder().id(txn.id).transaction(null).build()

    val ex =
      assertThrows<BadRequestException> { sep6Service.validatePatchTransactionFields(txn, request) }
    assertEquals("transaction must be specified", ex.message)
  }

  @Test
  fun `test validatePatchTransactionFields rejects empty transaction`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.requiredInfoUpdates = listOf("dest")
    val request = Sep6PatchTransactionRequest.builder().id(txn.id).transaction(emptyMap()).build()

    val ex =
      assertThrows<BadRequestException> { sep6Service.validatePatchTransactionFields(txn, request) }
    assertEquals("transaction must be specified", ex.message)
  }

  @Test
  fun `test validatePatchTransactionFields rejects unexpected field`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.requiredInfoUpdates = listOf("dest")
    val request =
      Sep6PatchTransactionRequest.builder()
        .id(txn.id)
        .transaction(mapOf("dest" to "12345", "unexpected" to "value"))
        .build()

    val ex =
      assertThrows<BadRequestException> { sep6Service.validatePatchTransactionFields(txn, request) }
    assertEquals("[unexpected] is not a expected field", ex.message)
  }

  @Test
  fun `test validatePatchTransactionFields rejects null value`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.requiredInfoUpdates = listOf("dest")
    // A JSON `"dest": null` deserializes to a null map entry -- this must not silently count as
    // the field having been supplied.
    val request =
      gson.fromJson(
        """{"id": "${txn.id}", "transaction": {"dest": null}}""",
        Sep6PatchTransactionRequest::class.java,
      )

    val ex =
      assertThrows<BadRequestException> { sep6Service.validatePatchTransactionFields(txn, request) }
    assertEquals("[dest] must not be null", ex.message)
  }

  @Test
  fun `test validatePatchTransactionFields rejects missing requested field`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.requiredInfoUpdates = listOf("dest", "dest_extra")
    val request =
      Sep6PatchTransactionRequest.builder().id(txn.id).transaction(mapOf("dest" to "12345")).build()

    val ex =
      assertThrows<BadRequestException> { sep6Service.validatePatchTransactionFields(txn, request) }
    assertEquals("[dest_extra] is required", ex.message)
  }

  @Test
  fun `test validatePatchTransactionFields accepts all requested fields supplied`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.requiredInfoUpdates = listOf("dest", "dest_extra")
    val request =
      Sep6PatchTransactionRequest.builder()
        .id(txn.id)
        .transaction(mapOf("dest" to "12345", "dest_extra" to "021000021"))
        .build()

    assertDoesNotThrow { sep6Service.validatePatchTransactionFields(txn, request) }
  }

  @Test
  fun `test patchTransaction succeeds and returns the transaction to pending_anchor`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.status = "pending_transaction_info_update"
    txn.requiredInfoUpdates = listOf("dest", "dest_extra")
    txn.requiredInfoMessage = "please update your bank details"
    every { txnStore.findByTransactionId(txn.id) } returns txn
    every { txnStore.save(any()) } answers { firstArg() }

    val request =
      Sep6PatchTransactionRequest.builder()
        .id(txn.id)
        .transaction(mapOf("dest" to "12345678901234", "dest_extra" to "021000021"))
        .build()

    val response = sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    assertEquals(txn.id, response.transaction.id)
    assertEquals("pending_anchor", response.transaction.status)
    assertEquals("pending_anchor", txn.status)
    assertEquals(null, txn.requiredInfoUpdates)
    assertEquals(null, txn.requiredInfoMessage)
    assertEquals(
      mapOf("dest" to "12345678901234", "dest_extra" to "021000021"),
      txn.fields,
    )
    verify(exactly = 1) { txnStore.save(any()) }
  }

  @Test
  fun `test patchTransaction publishes exactly one TRANSACTION_STATUS_CHANGED event`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.status = "pending_transaction_info_update"
    txn.requiredInfoUpdates = listOf("dest")
    every { txnStore.findByTransactionId(txn.id) } returns txn
    every { txnStore.save(any()) } answers { firstArg() }
    val slotEvent = slot<AnchorEvent>()
    every { eventSession.publish(capture(slotEvent)) } returns Unit

    val request =
      Sep6PatchTransactionRequest.builder().id(txn.id).transaction(mapOf("dest" to "1")).build()
    sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    verify(exactly = 1) { eventSession.publish(any()) }
    assertEquals(AnchorEvent.Type.TRANSACTION_STATUS_CHANGED, slotEvent.captured.type)
    assertEquals("6", slotEvent.captured.sep)
    assertEquals("pending_anchor", slotEvent.captured.transaction.status.toString())
  }

  @Test
  fun `test patchTransaction keeps earlier fields across rounds`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.status = "pending_transaction_info_update"
    txn.fields = mutableMapOf("a" to "1", "b" to "2")
    txn.requiredInfoUpdates = listOf("b", "c")
    every { txnStore.findByTransactionId(txn.id) } returns txn
    every { txnStore.save(any()) } answers { firstArg() }

    val request =
      Sep6PatchTransactionRequest.builder()
        .id(txn.id)
        .transaction(mapOf("b" to "3", "c" to "4"))
        .build()
    sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    assertEquals(mapOf("a" to "1", "b" to "3", "c" to "4"), txn.fields)
  }

  @Test
  fun `test patchTransaction with unknown id throws not found`() {
    every { txnStore.findByTransactionId(any()) } returns null
    val request =
      Sep6PatchTransactionRequest.builder()
        .id(UUID.randomUUID().toString())
        .transaction(mapOf("dest" to "1"))
        .build()

    val ex =
      assertThrows<NotFoundException> {
        sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
      }
    assertEquals("transaction not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test patchTransaction for a foreign account throws not found`() {
    val txn = createDepositTxn("other-account")
    txn.status = "pending_transaction_info_update"
    txn.requiredInfoUpdates = listOf("dest")
    every { txnStore.findByTransactionId(txn.id) } returns txn
    val request =
      Sep6PatchTransactionRequest.builder().id(txn.id).transaction(mapOf("dest" to "1")).build()

    val ex =
      assertThrows<NotFoundException> {
        sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
      }
    assertEquals("transaction not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test patchTransaction for a foreign memo throws not found`() {
    val txn = createDepositTxn(TEST_ACCOUNT, "other-memo")
    txn.status = "pending_transaction_info_update"
    txn.requiredInfoUpdates = listOf("dest")
    every { txnStore.findByTransactionId(txn.id) } returns txn
    val request =
      Sep6PatchTransactionRequest.builder().id(txn.id).transaction(mapOf("dest" to "1")).build()

    val ex =
      assertThrows<NotFoundException> {
        sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
      }
    assertEquals("transaction not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test patchTransaction with wrong status throws bad request`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.status = "pending_anchor"
    every { txnStore.findByTransactionId(txn.id) } returns txn
    val request =
      Sep6PatchTransactionRequest.builder().id(txn.id).transaction(mapOf("dest" to "1")).build()

    val ex =
      assertThrows<BadRequestException> {
        sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
      }
    assertEquals("transaction (id=${txn.id}) does not need update", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test patchTransaction validator failure propagates and changes nothing`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.status = "pending_transaction_info_update"
    txn.requiredInfoUpdates = listOf("dest")
    every { txnStore.findByTransactionId(txn.id) } returns txn
    val request =
      Sep6PatchTransactionRequest.builder()
        .id(txn.id)
        .transaction(mapOf("dest" to "1", "unexpected" to "2"))
        .build()

    val ex =
      assertThrows<BadRequestException> {
        sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
      }
    assertEquals("[unexpected] is not a expected field", ex.message)
    assertEquals("pending_transaction_info_update", txn.status)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  // HackerOne #4267842 sibling path: SEP-6 `fields` is the same kind of JSON column, parsed on
  // every
  // load of the row.
  @Test
  fun `test patchTransaction refuses a value of 1025 characters and changes nothing`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.status = "pending_transaction_info_update"
    txn.fields = mutableMapOf("a" to "1")
    txn.requiredInfoUpdates = listOf("dest")
    every { txnStore.findByTransactionId(txn.id) } returns txn
    val request =
      Sep6PatchTransactionRequest.builder()
        .id(txn.id)
        .transaction(mapOf("dest" to "1".repeat(1025)))
        .build()

    val ex =
      assertThrows<BadRequestException> {
        sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
      }
    assertEquals("transaction value for [dest] exceeds 1024 characters", ex.message)
    assertEquals(mapOf("a" to "1"), txn.fields)
    assertEquals("pending_transaction_info_update", txn.status)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  // HackerOne #4287827: SEP-6 `fields` is a JSON column bound as jsonb, which refuses U+0000.
  @Test
  fun `test patchTransaction refuses a value holding a NUL and changes nothing`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.status = "pending_transaction_info_update"
    txn.fields = mutableMapOf("a" to "1")
    txn.requiredInfoUpdates = listOf("dest")
    every { txnStore.findByTransactionId(txn.id) } returns txn
    val request =
      Sep6PatchTransactionRequest.builder()
        .id(txn.id)
        .transaction(mapOf("dest" to "123\u0000456"))
        .build()

    val ex =
      assertThrows<BadRequestException> {
        sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)
      }
    assertEquals("transaction value for [dest] contains a NUL character", ex.message)
    assertEquals(mapOf("a" to "1"), txn.fields)
    assertEquals("pending_transaction_info_update", txn.status)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test patchTransaction stores a value of exactly 1024 characters`() {
    val txn = createDepositTxn(TEST_ACCOUNT)
    txn.status = "pending_transaction_info_update"
    txn.requiredInfoUpdates = listOf("dest")
    every { txnStore.findByTransactionId(txn.id) } returns txn
    every { txnStore.save(any()) } answers { firstArg() }
    val value = "1".repeat(1024)
    val request =
      Sep6PatchTransactionRequest.builder().id(txn.id).transaction(mapOf("dest" to value)).build()

    sep6Service.patchTransaction(TestHelper.createWebAuthJwt(TEST_ACCOUNT), request)

    assertEquals(mapOf("dest" to value), txn.fields)
    assertEquals("pending_anchor", txn.status)
  }

  @Test
  fun `test patchTransaction with null token throws not authorized`() {
    val request =
      Sep6PatchTransactionRequest.builder()
        .id(UUID.randomUUID().toString())
        .transaction(mapOf("dest" to "1"))
        .build()

    assertThrows<SepNotAuthorizedException> { sep6Service.patchTransaction(null, request) }
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  // --- quote ownership: each exchange entry point checks the quote against its own token ---

  private fun ownedQuoteAmounts(buyAsset: String) =
    Amounts.builder()
      .amountIn("100")
      .amountInAsset("iso4217:USD")
      .amountOut("98")
      .amountOutAsset(buyAsset)
      .feeDetails(FeeDetails("2", buyAsset))
      .build()

  private fun depositExchangeRequest() =
    StartDepositExchangeRequest.builder()
      .destinationAsset(TEST_ASSET)
      .sourceAsset("iso4217:USD")
      .quoteId(TEST_QUOTE_ID)
      .amount("100")
      .account(TEST_ACCOUNT)
      .fundingMethod("SWIFT")
      .build()

  private fun withdrawExchangeRequest() =
    StartWithdrawExchangeRequest.builder()
      .sourceAsset(TEST_ASSET)
      .destinationAsset("iso4217:USD")
      .quoteId(TEST_QUOTE_ID)
      .fundingMethod("bank_account")
      .amount("100")
      .build()

  @Test
  fun `test depositExchange checks the quote against the request's own token`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
      )
    } returns ownedQuoteAmounts(TEST_ASSET_SEP38_FORMAT)
    every { txnStore.save(any()) } returns null

    sep6Service.depositExchange(token, depositExchangeRequest())

    verify(exactly = 1) {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        refEq(token),
        any(),
        any(),
        "100",
        "SWIFT",
        null,
      )
    }
  }

  @Test
  fun `test withdrawExchange checks the quote against the request's own token`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
      )
    } returns ownedQuoteAmounts("iso4217:USD")
    every { txnStore.save(any()) } returns null

    sep6Service.withdrawExchange(token, withdrawExchangeRequest())

    verify(exactly = 1) {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        refEq(token),
        any(),
        any(),
        "100",
        null,
        "bank_account",
      )
    }
  }

  @Test
  fun `test depositExchange rejects a quote created by another identity and saves nothing`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
      )
    } throws BadRequestException("Quote not found")

    val ex =
      assertThrows<BadRequestException> {
        sep6Service.depositExchange(token, depositExchangeRequest())
      }

    assertEquals("Quote not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { exchangeAmountsCalculator.bindQuoteToTransaction(any(), any()) }
  }

  @Test
  fun `test withdrawExchange rejects a quote created by another identity and saves nothing`() {
    every {
      exchangeAmountsCalculator.calculateFromQuote(
        TEST_QUOTE_ID,
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
      )
    } throws BadRequestException("Quote not found")

    val ex =
      assertThrows<BadRequestException> {
        sep6Service.withdrawExchange(token, withdrawExchangeRequest())
      }

    assertEquals("Quote not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { exchangeAmountsCalculator.bindQuoteToTransaction(any(), any()) }
  }

  // --- ANCHOR-1646 (#4289438): each SEP-6 route hands the client account, unchanged, to the
  // validator's length bound and propagates its refusal

  private val overLongAccount
    get() = OVER_LONG_ACCOUNT

  private fun refuseOverLongAccount() {
    assertEquals(100_000, overLongAccount.length)
    every { requestValidator.validateDestinationAccount(token, overLongAccount) } throws
      SepValidationException("account is too long.")
  }

  @Test
  fun `test deposit passes an over-long account to the length bound`() {
    refuseOverLongAccount()
    val request =
      StartDepositRequest.builder()
        .assetCode(TEST_ASSET)
        .account(overLongAccount)
        .fundingMethod("bank_account")
        .build()

    val ex = assertThrows<SepValidationException> { sep6Service.deposit(token, request) }
    assertEquals("account is too long.", ex.message)
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, overLongAccount) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test depositExchange passes an over-long account to the length bound`() {
    refuseOverLongAccount()
    val request =
      StartDepositExchangeRequest.builder()
        .destinationAsset(TEST_ASSET)
        .sourceAsset("iso4217:USD")
        .amount("100")
        .account(overLongAccount)
        .fundingMethod("SWIFT")
        .build()

    val ex = assertThrows<SepValidationException> { sep6Service.depositExchange(token, request) }
    assertEquals("account is too long.", ex.message)
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, overLongAccount) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw passes an over-long account to the length bound`() {
    refuseOverLongAccount()
    val request =
      StartWithdrawRequest.builder()
        .assetCode(TEST_ASSET)
        .account(overLongAccount)
        .fundingMethod("bank_account")
        .build()

    val ex = assertThrows<SepValidationException> { sep6Service.withdraw(token, request) }
    assertEquals("account is too long.", ex.message)
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, overLongAccount) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdrawExchange passes an over-long account to the length bound`() {
    refuseOverLongAccount()
    val request =
      StartWithdrawExchangeRequest.builder()
        .sourceAsset(TEST_ASSET)
        .destinationAsset("iso4217:USD")
        .amount("100")
        .account(overLongAccount)
        .fundingMethod("bank_account")
        .build()

    val ex = assertThrows<SepValidationException> { sep6Service.withdrawExchange(token, request) }
    assertEquals("account is too long.", ex.message)
    verify(exactly = 1) { requestValidator.validateDestinationAccount(token, overLongAccount) }
    verify(exactly = 0) { txnStore.save(any()) }
  }
}
