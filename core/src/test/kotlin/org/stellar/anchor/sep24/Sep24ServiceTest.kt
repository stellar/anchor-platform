@file:Suppress("unused")

package org.stellar.anchor.sep24

import io.mockk.*
import io.mockk.impl.annotations.MockK
import java.lang.management.ManagementFactory
import java.net.URI
import java.nio.charset.Charset
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.stream.Stream
import org.apache.hc.core5.net.URLEncodedUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.MoreInfoUrlConstructor
import org.stellar.anchor.TestConstants.Companion.TEST_ACCOUNT
import org.stellar.anchor.TestConstants.Companion.TEST_AMOUNT
import org.stellar.anchor.TestConstants.Companion.TEST_ASSET
import org.stellar.anchor.TestConstants.Companion.TEST_ASSET_ISSUER_ACCOUNT_ID
import org.stellar.anchor.TestConstants.Companion.TEST_CLIENT_DOMAIN
import org.stellar.anchor.TestConstants.Companion.TEST_CLIENT_NAME
import org.stellar.anchor.TestConstants.Companion.TEST_HOME_DOMAIN
import org.stellar.anchor.TestConstants.Companion.TEST_MEMO
import org.stellar.anchor.TestConstants.Companion.TEST_OFFCHAIN_ASSET
import org.stellar.anchor.TestConstants.Companion.TEST_QUOTE_ID
import org.stellar.anchor.TestConstants.Companion.TEST_TRANSACTION_ID_0
import org.stellar.anchor.TestConstants.Companion.TEST_TRANSACTION_ID_1
import org.stellar.anchor.TestHelper
import org.stellar.anchor.api.asset.StellarAssetInfo
import org.stellar.anchor.api.exception.*
import org.stellar.anchor.api.sep.sep24.DepositTransactionResponse
import org.stellar.anchor.api.sep.sep24.GetTransactionRequest
import org.stellar.anchor.api.sep.sep24.GetTransactionsRequest
import org.stellar.anchor.api.shared.FeeDescription
import org.stellar.anchor.api.shared.FeeDetails
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.asset.DefaultAssetService
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.auth.JwtService.CLIENT_DOMAIN
import org.stellar.anchor.auth.Sep24InteractiveUrlJwt
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.client.*
import org.stellar.anchor.config.*
import org.stellar.anchor.event.EventService
import org.stellar.anchor.sep38.PojoSep38Quote
import org.stellar.anchor.sep38.Sep38QuoteStore
import org.stellar.anchor.setupMock
import org.stellar.anchor.util.ExchangeAmountsCalculator
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log
import org.stellar.anchor.util.MemoHelper.makeMemo
import org.stellar.anchor.util.SepLanguageHelper
import org.stellar.anchor.util.SepRequestValidator
import org.stellar.sdk.MemoHash
import org.stellar.sdk.MemoId
import org.stellar.sdk.MemoText

@ExtendWith(LockAndMockTest::class)
internal class Sep24ServiceTest {
  companion object {
    /**
     * The `claimable_balance_supported` values of the deposit tests and the flag each must give.
     */
    @JvmStatic
    fun claimableBalanceSupportedValues(): Stream<Arguments> =
      Stream.of(
        Arguments.of("true", true),
        Arguments.of("TRUE", true),
        Arguments.of("True", true),
        Arguments.of("tRuE", true),
        Arguments.of("false", false),
        Arguments.of("FALSE", false),
        Arguments.of("", false),
        Arguments.of("yes", false),
        Arguments.of("1", false),
        Arguments.of("0", false),
        Arguments.of(" true", false),
        Arguments.of("true ", false),
        Arguments.of("truee", false),
        Arguments.of("tru", false),
        Arguments.of("\u0130", false),
        Arguments.of("\u0131", false),
        Arguments.of("\u212A", false),
        Arguments.of("\u03A3", false),
        Arguments.of("\u00DF", false),
        Arguments.of("\u017F", false),
        Arguments.of("true\u0130", false),
        Arguments.of("TRUE\u0307", false),
        Arguments.of("\uFF34\uFF32\uFF35\uFF25", false),
      )

    const val TEST_SEP24_INTERACTIVE_URL = "https://test-anchor.stellar.org"
    const val TEST_SEP24_MORE_INFO_URL = "https://test-anchor.stellar.org/more_info_url"
    val TEST_STARTED_AT: Instant = Instant.now()
    val TEST_COMPLETED_AT: Instant = Instant.now().plusSeconds(100)
    val TEST_FEE_DETAILS = FeeDetails("1", null, listOf(FeeDescription("service_fee", "1")))
    val DEPOSIT_QUOTE_JSON =
      """
       {
        "id": "test-deposit-quote-id",
        "creatorAccountId": "$TEST_ACCOUNT",
        "creatorMemo": "$TEST_MEMO",
        "creatorMemoType": "id",
        "expires_at": "2021-04-30T07:42:23",
        "total_price": "5.42",
        "price": "5.00",
        "sell_asset": "iso4217:USD",
        "sell_amount": "542",
        "buy_asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
        "buy_amount": "100",
        "fee": {
          "total": "42.00",
          "asset": "iso4217:USD"
        },
        "creatorAccountId": "$TEST_ACCOUNT",
        "creatorMemo": "$TEST_MEMO",
        "creatorMemoType": "id"
      }
      """
        .trimIndent()
    val WITHDRAW_QUOTE_JSON =
      """
      {
        "id": "test-withdraw-quote-id",
        "creatorAccountId": "$TEST_ACCOUNT",
        "creatorMemo": "$TEST_MEMO",
        "creatorMemoType": "id",
        "expires_at": "2021-04-30T07:42:23",
        "total_price": "0.542",
        "price": "0.5",
        "sell_asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
        "sell_amount": "542",
        "buy_asset": "iso4217:USD",
        "buy_amount": "1000",
        "fee": {
          "total": "42",
          "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
        },
        "creatorAccountId": "$TEST_ACCOUNT",
        "creatorMemo": "$TEST_MEMO",
        "creatorMemoType": "id"
      }
    """
        .trimIndent()

    fun withdrawQuoteJson(id: String, sellAmount: String) =
      """
      {
        "id": "$id",
        "creatorAccountId": "$TEST_ACCOUNT",
        "creatorMemo": "$TEST_MEMO",
        "creatorMemoType": "id",
        "expires_at": "2099-04-30T07:42:23",
        "total_price": "0.542",
        "price": "0.5",
        "sell_asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
        "sell_amount": "$sellAmount",
        "buy_asset": "iso4217:USD",
        "buy_amount": "1000",
        "fee": {
          "total": "42",
          "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
        },
        "creatorAccountId": "$TEST_ACCOUNT",
        "creatorMemo": "$TEST_MEMO",
        "creatorMemoType": "id"
      }
      """
        .trimIndent()

    fun depositQuoteJson(id: String, buyAmount: String) =
      """
      {
        "id": "$id",
        "creatorAccountId": "$TEST_ACCOUNT",
        "creatorMemo": "$TEST_MEMO",
        "creatorMemoType": "id",
        "expires_at": "2099-04-30T07:42:23",
        "total_price": "5.42",
        "price": "5.00",
        "sell_asset": "iso4217:USD",
        "sell_amount": "542",
        "buy_asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
        "buy_amount": "$buyAmount",
        "fee": {
          "total": "42.00",
          "asset": "iso4217:USD"
        },
        "creatorAccountId": "$TEST_ACCOUNT",
        "creatorMemo": "$TEST_MEMO",
        "creatorMemoType": "id"
      }
      """
        .trimIndent()
  }

  @MockK(relaxed = true) lateinit var languageConfig: LanguageConfig
  @MockK(relaxed = true) lateinit var stellarNetworkConfig: StellarNetworkConfig
  @MockK(relaxed = true) lateinit var secretConfig: SecretConfig
  @MockK(relaxed = true) lateinit var sep24Config: Sep24Config
  @MockK(relaxed = true) lateinit var eventService: EventService
  @MockK(relaxed = true) lateinit var txnStore: Sep24TransactionStore
  @MockK(relaxed = true) lateinit var interactiveUrlConstructor: InteractiveUrlConstructor
  @MockK(relaxed = true) lateinit var moreInfoUrlConstructor: MoreInfoUrlConstructor
  @MockK(relaxed = true) lateinit var sep38QuoteStore: Sep38QuoteStore
  @MockK(relaxed = true) lateinit var clientService: ClientService

  private val assetService: AssetService = DefaultAssetService.fromJsonResource("test_assets.json")

  private lateinit var requestValidator: SepRequestValidator
  private lateinit var jwtService: JwtService
  private lateinit var sep24Service: Sep24Service
  private lateinit var testInteractiveUrlJwt: Sep24InteractiveUrlJwt
  private lateinit var depositQuote: PojoSep38Quote
  private lateinit var withdrawQuote: PojoSep38Quote
  private lateinit var calculator: ExchangeAmountsCalculator

  private val gson = GsonUtils.getInstance()

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    secretConfig.setupMock()
    every { txnStore.newInstance() } returns PojoSep24Transaction()

    requestValidator = spyk(SepRequestValidator(assetService, clientService))
    jwtService = spyk(JwtService(secretConfig))
    testInteractiveUrlJwt = createTestInteractiveJwt(null)
    val strToken = jwtService.encode(testInteractiveUrlJwt)
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    every { moreInfoUrlConstructor.construct(any(), any()) } returns
      "${TEST_SEP24_MORE_INFO_URL}?lang=en&token=$strToken"
    every { clientService.getClientConfigByDomain(any()) } returns
      NonCustodialClient.builder()
        .name("reference")
        .domains(setOf("wallet-server:8092"))
        .callbackUrls(
          ClientConfig.CallbackUrls.builder()
            .sep24("http://wallet-server:8092/callbacks/sep24")
            .build()
        )
        .build()
    every { clientService.getClientConfigBySigningKey(any()) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf("GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG"))
        .allowAnyDestination(false)
        .build()
    calculator = ExchangeAmountsCalculator(sep38QuoteStore, Clock.systemUTC())

    sep24Service =
      Sep24Service(
        languageConfig,
        stellarNetworkConfig,
        sep24Config,
        assetService,
        requestValidator,
        jwtService,
        txnStore,
        eventService,
        interactiveUrlConstructor,
        moreInfoUrlConstructor,
        calculator,
      )
    depositQuote = gson.fromJson(DEPOSIT_QUOTE_JSON, PojoSep38Quote::class.java)
    withdrawQuote = gson.fromJson(WITHDRAW_QUOTE_JSON, PojoSep38Quote::class.java)
  }

  @Test
  fun `test withdraw`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"

    val slotTxn = slot<Sep24Transaction>()

    every { txnStore.save(capture(slotTxn)) } returns null

    val response = sep24Service.withdraw(createTestWebAuthJwt(), createTestTransactionRequest())

    verify(exactly = 1) { txnStore.save(any()) }

    assertEquals(response.type, "interactive_customer_info_needed")
    assert(response.url.startsWith(TEST_SEP24_INTERACTIVE_URL))
    assertNotNull(response.id)

    assertEquals("incomplete", slotTxn.captured.status)
    assertEquals("withdrawal", slotTxn.captured.kind)
    assertEquals("USDC", slotTxn.captured.requestAssetCode)
    assertEquals(
      slotTxn.captured.requestAssetIssuer,
      "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
    )
    assertEquals(TEST_ACCOUNT, slotTxn.captured.fromAccount)
    assertEquals(TEST_CLIENT_DOMAIN, slotTxn.captured.clientDomain)
    assertEquals(TEST_CLIENT_NAME, slotTxn.captured.clientName)
    assertEquals(TEST_AMOUNT, slotTxn.captured.amountExpected)
    assertEquals(TEST_OFFCHAIN_ASSET, slotTxn.captured.amountOutAsset)
    assertNull(slotTxn.captured.amountInAsset)
    assertNull(slotTxn.captured.withdrawAnchorAccount)

    val params = URLEncodedUtils.parse(URI(response.url), Charset.forName("UTF-8"))
    val tokenStrings = params.filter { pair -> pair.name.equals("token") }
    assertEquals(1, tokenStrings.size)
    val tokenString = tokenStrings[0].value
    val decodedToken = jwtService.decode(tokenString, Sep24InteractiveUrlJwt::class.java)
    assertEquals(TEST_ACCOUNT, decodedToken.sub)
    assertEquals(TEST_CLIENT_DOMAIN, decodedToken.claims()[CLIENT_DOMAIN])
    decodedToken.claims["data"]
    assertEquals("GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO", decodedToken.sub)
    assertEquals("test.client.stellar.org", decodedToken.claims["client_domain"])
    assertEquals(
      "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
      decodedToken.claims["asset"],
    )
  }

  @Test
  fun `test withdraw with token memo`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(TEST_MEMO))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val response =
      sep24Service.withdraw(createTestWebAuthJwtWithMemo(), createTestTransactionRequest())
    val params = URLEncodedUtils.parse(URI(response.url), Charset.forName("UTF-8"))
    val tokenStrings = params.filter { pair -> pair.name.equals("token") }
    assertEquals(tokenStrings.size, 1)
    val tokenString = tokenStrings[0].value
    val decodedToken = jwtService.decode(tokenString, Sep24InteractiveUrlJwt::class.java)
    assertEquals("$TEST_ACCOUNT:$TEST_MEMO", decodedToken.sub)
    assertEquals(TEST_CLIENT_DOMAIN, decodedToken.claims()[CLIENT_DOMAIN])

    assertEquals("incomplete", slotTxn.captured.status)
    assertEquals("withdrawal", slotTxn.captured.kind)
    assertEquals("USDC", slotTxn.captured.requestAssetCode)
    assertEquals(
      slotTxn.captured.requestAssetIssuer,
      "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
    )
    assertEquals(TEST_ACCOUNT, slotTxn.captured.webAuthAccount)
    assertEquals(TEST_MEMO, slotTxn.captured.webAuthAccountMemo)
    assertEquals(TEST_ACCOUNT, slotTxn.captured.fromAccount)
    assertEquals(TEST_CLIENT_DOMAIN, slotTxn.captured.clientDomain)
    assertEquals(TEST_CLIENT_NAME, slotTxn.captured.clientName)
    assertNull(slotTxn.captured.withdrawAnchorAccount)
  }

  // ANCHOR-1395 (HackerOne #4107899): token.getAccountMemo() used to be logged raw, unredacted,
  // even though it is the per-user discriminator on a pooled custodial account -- the one value
  // shorter(token.getAccount()) on the same line was already protecting the account for.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test withdraw and deposit mask a short token memo in the log line`() {
    every { Log.shorter(any()) } answers { callOriginal() }
    every { Log.infoF(any(), *anyVararg()) } just Runs

    every { txnStore.save(any()) } returns null
    sep24Service.withdraw(createTestWebAuthJwtWithMemo(), createTestTransactionRequest())
    sep24Service.deposit(createTestWebAuthJwtWithMemo(), createTestTransactionRequest())

    val shortenedAccount = Log.shorter(TEST_ACCOUNT)
    verify { Log.infoF("Sep24.withdraw. account={}, memo={}", shortenedAccount, "***") }
    verify { Log.infoF("Sep24.deposit. account={}, memo={}", shortenedAccount, "***") }
  }

  @Test
  fun `test withdraw ignores the client memo and stores none`() {
    // A valid memo of each type the request accepts: none of them reaches the stored row.
    val memos =
      listOf(
        "77713371337" to "id",
        "client memo" to "text",
        "MTIzZTQ1NjctZTg5Yi0xMmQzLWE0NTYtNDI2NjE0MTc=" to "hash",
      )
    for ((memo, memoType) in memos) {
      val slotTxn = slot<Sep24Transaction>()
      every { txnStore.save(capture(slotTxn)) } returns null
      val request = createTestTransactionRequest()
      request["memo"] = memo
      request["memo_type"] = memoType

      sep24Service.withdraw(createTestWebAuthJwt(), request)

      assertNull(slotTxn.captured.memo, "memo of type $memoType")
      assertNull(slotTxn.captured.memoType, "memo_type of type $memoType")
      val response = Sep24Helper.fromWithdrawTxn(slotTxn.captured, moreInfoUrlConstructor, "en")
      assertNull(response.withdrawMemo, "withdraw_memo of type $memoType")
      assertNull(response.withdrawMemoType, "withdraw_memo_type of type $memoType")
    }
    verify(exactly = memos.size) { txnStore.save(any()) }
  }

  @Test
  fun `test deposit still stores the client memo as the deposit memo`() {
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    val request = createTestTransactionRequest()
    request["memo"] = "77713371337"
    request["memo_type"] = "id"

    sep24Service.deposit(createTestWebAuthJwt(), request)

    assertEquals("77713371337", slotTxn.captured.memo)
    assertEquals("id", slotTxn.captured.memoType)
    val response = Sep24Helper.fromDepositTxn(slotTxn.captured, moreInfoUrlConstructor, "en")
    val deposit = response as DepositTransactionResponse
    assertEquals("77713371337", deposit.depositMemo)
    assertEquals("id", deposit.depositMemoType)
  }

  @Test
  fun `test withdraw still rejects an invalid memo with 400`() {
    val missingType = createTestTransactionRequest()
    missingType["memo"] = "77713371337"
    val missingTypeEx =
      assertThrows<SepValidationException> {
        sep24Service.withdraw(createTestWebAuthJwt(), missingType)
      }
    assertEquals("memo_type is required if memo is specified", missingTypeEx.message)

    val notANumber = createTestTransactionRequest()
    notANumber["memo"] = "not-a-number"
    notANumber["memo_type"] = "id"
    val notANumberEx =
      assertThrows<SepValidationException> {
        sep24Service.withdraw(createTestWebAuthJwt(), notANumber)
      }
    assertEquals("Invalid memo not-a-number of type: MEMO_ID", notANumberEx.message)

    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw rejects a 1MB memo id before parsing it`() {
    val request = createTestTransactionRequest()
    request["memo"] = "9".repeat(1_000_000)
    request["memo_type"] = "id"

    assertTimeoutPreemptively(Duration.ofSeconds(1)) {
      assertThrows<SepValidationException> {
        sep24Service.withdraw(createTestWebAuthJwt(), request)
      }
    }

    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw with quote_id`() {
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { sep38QuoteStore.findByQuoteId(any()) } returns withdrawQuote
    every { sep38QuoteStore.bindToTransaction(any(), any()) } returns true
    sep24Service.withdraw(
      createTestWebAuthJwtWithMemo(),
      createTestTransactionRequest(withdrawQuote.id),
    )
    assertEquals(withdrawQuote.id, slotTxn.captured.quoteId)
    assertEquals(withdrawQuote.buyAsset, slotTxn.captured.amountOutAsset)
  }

  private fun withdrawAmountError(amount: String): String? =
    assertThrows<SepValidationException> {
        val request = createTestTransactionRequest()
        request["amount"] = amount
        sep24Service.withdraw(createTestWebAuthJwt(), request)
      }
      .message

  private fun depositAmountError(amount: String): String? =
    assertThrows<SepValidationException> {
        val request = createTestTransactionRequest()
        request["amount"] = amount
        sep24Service.deposit(createTestWebAuthJwt(), request)
      }
      .message

  // The asset's limits are min 1 and max 10000, so each of these is also outside a limit: the
  // expected message proves the amount validator runs before the limits are compared.
  @ParameterizedTest
  @CsvSource(
    value =
      [
        "abc, amount is invalid",
        "1e20000000, amount is invalid",
        "100000000000000000000, amount is invalid",
        "-5, amount should be non-negative",
      ]
  )
  fun `test withdraw and deposit reject an invalid amount before comparing the limits`(
    amount: String,
    expected: String,
  ) {
    assertEquals(expected, withdrawAmountError(amount))
    assertEquals(expected, depositAmountError(amount))
  }

  // The test assets all have min 1 and max 10000. Clearing them shows the amount validation does
  // not depend on a limit being configured.
  private fun clearSep24Limits() {
    val asset = assetService.getAsset(TEST_ASSET, TEST_ASSET_ISSUER_ACCOUNT_ID) as StellarAssetInfo
    listOf(asset.sep24.deposit, asset.sep24.withdraw).forEach {
      it.minAmount = null
      it.maxAmount = null
    }
  }

  @Test
  fun `test withdraw and deposit reject a negative amount even when the asset has no limits`() {
    clearSep24Limits()
    assertEquals("amount should be non-negative", withdrawAmountError("-5"))
    assertEquals("amount should be non-negative", depositAmountError("-5"))
    assertEquals("amount is invalid", withdrawAmountError("1e20000000"))
    assertEquals("amount is invalid", depositAmountError("1e20000000"))
  }

  @Test
  fun `test withdraw and deposit accept an empty amount as an absent one`() {
    clearSep24Limits()
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val withdrawRequest = createTestTransactionRequest()
    withdrawRequest["amount"] = ""
    sep24Service.withdraw(createTestWebAuthJwt(), withdrawRequest)
    assertEquals("", slotTxn.captured.amountExpected)

    val depositRequest = createTestTransactionRequest()
    depositRequest["amount"] = ""
    sep24Service.deposit(createTestWebAuthJwt(), depositRequest)
    assertEquals("", slotTxn.captured.amountExpected)
    verify(exactly = 2) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw and deposit reject an amount longer than 64 characters`() {
    // 65 characters that parse to 1, which is inside the limits: only the length rejects it
    val padded = "0".repeat(64) + "1"
    assertEquals(65, padded.length)
    assertEquals("amount is invalid", withdrawAmountError(padded))
    assertEquals("amount is invalid", depositAmountError(padded))
  }

  @Test
  fun `test withdraw and deposit still compare a valid amount with the limits`() {
    assertEquals("amount is less than asset's minimum limit: 0", withdrawAmountError("0"))
    assertEquals("amount is less than asset's minimum limit: 0", depositAmountError("0"))
    assertEquals("amount exceeds asset's maximum limit: 10001", withdrawAmountError("10001"))
    assertEquals("amount exceeds asset's maximum limit: 10001", depositAmountError("10001"))
  }

  @Test
  fun `test withdraw rejects a quote_id owned by the same account with a different memo`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns withdrawQuote
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.withdraw(
          createTestWebAuthJwt(),
          createTestTransactionRequest(withdrawQuote.id)
        )
      }
    assertEquals("Quote not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test deposit rejects a quote_id owned by the same account with a different memo`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns depositQuote
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.deposit(createTestWebAuthJwt(), createTestTransactionRequest(depositQuote.id))
      }
    assertEquals("Quote not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw rejects a quote_id owned by a different account`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns withdrawQuote
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.withdraw(
          createTestWebAuthJwtDifferentAccount(),
          createTestTransactionRequest(withdrawQuote.id, TestHelper.TEST_ACCOUNT)
        )
      }
    assertEquals("Quote not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test deposit rejects a quote_id owned by a different account`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns depositQuote
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.deposit(
          createTestWebAuthJwtDifferentAccount(),
          createTestTransactionRequest(depositQuote.id, TestHelper.TEST_ACCOUNT)
        )
      }
    assertEquals("Quote not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw with quote_id and no amount succeeds when quote is within limits`() {
    val quote =
      gson.fromJson(
        withdrawQuoteJson("in-bounds-withdraw-quote", "542"),
        PojoSep38Quote::class.java
      )
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { sep38QuoteStore.findByQuoteId(any()) } returns quote
    every { sep38QuoteStore.bindToTransaction(any(), any()) } returns true

    val request = createTestTransactionRequest(quote.id)
    request.remove("amount")
    sep24Service.withdraw(createTestWebAuthJwtWithMemo(), request)

    assertEquals(quote.id, slotTxn.captured.quoteId)
    assertEquals(quote.sellAmount, slotTxn.captured.amountIn)
  }

  @Test
  fun `test withdraw with quote_id and no amount rejects quote above max_amount`() {
    val quote =
      gson.fromJson(
        withdrawQuoteJson("above-max-withdraw-quote", "10001"),
        PojoSep38Quote::class.java
      )
    every { sep38QuoteStore.findByQuoteId(any()) } returns quote

    val request = createTestTransactionRequest(quote.id)
    request.remove("amount")
    val ex =
      assertThrows<SepValidationException> {
        sep24Service.withdraw(createTestWebAuthJwtWithMemo(), request)
      }
    assertEquals("amount exceeds asset's maximum limit: 10001", ex.message)
  }

  @Test
  fun `test withdraw with quote_id and no amount rejects quote below min_amount`() {
    val quote =
      gson.fromJson(
        withdrawQuoteJson("below-min-withdraw-quote", "0.5"),
        PojoSep38Quote::class.java
      )
    every { sep38QuoteStore.findByQuoteId(any()) } returns quote

    val request = createTestTransactionRequest(quote.id)
    request.remove("amount")
    val ex =
      assertThrows<SepValidationException> {
        sep24Service.withdraw(createTestWebAuthJwtWithMemo(), request)
      }
    assertEquals("amount is less than asset's minimum limit: 0.5", ex.message)
  }

  @Test
  fun `test withdraw with user_action_required_by`() {
    val slotTxn = slot<Sep24Transaction>()
    val deadline = 100L
    every { txnStore.save(capture(slotTxn)) } returns null
    every { sep24Config.initialUserDeadlineSeconds } returns deadline
    sep24Service.withdraw(createTestWebAuthJwtWithMemo(), createTestTransactionRequest())
    val dbDeadline = slotTxn.captured.userActionRequiredBy.epochSecond
    val expectedDeadline = Instant.now().plusSeconds(deadline).epochSecond
    assertTrue(dbDeadline >= expectedDeadline - 2, "Expected $expectedDeadline got $dbDeadline}")
    assertTrue(dbDeadline <= expectedDeadline, "Expected $expectedDeadline got $dbDeadline}")
  }

  @Test
  fun `test withdrawal with no token and no request failure`() {
    assertThrows<SepValidationException> {
      sep24Service.withdraw(null, createTestTransactionRequest())
    }

    assertThrows<SepValidationException> { sep24Service.withdraw(createTestWebAuthJwt(), null) }
  }

  @Test
  fun `test withdraw with bad requests`() {
    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request.remove("asset_code")
      sep24Service.withdraw(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["account"] = "G1234"
      sep24Service.withdraw(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["asset_code"] = "USDC_NA"
      sep24Service.withdraw(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["amount"] = "0"
      sep24Service.withdraw(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["amount"] = "10001"
      sep24Service.withdraw(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["account"] = "G1234"
      val token = createTestWebAuthJwt()
      token.sub = "G1234"
      sep24Service.withdraw(token, request)
    }

    assertThrows<BadRequestException> {
      val request = createTestTransactionRequest("bad-quote-id")
      val token = createTestWebAuthJwt()
      every { sep38QuoteStore.findByQuoteId(any()) } returns null
      sep24Service.withdraw(token, request)
    }
  }

  @Test
  fun `test withdraw to unknown account`() {
    val request = createTestTransactionRequest()
    val unknownAccount = "GC6TP2RCW665CBOTMR5Q2JXNRK77FWV2FCTHNQXS3FNDMWZCGJBJ4QCY"
    request["account"] = unknownAccount

    val ex =
      assertThrows<SepValidationException> {
        sep24Service.withdraw(createTestWebAuthJwt(), request)
      }
    assertEquals(Sep24Service.ERR_TOKEN_ACCOUNT_MISMATCH, ex.message)
  }

  @Test
  fun `test withdraw to whitelisted account`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val whitelistedAccount = "GC6TP2RCW665CBOTMR5Q2JXNRK77FWV2FCTHNQXS3FNDMWZCGJBJ4QCY"
    every { clientService.getClientConfigBySigningKey(any()) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf("GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG"))
        .allowAnyDestination(false)
        .destinationAccounts(setOf(whitelistedAccount))
        .build()
    val request = createTestTransactionRequest()
    request["account"] = whitelistedAccount

    val response = sep24Service.withdraw(createTestWebAuthJwt(), request)

    verify(exactly = 1) { txnStore.save(any()) }

    assertEquals(response.type, "interactive_customer_info_needed")
    assertTrue(response.url.startsWith(TEST_SEP24_INTERACTIVE_URL))
    assertEquals(response.id, slotTxn.captured.transactionId)

    assertEquals("incomplete", slotTxn.captured.status)
    assertEquals("withdrawal", slotTxn.captured.kind)
    assertEquals(whitelistedAccount, slotTxn.captured.fromAccount)
  }

  @Test
  fun `test withdraw from non-whitelisted account is rejected`() {
    val nonWhitelistedAccount = "GC6TP2RCW665CBOTMR5Q2JXNRK77FWV2FCTHNQXS3FNDMWZCGJBJ4QCY"
    every { clientService.getClientConfigBySigningKey(any()) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf("GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG"))
        .allowAnyDestination(false)
        .destinationAccounts(setOf("GAXLBAY4YSF6RRZTMV2CKS4NDVCMAYVKQGV3GNPUR2WWQVEFF6UYS4XZ"))
        .build()
    val request = createTestTransactionRequest()
    request["account"] = nonWhitelistedAccount

    val ex =
      assertThrows<SepValidationException> {
        sep24Service.withdraw(createTestWebAuthJwt(), request)
      }
    assertEquals("Provided 'account' is not allowed", ex.message)
  }

  @Test
  fun `test withdraw allows any destination when client config permits it`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val anyAccount = "GC6TP2RCW665CBOTMR5Q2JXNRK77FWV2FCTHNQXS3FNDMWZCGJBJ4QCY"
    every { clientService.getClientConfigBySigningKey(any()) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf("GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG"))
        .allowAnyDestination(true)
        .build()
    val request = createTestTransactionRequest()
    request["account"] = anyAccount

    sep24Service.withdraw(createTestWebAuthJwt(), request)

    verify(exactly = 1) { txnStore.save(any()) }
    assertEquals(anyAccount, slotTxn.captured.fromAccount)
  }

  @ParameterizedTest
  @ValueSource(strings = ["true", "false"])
  fun `test deposit`(claimableBalanceSupported: String) {
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"

    val slotTxn = slot<Sep24Transaction>()

    every { txnStore.save(capture(slotTxn)) } returns null

    val request = createTestTransactionRequest()
    request["claimable_balance_supported"] = claimableBalanceSupported
    val response = sep24Service.deposit(createTestWebAuthJwt(), request)

    verify(exactly = 1) { txnStore.save(any()) }

    assertEquals(response.type, "interactive_customer_info_needed")
    assertTrue(response.url.startsWith(TEST_SEP24_INTERACTIVE_URL))
    assertEquals(response.id, slotTxn.captured.transactionId)

    assertEquals("incomplete", slotTxn.captured.status)
    assertEquals("deposit", slotTxn.captured.kind)
    assertEquals(TEST_ASSET, slotTxn.captured.requestAssetCode)
    assertEquals(TEST_ASSET_ISSUER_ACCOUNT_ID, slotTxn.captured.requestAssetIssuer)
    assertEquals(TEST_ACCOUNT, slotTxn.captured.toAccount)
    assertEquals(TEST_CLIENT_DOMAIN, slotTxn.captured.clientDomain)
    assertEquals(TEST_CLIENT_NAME, slotTxn.captured.clientName)
    assertEquals(TEST_AMOUNT, slotTxn.captured.amountExpected)
    assertEquals(TEST_OFFCHAIN_ASSET, slotTxn.captured.amountInAsset)
    assertNull(slotTxn.captured.amountOutAsset)
  }

  @ParameterizedTest
  @MethodSource("claimableBalanceSupportedValues")
  fun `test deposit reads claimable_balance_supported`(value: String, expected: Boolean) {
    // The reference is the expression the service used before the case conversion was removed.
    assertEquals(expected, java.lang.Boolean.parseBoolean(value.lowercase(Locale.ROOT)))

    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val request = createTestTransactionRequest()
    request["claimable_balance_supported"] = value
    sep24Service.deposit(createTestWebAuthJwt(), request)

    verify(exactly = 1) { txnStore.save(any()) }
    assertEquals(expected, slotTxn.captured.claimableBalanceSupported)
  }

  @Test
  fun `test deposit claimable_balance_supported table is not empty`() {
    assertTrue(claimableBalanceSupportedValues().count() >= 20)
  }

  @Test
  fun `test deposit without claimable_balance_supported saves the flag as false`() {
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val request = createTestTransactionRequest()
    request.remove("claimable_balance_supported")
    sep24Service.deposit(createTestWebAuthJwt(), request)

    verify(exactly = 1) { txnStore.save(any()) }
    assertEquals(false, slotTxn.captured.claimableBalanceSupported)
  }

  private val threadMx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  /**
   * A deposit request with no `asset_code`: it ends at `missing 'asset_code'` right after the flag
   * is read.
   */
  private fun depositWithoutAssetCode(claimableBalanceSupported: String): SepValidationException {
    val request = createTestTransactionRequest()
    request.remove("asset_code")
    request["claimable_balance_supported"] = claimableBalanceSupported
    return assertThrows<SepValidationException> {
      sep24Service.deposit(createTestWebAuthJwt(), request)
    }
  }

  @Test
  fun `test deposit does not spend CPU on a long claimable_balance_supported of sigmas`() {
    org.junit.jupiter.api.Assumptions.assumeTrue(threadMx.isCurrentThreadCpuTimeSupported)
    val value = "\u03A3".repeat(40_000)
    assertEquals(40_000, value.length)
    depositWithoutAssetCode("true") // warm-up: class loading and the first call of every path

    val before = threadMx.currentThreadCpuTime
    val ex = depositWithoutAssetCode(value)
    val cpuMs = (threadMx.currentThreadCpuTime - before) / 1_000_000

    assertEquals("missing 'asset_code'", ex.message)
    assertTrue(cpuMs < 1_000, "40,000 sigmas cost $cpuMs ms of CPU (12,000 ms before the fix)")
  }

  @Test
  fun `test deposit does not allocate for a long claimable_balance_supported of dotted capital i`() {
    org.junit.jupiter.api.Assumptions.assumeTrue(
      threadMx.isThreadAllocatedMemorySupported && threadMx.isThreadAllocatedMemoryEnabled
    )
    val value = "\u0130".repeat(100_000)
    assertEquals(100_000, value.length)
    depositWithoutAssetCode("true") // warm-up

    val threadId = Thread.currentThread().id
    val before = threadMx.getThreadAllocatedBytes(threadId)
    val ex = depositWithoutAssetCode(value)
    val allocated = threadMx.getThreadAllocatedBytes(threadId) - before

    assertEquals("missing 'asset_code'", ex.message)
    assertTrue(
      allocated < 1024 * 1024,
      "100,000 dotted capital I allocated ${allocated / (1024 * 1024)} MiB (28,616 MiB before the fix)",
    )
  }

  @Test
  fun `test deposit with a true followed by a long tail saves the flag as false`() {
    val value = "true" + "\u0130".repeat(200_000)
    assertEquals(200_004, value.length)
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val request = createTestTransactionRequest()
    request["claimable_balance_supported"] = value
    sep24Service.deposit(createTestWebAuthJwt(), request)

    verify(exactly = 1) { txnStore.save(any()) }
    assertEquals(false, slotTxn.captured.claimableBalanceSupported)
  }

  @Test
  fun `test deposit with a long claimable_balance_supported and a valid request saves the flag as false`() {
    val value = "\u03A3".repeat(40_000)
    assertEquals(40_000, value.length)
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val request = createTestTransactionRequest()
    request["claimable_balance_supported"] = value
    val response = sep24Service.deposit(createTestWebAuthJwt(), request)

    verify(exactly = 1) { txnStore.save(any()) }
    assertEquals("interactive_customer_info_needed", response.type)
    assertEquals(false, slotTxn.captured.claimableBalanceSupported)
  }

  @Test
  fun `test deposit with token memo`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(TEST_MEMO))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val response =
      sep24Service.deposit(createTestWebAuthJwtWithMemo(), createTestTransactionRequest())
    val params = URLEncodedUtils.parse(URI(response.url), Charset.forName("UTF-8"))
    val tokenStrings = params.filter { pair -> pair.name.equals("token") }
    assertEquals(tokenStrings.size, 1)
    val tokenString = tokenStrings[0].value
    val decodedToken = jwtService.decode(tokenString, Sep24InteractiveUrlJwt::class.java)
    assertEquals("$TEST_ACCOUNT:$TEST_MEMO", decodedToken.sub)
    assertEquals(TEST_CLIENT_DOMAIN, decodedToken.claims[CLIENT_DOMAIN])

    assertEquals("incomplete", slotTxn.captured.status)
    assertEquals("deposit", slotTxn.captured.kind)
    assertEquals("USDC", slotTxn.captured.requestAssetCode)
    assertEquals(
      slotTxn.captured.requestAssetIssuer,
      "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
    )
    assertEquals(TEST_ACCOUNT, slotTxn.captured.webAuthAccount)
    assertEquals(TEST_MEMO, slotTxn.captured.webAuthAccountMemo)
    assertEquals(TEST_ACCOUNT, slotTxn.captured.toAccount)
    assertEquals(TEST_CLIENT_DOMAIN, slotTxn.captured.clientDomain)
    assertEquals(TEST_CLIENT_NAME, slotTxn.captured.clientName)
  }

  @Test
  fun `test deposit with quote_id`() {
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { sep38QuoteStore.findByQuoteId(any()) } returns depositQuote
    every { sep38QuoteStore.bindToTransaction(any(), any()) } returns true
    sep24Service.deposit(
      createTestWebAuthJwtWithMemo(),
      createTestTransactionRequest(depositQuote.id),
    )
    assertEquals(depositQuote.id, slotTxn.captured.quoteId)
    assertEquals(depositQuote.sellAsset, slotTxn.captured.amountInAsset)
  }

  @Test
  fun `test deposit with quote_id and no amount succeeds when quote is within limits`() {
    val quote =
      gson.fromJson(depositQuoteJson("in-bounds-deposit-quote", "100"), PojoSep38Quote::class.java)
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null
    every { sep38QuoteStore.findByQuoteId(any()) } returns quote
    every { sep38QuoteStore.bindToTransaction(any(), any()) } returns true

    val request = createTestTransactionRequest(quote.id)
    request.remove("amount")
    sep24Service.deposit(createTestWebAuthJwtWithMemo(), request)

    assertEquals(quote.id, slotTxn.captured.quoteId)
    assertEquals(quote.buyAmount, slotTxn.captured.amountOut)
  }

  @Test
  fun `test deposit with quote_id and no amount rejects quote above max_amount`() {
    val quote =
      gson.fromJson(
        depositQuoteJson("above-max-deposit-quote", "10001"),
        PojoSep38Quote::class.java
      )
    every { sep38QuoteStore.findByQuoteId(any()) } returns quote

    val request = createTestTransactionRequest(quote.id)
    request.remove("amount")
    val ex =
      assertThrows<SepValidationException> {
        sep24Service.deposit(createTestWebAuthJwtWithMemo(), request)
      }
    assertEquals("amount exceeds asset's maximum limit: 10001", ex.message)
  }

  @Test
  fun `test deposit with quote_id and no amount rejects quote below min_amount`() {
    val quote =
      gson.fromJson(depositQuoteJson("below-min-deposit-quote", "0.5"), PojoSep38Quote::class.java)
    every { sep38QuoteStore.findByQuoteId(any()) } returns quote

    val request = createTestTransactionRequest(quote.id)
    request.remove("amount")
    val ex =
      assertThrows<SepValidationException> {
        sep24Service.deposit(createTestWebAuthJwtWithMemo(), request)
      }
    assertEquals("amount is less than asset's minimum limit: 0.5", ex.message)
  }

  @Test
  fun `test deposit with user_action_required_by`() {
    val slotTxn = slot<Sep24Transaction>()
    val deadline = 100L
    every { txnStore.save(capture(slotTxn)) } returns null
    every { sep24Config.initialUserDeadlineSeconds } returns deadline
    sep24Service.deposit(createTestWebAuthJwtWithMemo(), createTestTransactionRequest())
    val dbDeadline = slotTxn.captured.userActionRequiredBy.epochSecond
    val expectedDeadline = Instant.now().plusSeconds(deadline).epochSecond
    assertTrue(dbDeadline >= expectedDeadline - 2, "Expected $expectedDeadline got $dbDeadline}")
    assertTrue(dbDeadline <= expectedDeadline, "Expected $expectedDeadline got $dbDeadline}")
  }

  @Test
  fun `test deposit with no token and no request`() {
    assertThrows<SepValidationException> {
      sep24Service.deposit(null, createTestTransactionRequest())
    }

    assertThrows<SepValidationException> { sep24Service.deposit(createTestWebAuthJwt(), null) }
  }

  @Test
  fun `test deposit to unknown account`() {
    val request = createTestTransactionRequest()
    val unknownAccount = "GC6TP2RCW665CBOTMR5Q2JXNRK77FWV2FCTHNQXS3FNDMWZCGJBJ4QCY"
    request["account"] = unknownAccount

    val ex =
      assertThrows<SepValidationException> { sep24Service.deposit(createTestWebAuthJwt(), request) }
    assertEquals(Sep24Service.ERR_TOKEN_ACCOUNT_MISMATCH, ex.message)
  }

  @Test
  fun `test deposit to whitelisted account`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val whitelistedAccount = "GC6TP2RCW665CBOTMR5Q2JXNRK77FWV2FCTHNQXS3FNDMWZCGJBJ4QCY"
    every { clientService.getClientConfigBySigningKey(any()) } returns
      CustodialClient.builder()
        .name("referenceCustodial")
        .signingKeys(setOf("GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG"))
        .allowAnyDestination(false)
        .destinationAccounts(setOf(whitelistedAccount))
        .build()
    val request = createTestTransactionRequest()
    request["account"] = whitelistedAccount

    val response = sep24Service.deposit(createTestWebAuthJwt(), request)

    verify(exactly = 1) { txnStore.save(any()) }

    assertEquals(response.type, "interactive_customer_info_needed")
    assertTrue(response.url.startsWith(TEST_SEP24_INTERACTIVE_URL))
    assertEquals(response.id, slotTxn.captured.transactionId)

    assertEquals("incomplete", slotTxn.captured.status)
    assertEquals("deposit", slotTxn.captured.kind)
    assertEquals(TEST_ASSET, slotTxn.captured.requestAssetCode)
    assertEquals(TEST_ASSET_ISSUER_ACCOUNT_ID, slotTxn.captured.requestAssetIssuer)
    assertEquals(whitelistedAccount, slotTxn.captured.toAccount)
    assertEquals(TEST_CLIENT_DOMAIN, slotTxn.captured.clientDomain)
    assertEquals(TEST_CLIENT_NAME, slotTxn.captured.clientName)
  }

  @Test
  fun `test deposit rejects an unknown asset_code as unsupported`() {
    val request = createTestTransactionRequest()
    request["asset_code"] = "USDC_NA"

    val ex =
      assertThrows<SepValidationException> { sep24Service.deposit(createTestWebAuthJwt(), request) }

    assertEquals("invalid operation for asset USDC_NA", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test deposit rejects a non-Stellar asset_code`() {
    val request = createTestTransactionRequest()
    request["asset_code"] = "USD"
    request["asset_issuer"] = ""

    val ex =
      assertThrows<SepValidationException> { sep24Service.deposit(createTestWebAuthJwt(), request) }

    assertEquals("The asset_code (USD) of the deposit request must be a stellar asset.", ex.message)
  }

  @Test
  fun `test deposit with bad requests`() {
    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request.remove("asset_code")
      sep24Service.deposit(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["account"] = "G1234"
      sep24Service.deposit(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["asset_code"] = "USDC_NA"
      sep24Service.deposit(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["asset_code"] = "USD"
      request["asset_issuer"] = ""
      sep24Service.deposit(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["asset_code"] = "USD"
      request["asset_issuer"] = ""
      sep24Service.deposit(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["amount"] = "0"
      sep24Service.deposit(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["amount"] = "10001"
      sep24Service.deposit(createTestWebAuthJwt(), request)
    }

    assertThrows<SepValidationException> {
      val request = createTestTransactionRequest()
      request["account"] = "G1234"
      val token = createTestWebAuthJwt()
      token.sub = "G1234"
      sep24Service.deposit(token, request)
    }

    assertThrows<BadRequestException> {
      val request = createTestTransactionRequest("bad-quote-id")
      val token = createTestWebAuthJwt()
      every { sep38QuoteStore.findByQuoteId(any()) } returns null
      sep24Service.deposit(token, request)
    }
  }

  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdrawal"])
  fun `test find transactions`(kind: String) {
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any(), any(), any()) } returns
      createTestTransactions(kind)
    val gtr =
      GetTransactionsRequest.of(TEST_ASSET, kind, 10, "2021-12-20T19:30:58+00:00", "1", "en-US")
    val response = sep24Service.findTransactions(createTestWebAuthJwt(), gtr)

    assertEquals(response.transactions.size, 2)
    assertEquals(response.transactions[0].id, TEST_TRANSACTION_ID_0)
    assertEquals(response.transactions[0].status, "incomplete")
    assertEquals(response.transactions[0].kind, kind)
    assertEquals(response.transactions[0].startedAt, TEST_STARTED_AT)
    assertEquals(response.transactions[0].completedAt, TEST_COMPLETED_AT)
    assertEquals(response.transactions[0].quoteId, TEST_QUOTE_ID)
    assertEquals(response.transactions[0].feeDetails, TEST_FEE_DETAILS)

    assertEquals(response.transactions[1].id, TEST_TRANSACTION_ID_1)
    assertEquals(response.transactions[1].status, "completed")
    assertEquals(response.transactions[1].kind, kind)
    assertEquals(response.transactions[1].startedAt, TEST_STARTED_AT)
    assertEquals(response.transactions[1].completedAt, TEST_COMPLETED_AT)
    assertEquals(response.transactions[1].quoteId, TEST_QUOTE_ID)
    assertEquals(response.transactions[0].feeDetails, TEST_FEE_DETAILS)
  }

  @ParameterizedTest
  @ValueSource(
    strings =
      ["stellar:native", "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"]
  )
  fun `test find transactions with different asset code types`(assetCode: String) {
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any(), any(), any()) } returns
      createTestTransactions("deposit")
    val gtr =
      GetTransactionsRequest.of(assetCode, "deposit", 10, "2021-12-20T19:30:58+00:00", "1", "en-US")
    val response = sep24Service.findTransactions(createTestWebAuthJwt(), gtr)

    assertEquals(response.transactions.size, 2)
  }

  // The value of the HackerOne report 4259531: 946,446 characters.
  private fun reporterLang(): String {
    val lang = "a-".repeat(473_223)
    assertEquals(946_446, lang.length)
    return lang
  }

  // Runs the block with the real language helper, a language list set and the helper's calls
  // recorded by mockk (an unstubbed call runs the original).
  private fun <T> withRealLanguageHelper(
    languages: List<String> = listOf("en", "en-US"),
    block: () -> T,
  ): T {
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

  // LANGB-09
  @ParameterizedTest
  @ValueSource(ints = [0, 1, 3])
  fun `test find transactions validates the language once per request`(rows: Int) {
    val txns = (createTestTransactions("deposit") + createTestTransactions("deposit")).take(rows)
    assertEquals(rows, txns.size)
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any(), any(), any()) } returns txns
    // not a configured language, so the helper's input matters: the request's value is not null
    val gtr = GetTransactionsRequest.of(TEST_ASSET, "deposit", 10, null, null, "fr-BE")

    withRealLanguageHelper {
      val response = sep24Service.findTransactions(createTestWebAuthJwt(), gtr)

      assertEquals(rows, response.transactions.size)
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), any()) }
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), "fr-BE") }
    }
  }

  // LANGB-10
  @Test
  fun `test find transactions builds every row with the fallback language for the reporter value`() {
    val txns = (createTestTransactions("deposit") + createTestTransactions("deposit")).take(3)
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any(), any(), any()) } returns txns
    val lang = reporterLang()
    val gtr = GetTransactionsRequest.of(TEST_ASSET, "deposit", 1000, null, null, lang)

    withRealLanguageHelper {
      val response = sep24Service.findTransactions(createTestWebAuthJwt(), gtr)

      assertEquals(3, response.transactions.size)
      verify(exactly = 3) { moreInfoUrlConstructor.construct(any(), "en-US") }
      verify(exactly = 0) { moreInfoUrlConstructor.construct(any(), neq("en-US")) }
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), any()) }
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), eq(lang)) }
    }
  }

  // LANGB-13
  @Test
  fun `test deposit validates the reporter language once and resolves it to the fallback`() {
    val results = mutableListOf<String>()
    val lang = reporterLang()
    val request = createTestTransactionRequest()
    request["lang"] = lang

    withRealLanguageHelper {
      every { SepLanguageHelper.validateLanguage(any(), any()) } answers
        {
          callOriginal().also { results.add(it) }
        }

      val response = sep24Service.deposit(createTestWebAuthJwt(), request)

      assertEquals("interactive_customer_info_needed", response.type)
      assertNotNull(response.id)
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), any()) }
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), eq(lang)) }
    }
    assertEquals(listOf("en-US"), results)
  }

  // Runs deposit or withdraw with the real language helper and returns a COPY of the request map
  // as the interactive URL constructor received it (the token copies the request's lang).
  private fun requestSeenByInteractiveUrlConstructor(
    route: String,
    languages: List<String>,
    request: MutableMap<String, String>,
  ): Map<String, String> {
    var seen: Map<String, String>? = null
    // the tests loop over several requests: count only the calls of this one
    clearMocks(interactiveUrlConstructor)
    every { txnStore.save(any()) } returns null
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } answers
      {
        seen = HashMap(secondArg<Map<String, String>>())
        "${TEST_SEP24_INTERACTIVE_URL}?token=t"
      }

    withRealLanguageHelper(languages) {
      if (route == "deposit") sep24Service.deposit(createTestWebAuthJwt(), request)
      else sep24Service.withdraw(createTestWebAuthJwt(), request)
      verify(exactly = 1) { SepLanguageHelper.validateLanguage(any(), any()) }
    }
    verify(exactly = 1) { interactiveUrlConstructor.construct(any(), any(), any(), any()) }
    return seen!!
  }

  private val languageConfigs = listOf(listOf("en", "en-US"), emptyList<String>())

  // LANGB-18, LANGB-19
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdraw"])
  fun `test deposit and withdraw hand the interactive url constructor en-US for a lang over 64 characters`(
    route: String
  ) {
    val overLimit = "fr-" + "a".repeat(62)
    assertEquals(65, overLimit.length)
    var checked = 0
    for (languages in languageConfigs) {
      for (lang in listOf(reporterLang(), overLimit)) {
        val request = createTestTransactionRequest()
        request["lang"] = lang

        val seen = requestSeenByInteractiveUrlConstructor(route, languages, request)

        assertEquals("en-US", seen["lang"], "route=$route languages=$languages")
        checked++
      }
    }
    assertEquals(4, checked)
  }

  // LANGB-20, LANGB-21
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdraw"])
  fun `test deposit and withdraw hand the interactive url constructor the lang as typed up to 64 characters`(
    route: String
  ) {
    val atLimit = "fr-" + "a".repeat(61)
    assertEquals(64, atLimit.length)
    var checked = 0
    for (languages in languageConfigs) {
      for (lang in listOf("fr-BE", "EN", atLimit)) {
        val request = createTestTransactionRequest()
        request["lang"] = lang

        val seen = requestSeenByInteractiveUrlConstructor(route, languages, request)

        assertEquals(lang, seen["lang"], "route=$route languages=$languages")
        checked++
      }
    }
    assertEquals(6, checked)
  }

  // LANGB-22, LANGB-23
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdraw"])
  fun `test deposit and withdraw add no lang to the request handed to the interactive url constructor`(
    route: String
  ) {
    var checked = 0
    for (languages in languageConfigs) {
      val request = createTestTransactionRequest()
      request.remove("lang")

      val seen = requestSeenByInteractiveUrlConstructor(route, languages, request)

      assertFalse(seen.containsKey("lang"), "route=$route languages=$languages")
      assertTrue(seen.isNotEmpty())
      checked++
    }
    assertEquals(2, checked)
  }

  @ParameterizedTest
  @CsvSource(
    "USDC,USDC,",
    "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP,USDC,GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
    "stellar:native,native,",
  )
  fun `test find transactions hands the store the parsed asset code and issuer`(
    requested: String,
    expectedCode: String,
    expectedIssuer: String?,
  ) {
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any(), any(), any()) } returns
      emptyList()
    val gtr = GetTransactionsRequest.of(requested, "deposit", 10, null, null, "en-US")

    sep24Service.findTransactions(createTestWebAuthJwt(), gtr)

    verify(exactly = 1) {
      txnStore.findTransactions(TEST_ACCOUNT, any(), expectedCode, expectedIssuer, any())
    }
  }

  @Test
  fun `test find transactions rejects a null request`() {
    val ex =
      assertThrows<SepValidationException> {
        sep24Service.findTransactions(createTestWebAuthJwt(), null)
      }

    assertEquals("missing request object", ex.message)
  }

  // ANCHOR-1612 (HackerOne #4261200): findTransactions split the whole asset_code at every colon
  // before checking its length or looking the asset up.
  private fun reporterAssetCode(): String {
    val value = "stellar:" + "a:".repeat(470_000)
    assertEquals(940_008, value.length)
    return value
  }

  /** A `stellar:`-prefixed value of exactly [length] characters whose colon-split has 4+ parts. */
  private fun stellarValueOfLength(length: Int): String {
    val value = ("stellar:" + "a:".repeat(length)).substring(0, length)
    assertEquals(length, value.length)
    return value
  }

  private fun serviceWithSpiedAssets(): Pair<Sep24Service, AssetService> {
    val spiedAssets = spyk(assetService)
    val service =
      Sep24Service(
        languageConfig,
        stellarNetworkConfig,
        sep24Config,
        spiedAssets,
        requestValidator,
        jwtService,
        txnStore,
        eventService,
        interactiveUrlConstructor,
        moreInfoUrlConstructor,
        calculator,
      )
    return Pair(service, spiedAssets)
  }

  private fun allocatedBytes(block: () -> Unit): Long {
    val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    Assumptions.assumeTrue(
      bean.isThreadAllocatedMemorySupported && bean.isThreadAllocatedMemoryEnabled
    )
    val threadId = Thread.currentThread().id
    val before = bean.getThreadAllocatedBytes(threadId)
    block()
    return bean.getThreadAllocatedBytes(threadId) - before
  }

  private fun flattenLogArgs(args: List<Any?>): List<Any?> =
    args.flatMap { if (it is Array<*>) it.toList() else listOf(it) }

  // Expected results hard-coded from the code on d7b1e98dd (run on the unchanged code first).
  @ParameterizedTest
  @CsvSource(
    value =
      [
        "USDC,USDC,",
        "stellar:native,native,",
        "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP,USDC,GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
        "stellar:USDC:,USDC,",
        "stellar:USDC::,USDC,",
        "stellar:,REJECTED,",
        "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP:x,REJECTED,",
        "x:stellar:USDC,REJECTED,",
        "'',REJECTED,",
        "BAD_ASSET_CODE,REJECTED,",
      ]
  )
  fun `test find transactions resolves asset codes of up to 200 characters as before`(
    requested: String,
    expectedCode: String,
    expectedIssuer: String?,
  ) {
    every { txnStore.findTransactions(TEST_ACCOUNT, any(), any(), any(), any()) } returns
      emptyList()
    val gtr = GetTransactionsRequest.of(requested, "deposit", 10, null, null, "en-US")

    if (expectedCode == "REJECTED") {
      val ex =
        assertThrows<SepValidationException> {
          sep24Service.findTransactions(createTestWebAuthJwt(), gtr)
        }
      assertEquals("asset code not supported", ex.message)
      verify(exactly = 0) { txnStore.findTransactions(any(), any(), any(), any(), any()) }
    } else {
      sep24Service.findTransactions(createTestWebAuthJwt(), gtr)
      verify(exactly = 1) {
        txnStore.findTransactions(TEST_ACCOUNT, any(), expectedCode, expectedIssuer, any())
      }
    }
  }

  @Test
  fun `test find transactions allocates little for the reporter's asset_code`() {
    val gtr = GetTransactionsRequest.of(reporterAssetCode(), "deposit", 10, null, null, "en-US")
    // warm up the class loading and the logger with a short value
    assertThrows<SepValidationException> {
      sep24Service.findTransactions(
        createTestWebAuthJwt(),
        GetTransactionsRequest.of("BAD", "deposit", 10, null, null, "en-US"),
      )
    }

    val allocated = allocatedBytes {
      assertThrows<SepValidationException> {
        sep24Service.findTransactions(createTestWebAuthJwt(), gtr)
      }
    }

    assertTrue(allocated < 1024 * 1024, "allocated $allocated bytes for one request")
  }

  @ParameterizedTest
  @ValueSource(ints = [201, 940_008])
  fun `test find transactions refuses an over-long asset_code before the lookup`(length: Int) {
    val (service, spiedAssets) = serviceWithSpiedAssets()
    val value = if (length == 940_008) reporterAssetCode() else stellarValueOfLength(length)
    val gtr = GetTransactionsRequest.of(value, "deposit", 10, null, null, "en-US")

    val ex =
      assertThrows<SepValidationException> { service.findTransactions(createTestWebAuthJwt(), gtr) }

    assertEquals("asset code not supported", ex.message)
    verify(exactly = 0) { spiedAssets.getAsset(any(), any()) }
    verify(exactly = 0) { txnStore.findTransactions(any(), any(), any(), any(), any()) }
  }

  @Test
  fun `test find transactions refuses a null asset_code`() {
    val (service, spiedAssets) = serviceWithSpiedAssets()
    val gtr = GetTransactionsRequest.of(null, "deposit", 10, null, null, "en-US")

    val ex =
      assertThrows<SepValidationException> { service.findTransactions(createTestWebAuthJwt(), gtr) }

    assertEquals("asset code not supported", ex.message)
    verify(exactly = 0) { spiedAssets.getAsset(any(), any()) }
  }

  @Test
  fun `test find transactions looks up an asset_code of exactly 200 characters`() {
    val (service, spiedAssets) = serviceWithSpiedAssets()
    val gtr =
      GetTransactionsRequest.of(stellarValueOfLength(200), "deposit", 10, null, null, "en-US")

    val ex =
      assertThrows<SepValidationException> { service.findTransactions(createTestWebAuthJwt(), gtr) }

    assertEquals("asset code not supported", ex.message)
    verify(exactly = 1) { spiedAssets.getAsset(any(), any()) }
  }

  @ParameterizedTest
  @ValueSource(ints = [201, 940_008])
  @LockAndMockStatic([Log::class])
  fun `test find transactions logs the length of an over-long asset_code and none of its value`(
    length: Int
  ) {
    val logged = mutableListOf<Any?>()
    every { Log.shorter(any()) } answers { callOriginal() }
    every { Log.info(any<String>()) } answers
      {
        logged.addAll(flattenLogArgs(args))
        Unit
      }
    every { Log.infoF(any(), *anyVararg()) } answers
      {
        logged.addAll(flattenLogArgs(args))
        Unit
      }
    val value = if (length == 940_008) reporterAssetCode() else stellarValueOfLength(length)
    val gtr = GetTransactionsRequest.of(value, "deposit", 10, null, null, "en-US")

    assertThrows<SepValidationException> {
      sep24Service.findTransactions(createTestWebAuthJwt(), gtr)
    }

    assertTrue(logged.isNotEmpty())
    assertTrue(logged.any { it is String && it.contains("not supported") && it.contains("length") })
    assertTrue(logged.contains(length), "the logged arguments carry the length $length")
    assertTrue(logged.none { it is String && it.length > 200 }, "a logged value is over 200 chars")
    assertTrue(
      logged.none { it is String && it.contains(value.take(20)) },
      "a logged value carries a part of the asset_code",
    )
  }

  private fun callRoute(
    service: Sep24Service,
    route: String,
    request: MutableMap<String, String>,
  ): Any =
    if (route == "withdraw") service.withdraw(createTestWebAuthJwt(), request)
    else service.deposit(createTestWebAuthJwt(), request)

  private fun requestWithAsset(assetCode: String?, assetIssuer: String?) =
    createTestTransactionRequest().also {
      if (assetCode != null) it["asset_code"] = assetCode
      if (assetIssuer != null) it["asset_issuer"] = assetIssuer
    }

  private fun overLongAssetRequest(input: String): MutableMap<String, String> =
    when (input) {
      "code-201" -> requestWithAsset("a".repeat(201), null)
      "code-reporter" -> requestWithAsset(reporterAssetCode(), null)
      "issuer-201" -> requestWithAsset(null, "a".repeat(201))
      else -> throw IllegalArgumentException(input)
    }

  @ParameterizedTest
  @CsvSource(
    "withdraw,code-201",
    "withdraw,code-reporter",
    "withdraw,issuer-201",
    "deposit,code-201",
    "deposit,code-reporter",
    "deposit,issuer-201",
  )
  fun `test deposit and withdraw refuse an over-long asset before the lookup and the save`(
    route: String,
    input: String,
  ) {
    val (service, spiedAssets) = serviceWithSpiedAssets()

    val ex =
      assertThrows<SepValidationException> {
        callRoute(service, route, overLongAssetRequest(input))
      }

    assertEquals("invalid operation for asset", ex.message)
    verify(exactly = 0) { spiedAssets.getAsset(any(), any()) }
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @ParameterizedTest
  @CsvSource(
    "withdraw,code-201",
    "withdraw,code-reporter",
    "withdraw,issuer-201",
    "deposit,code-201",
    "deposit,code-reporter",
    "deposit,issuer-201",
  )
  @LockAndMockStatic([Log::class])
  fun `test deposit and withdraw copy no part of an over-long asset into a log line`(
    route: String,
    input: String,
  ) {
    val logged = mutableListOf<Any?>()
    every { Log.shorter(any()) } answers { callOriginal() }
    every { Log.info(any<String>()) } answers
      {
        logged.addAll(flattenLogArgs(args))
        Unit
      }
    every { Log.infoF(any(), *anyVararg()) } answers
      {
        logged.addAll(flattenLogArgs(args))
        Unit
      }
    every { Log.debugF(any(), *anyVararg()) } answers
      {
        logged.addAll(flattenLogArgs(args))
        Unit
      }

    val request = overLongAssetRequest(input)
    val overLong =
      if (input.startsWith("code")) request["asset_code"]!! else request["asset_issuer"]!!
    val ex = assertThrows<SepValidationException> { callRoute(sep24Service, route, request) }

    assertTrue(logged.isNotEmpty())
    assertTrue(logged.none { it is String && it.length > 200 }, "a logged value is over 200 chars")
    assertTrue(
      logged.none { it is String && it.contains(overLong.take(20)) },
      "a logged value carries a part of the asset",
    )
    assertTrue(ex.message!!.length < 200)
    assertFalse(ex.message!!.contains(overLong.take(20)))
  }

  @ParameterizedTest
  @CsvSource("withdraw,code-200", "withdraw,issuer-200", "deposit,code-200", "deposit,issuer-200")
  fun `test deposit and withdraw look up an asset parameter of exactly 200 characters`(
    route: String,
    input: String,
  ) {
    val (service, spiedAssets) = serviceWithSpiedAssets()
    val bound = "a".repeat(200)
    assertEquals(200, bound.length)
    val request =
      if (input == "code-200") requestWithAsset(bound, null) else requestWithAsset(null, bound)
    val expectedMessage =
      if (input == "code-200") "invalid operation for asset $bound"
      else "invalid operation for asset $TEST_ASSET"

    val ex = assertThrows<SepValidationException> { callRoute(service, route, request) }

    assertEquals(expectedMessage, ex.message)
    verify(exactly = 1) { spiedAssets.getAsset(any(), any()) }
  }

  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdrawal"])
  fun `test find transactions with validation error`(kind: String) {
    assertThrows<SepNotAuthorizedException> {
      val gtr =
        GetTransactionsRequest.of(TEST_ASSET, kind, 10, "2021-12-20T19:30:58+00:00", "1", "en-US")
      sep24Service.findTransactions(null, gtr)
    }

    assertThrows<SepValidationException> {
      val gtr =
        GetTransactionsRequest.of(
          "BAD_ASSET_CODE",
          kind,
          10,
          "2021-12-20T19:30:58+00:00",
          "1",
          "en-US",
        )
      sep24Service.findTransactions(createTestWebAuthJwt(), gtr)
    }
  }

  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdrawal"])
  fun `test find one transaction`(kind: String) {
    val testTxn = createTestTransaction(kind)
    every { txnStore.findByTransactionId(any()) } returns testTxn

    var gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
    val response = sep24Service.findTransaction(createTestWebAuthJwt(), gtr)

    assertEquals(testTxn.transactionId, response.transaction.id)
    assertEquals("incomplete", response.transaction.status)
    assertEquals(testTxn.kind, response.transaction.kind)
    assertEquals(testTxn.amountIn, response.transaction.amountIn)
    assertEquals(testTxn.amountInAsset, response.transaction.amountInAsset)
    assertEquals(testTxn.amountOut, response.transaction.amountOut)
    assertEquals(testTxn.amountOutAsset, response.transaction.amountOutAsset)
    assertEquals(testTxn.fromAccount, response.transaction.from)
    assertEquals(testTxn.toAccount, response.transaction.to)
    assertEquals(testTxn.feeDetails, response.transaction.feeDetails)
    assertEquals(testTxn.startedAt, response.transaction.startedAt)
    assertEquals(testTxn.completedAt, response.transaction.completedAt)

    verify(exactly = 1) { txnStore.findByTransactionId(TEST_TRANSACTION_ID_0) }

    // test with stellar transaction_id
    every { txnStore.findByStellarTransactionId(any()) } returns createTestTransaction("deposit")
    gtr = GetTransactionRequest(null, TEST_TRANSACTION_ID_0, null, "en-US")
    sep24Service.findTransaction(createTestWebAuthJwt(), gtr)

    verify(exactly = 1) { txnStore.findByStellarTransactionId(TEST_TRANSACTION_ID_0) }

    // test with external transaction_id
    every { txnStore.findByExternalTransactionId(any()) } returns createTestTransaction("deposit")
    gtr = GetTransactionRequest(null, null, TEST_TRANSACTION_ID_0, "en-US")
    sep24Service.findTransaction(createTestWebAuthJwt(), gtr)

    verify(exactly = 1) { txnStore.findByExternalTransactionId(TEST_TRANSACTION_ID_0) }
  }

  // ANCHOR-1395 (HackerOne #4107899): external_transaction_id is a caller-assigned reference
  // (routinely short, e.g. a wire/invoice reference), not an account -- it is logged directly,
  // like the platform's own `id`, rather than through shorter(), which cannot meaningfully redact
  // a value this short without masking it entirely.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test find transaction logs a short external_transaction_id in full, not masked`() {
    every { Log.infoF(any(), *anyVararg()) } just Runs

    val shortExternalId = "INV-42"
    every { txnStore.findByExternalTransactionId(any()) } returns createTestTransaction("deposit")
    val gtr = GetTransactionRequest(null, null, shortExternalId, "en-US")

    sep24Service.findTransaction(createTestWebAuthJwt(), gtr)

    verify { Log.infoF("externalTransactionId={}", shortExternalId) }
  }

  @Test
  fun `test find transaction with different account memo`() {
    val testTxn = createTestTransaction("deposit")
    testTxn.webAuthAccountMemo = "other-memo"
    every { txnStore.findByTransactionId(any()) } returns testTxn

    val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
    val ex =
      assertThrows<SepNotFoundException> {
        sep24Service.findTransaction(createTestWebAuthJwtWithMemo(), gtr)
      }
    assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test find transaction with token without memo and transaction with memo`() {
    val testTxn = createTestTransaction("deposit")
    testTxn.webAuthAccountMemo = TEST_MEMO
    every { txnStore.findByTransactionId(any()) } returns testTxn

    val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
    val ex =
      assertThrows<SepNotFoundException> {
        sep24Service.findTransaction(createTestWebAuthJwt(), gtr)
      }
    assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test find transaction with token with memo and transaction without memo`() {
    val testTxn = createTestTransaction("deposit")
    testTxn.webAuthAccountMemo = null
    every { txnStore.findByTransactionId(any()) } returns testTxn

    val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
    val ex =
      assertThrows<SepNotFoundException> {
        sep24Service.findTransaction(createTestWebAuthJwtWithMemo(), gtr)
      }
    assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test find transaction with matching account memo`() {
    val testTxn = createTestTransaction("deposit")
    testTxn.webAuthAccountMemo = TEST_MEMO
    every { txnStore.findByTransactionId(any()) } returns testTxn

    val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
    val response = sep24Service.findTransaction(createTestWebAuthJwtWithMemo(), gtr)

    assertEquals(testTxn.transactionId, response.transaction.id)
  }

  @Test
  fun `test find transaction with null web auth account`() {
    val testTxn = createTestTransaction("deposit")
    testTxn.webAuthAccount = null
    every { txnStore.findByTransactionId(any()) } returns testTxn

    val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
    val ex =
      assertThrows<SepNotFoundException> {
        sep24Service.findTransaction(createTestWebAuthJwt(), gtr)
      }
    assertEquals("transaction not found", ex.message)
  }

  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdrawal"])
  fun `test find transaction validation error`(kind: String) {
    assertThrows<SepNotAuthorizedException> {
      val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
      sep24Service.findTransaction(null, gtr)
    }

    assertThrows<SepValidationException> {
      sep24Service.findTransaction(createTestWebAuthJwt(), null)
    }

    assertThrows<SepValidationException> {
      val gtr = GetTransactionRequest(null, null, null, "en-US")
      sep24Service.findTransaction(createTestWebAuthJwt(), gtr)
    }

    every { txnStore.findByTransactionId(any()) } returns null
    val notFound =
      assertThrows<SepNotFoundException> {
        val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
        sep24Service.findTransaction(createTestWebAuthJwt(), gtr)
      }
    assertEquals("transaction not found", notFound.message)

    val badTxn = createTestTransaction(kind)
    badTxn.kind = "na"
    every { txnStore.findByTransactionId(any()) } returns badTxn

    assertThrows<SepException> {
      val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
      sep24Service.findTransaction(createTestWebAuthJwt(), gtr)
    }
  }

  @Test
  fun `test GET info`() {
    val response = sep24Service.info

    assertEquals(3, response.deposit.size)
    assertEquals(2, response.withdraw.size)
    assertNotNull(response.deposit["USDC"])
    assertNotNull(response.withdraw["USDC"])
    assertFalse(response.fee.enabled)
    assertFalse(response.features.accountCreation)
    assertFalse(response.features.claimableBalances)
  }

  @Test
  fun `test make memo`() {
    var memo = makeMemo("this_is_a_test_memo", "text")
    assertTrue(memo is MemoText)
    memo = makeMemo("1234", "id")
    assertTrue(memo is MemoId)
    memo = makeMemo("YzVlMzg5ZDMtZGQ4My00NDlmLThhMDctYTUwM2MwM2U=", "hash")
    assertTrue(memo is MemoHash)
  }

  @Test
  fun `test lang`() {
    val slotTxn = slot<Sep24Transaction>()

    every { txnStore.save(capture(slotTxn)) } returns null

    val request = createTestTransactionRequest()
    request["lang"] = "en"
    val response = sep24Service.withdraw(createTestWebAuthJwt(), request)
    assertTrue(response.url.indexOf("lang=en") != -1)
  }

  @Test
  fun `test withdraw with muxed token stores muxed address as webAuthAccount`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val muxedJwt =
      TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L, TEST_HOME_DOMAIN, TEST_CLIENT_DOMAIN)
    sep24Service.withdraw(muxedJwt, createTestTransactionRequest())

    assertEquals(muxedJwt.muxedAccount, slotTxn.captured.webAuthAccount)
    assertNotEquals(TEST_ACCOUNT, slotTxn.captured.webAuthAccount)
    assertNull(slotTxn.captured.webAuthAccountMemo)
  }

  @Test
  fun `test deposit with muxed token stores muxed address as webAuthAccount`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    val slotTxn = slot<Sep24Transaction>()
    every { txnStore.save(capture(slotTxn)) } returns null

    val muxedJwt =
      TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L, TEST_HOME_DOMAIN, TEST_CLIENT_DOMAIN)
    sep24Service.deposit(muxedJwt, createTestTransactionRequest())

    assertEquals(muxedJwt.muxedAccount, slotTxn.captured.webAuthAccount)
    assertNotEquals(TEST_ACCOUNT, slotTxn.captured.webAuthAccount)
    assertNull(slotTxn.captured.webAuthAccountMemo)
  }

  @Test
  fun `test find transaction rejects different muxed sub-id on same underlying account`() {
    val muxedAJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    val muxedBJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 22L)

    val testTxn = createTestTransaction("deposit")
    testTxn.webAuthAccount = muxedAJwt.muxedAccount
    every { txnStore.findByTransactionId(any()) } returns testTxn

    val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
    // muxed-A can read its own
    assertEquals(
      testTxn.transactionId,
      sep24Service.findTransaction(muxedAJwt, gtr).transaction.id,
    )
    // muxed-B (same underlying G) cannot
    val ex = assertThrows<SepNotFoundException> { sep24Service.findTransaction(muxedBJwt, gtr) }
    assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test find transaction allows muxed user to read own legacy G-stored row by ID`() {
    // Backwards-compat path for transactions created before muxed-aware storage:
    // webAuthAccount was stored as the underlying G-account. A muxed token reading
    // such a legacy row by ID is admitted via the G-fallback branch.
    val muxedJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)

    val legacyTxn = createTestTransaction("deposit")
    legacyTxn.webAuthAccount = TEST_ACCOUNT // legacy: G-stored, no muxed info
    legacyTxn.webAuthAccountMemo = null
    every { txnStore.findByTransactionId(any()) } returns legacyTxn

    val gtr = GetTransactionRequest(TEST_TRANSACTION_ID_0, null, null, "en-US")
    assertEquals(
      legacyTxn.transactionId,
      sep24Service.findTransaction(muxedJwt, gtr).transaction.id,
    )
  }

  @Test
  fun `test find transactions only returns rows for own muxed sub-id`() {
    val muxedAJwt = TestHelper.createMuxedWebAuthJwt(TEST_ACCOUNT, 11L)
    every { txnStore.findTransactions(muxedAJwt.muxedAccount, null, any(), any(), any()) } returns
      createTestTransactions("deposit")
    every { txnStore.findTransactions(TEST_ACCOUNT, null, any(), any(), any()) } returns emptyList()

    val request = GetTransactionsRequest()
    request.assetCode = TEST_ASSET
    val response = sep24Service.findTransactions(muxedAJwt, request)

    assertEquals(2, response.transactions.size)
    verify(exactly = 1) {
      txnStore.findTransactions(muxedAJwt.muxedAccount, null, any(), any(), any())
    }
    verify(exactly = 0) { txnStore.findTransactions(TEST_ACCOUNT, null, any(), any(), any()) }
  }

  private fun createTestWebAuthJwt(): WebAuthJwt {
    return TestHelper.createWebAuthJwt(TEST_ACCOUNT, null, TEST_HOME_DOMAIN, TEST_CLIENT_DOMAIN)
      .apply { clientName = TEST_CLIENT_NAME }
  }

  private fun createTestWebAuthJwtWithMemo(): WebAuthJwt {
    return TestHelper.createWebAuthJwt(
        TEST_ACCOUNT,
        TEST_MEMO,
        TEST_HOME_DOMAIN,
        TEST_CLIENT_DOMAIN,
      )
      .apply { clientName = TEST_CLIENT_NAME }
  }

  private fun createTestWebAuthJwtWithoutClientDomain(): WebAuthJwt {
    return TestHelper.createWebAuthJwt(TEST_ACCOUNT, null, TEST_HOME_DOMAIN).apply {
      clientDomain = null
      clientName = TEST_CLIENT_NAME
    }
  }

  @Test
  fun `test deposit drops a body client_domain when the token has none`() {
    every { txnStore.save(any()) } returns null
    val requestSlot = slot<Map<String, String>>()
    every { interactiveUrlConstructor.construct(any(), capture(requestSlot), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en"
    val request = createTestTransactionRequest()
    request["client_domain"] = "lobstr.co"

    sep24Service.deposit(createTestWebAuthJwtWithoutClientDomain(), request)

    assertFalse(requestSlot.captured.containsKey("client_domain"))
  }

  @Test
  fun `test withdraw drops a body client_domain when the token has none`() {
    every { txnStore.save(any()) } returns null
    val requestSlot = slot<Map<String, String>>()
    every { interactiveUrlConstructor.construct(any(), capture(requestSlot), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en"
    val request = createTestTransactionRequest()
    request["client_domain"] = "lobstr.co"

    sep24Service.withdraw(createTestWebAuthJwtWithoutClientDomain(), request)

    assertFalse(requestSlot.captured.containsKey("client_domain"))
  }

  @Test
  fun `test deposit uses the token client_domain over a body client_domain`() {
    every { txnStore.save(any()) } returns null
    val requestSlot = slot<Map<String, String>>()
    every { interactiveUrlConstructor.construct(any(), capture(requestSlot), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en"
    val request = createTestTransactionRequest()
    request["client_domain"] = "lobstr.co"

    sep24Service.deposit(createTestWebAuthJwt(), request)

    assertEquals(TEST_CLIENT_DOMAIN, requestSlot.captured["client_domain"])
  }

  @Test
  fun `test withdraw uses the token client_domain over a body client_domain`() {
    every { txnStore.save(any()) } returns null
    val requestSlot = slot<Map<String, String>>()
    every { interactiveUrlConstructor.construct(any(), capture(requestSlot), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en"
    val request = createTestTransactionRequest()
    request["client_domain"] = "lobstr.co"

    sep24Service.withdraw(createTestWebAuthJwt(), request)

    assertEquals(TEST_CLIENT_DOMAIN, requestSlot.captured["client_domain"])
  }

  private fun createTestWebAuthJwtDifferentAccount(): WebAuthJwt {
    return TestHelper.createWebAuthJwt(
        TestHelper.TEST_ACCOUNT,
        TEST_MEMO,
        TEST_HOME_DOMAIN,
        TEST_CLIENT_DOMAIN,
      )
      .apply { clientName = TEST_CLIENT_NAME }
  }

  @Test
  fun `test withdraw rejects already-bound quote`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns
      withdrawQuote.apply { transactionId = "already-used-txn" }
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.withdraw(
          createTestWebAuthJwtWithMemo(),
          createTestTransactionRequest(withdrawQuote.id)
        )
      }
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test withdraw bind failure rejects second use`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns
      withdrawQuote.apply { transactionId = null }
    every { txnStore.save(any()) } returns null
    every { sep38QuoteStore.bindToTransaction(any(), any()) } returns false
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.withdraw(
          createTestWebAuthJwtWithMemo(),
          createTestTransactionRequest(withdrawQuote.id)
        )
      }
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test deposit rejects already-bound quote`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns
      depositQuote.apply { transactionId = "already-used-txn" }
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.deposit(
          createTestWebAuthJwtWithMemo(),
          createTestTransactionRequest(depositQuote.id)
        )
      }
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test deposit bind failure rejects second use`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns
      depositQuote.apply { transactionId = null }
    every { txnStore.save(any()) } returns null
    every { sep38QuoteStore.bindToTransaction(any(), any()) } returns false
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.deposit(
          createTestWebAuthJwtWithMemo(),
          createTestTransactionRequest(depositQuote.id)
        )
      }
    assert(ex.message!!.contains("has already been used"))
  }

  private fun createTestInteractiveJwt(accountMemo: String?): Sep24InteractiveUrlJwt {
    val jwt =
      Sep24InteractiveUrlJwt(
        if (accountMemo == null) TEST_ACCOUNT else "$TEST_ACCOUNT:$accountMemo",
        TEST_TRANSACTION_ID_0,
        Instant.now().epochSecond + 1000,
        TEST_CLIENT_DOMAIN,
        TEST_CLIENT_NAME,
        TEST_HOME_DOMAIN,
      )
    jwt.claim("asset", "stellar:${TEST_ASSET}:${TEST_ASSET_ISSUER_ACCOUNT_ID}")
    return jwt
  }

  // --- quote ownership: the request's own token must be the quote's creator (SEP38OW) ---

  /** A request for the other identity's own account, so it reaches the quote check. */
  private fun otherIdentityRequest(quoteId: String) =
    createTestTransactionRequest(quoteId).apply { this["account"] = TestHelper.TEST_ACCOUNT }

  private fun otherIdentityJwt(): WebAuthJwt =
    TestHelper.createWebAuthJwt(
        TestHelper.TEST_ACCOUNT,
        null,
        TEST_HOME_DOMAIN,
        TEST_CLIENT_DOMAIN,
      )
      .apply { clientName = TEST_CLIENT_NAME }

  @Test
  fun `test withdraw rejects a quote created by another identity and saves nothing`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns withdrawQuote
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.withdraw(otherIdentityJwt(), otherIdentityRequest(withdrawQuote.id))
      }
    assertEquals("Quote not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { sep38QuoteStore.bindToTransaction(any(), any()) }
  }

  @Test
  fun `test deposit rejects a quote created by another identity and saves nothing`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns depositQuote
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.deposit(otherIdentityJwt(), otherIdentityRequest(depositQuote.id))
      }
    assertEquals("Quote not found", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { sep38QuoteStore.bindToTransaction(any(), any()) }
  }

  @Test
  fun `test deposit rejects the same account under another memo`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns depositQuote
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.deposit(createTestWebAuthJwt(), createTestTransactionRequest(depositQuote.id))
      }
    assertEquals("Quote not found", ex.message)
  }

  @Test
  fun `test deposit with an expired quote of its own is rejected with the expiry message`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns
      depositQuote.apply { expiresAt = Instant.parse("2020-01-01T00:00:00Z") }
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.deposit(
          createTestWebAuthJwtWithMemo(),
          createTestTransactionRequest(depositQuote.id),
        )
      }
    assertEquals(
      "quote(id=test-deposit-quote-id) has expired at 2020-01-01T00:00:00Z",
      ex.message,
    )
  }

  @Test
  fun `test withdraw with an expired quote of its own is rejected with the expiry message`() {
    every { sep38QuoteStore.findByQuoteId(any()) } returns
      withdrawQuote.apply { expiresAt = Instant.parse("2020-01-01T00:00:00Z") }
    val ex =
      assertThrows<BadRequestException> {
        sep24Service.withdraw(
          createTestWebAuthJwtWithMemo(),
          createTestTransactionRequest(withdrawQuote.id),
        )
      }
    assertEquals(
      "quote(id=test-withdraw-quote-id) has expired at 2020-01-01T00:00:00Z",
      ex.message,
    )
  }

  // --- ANCHOR-1646 (#4289438): the request map (JSON or multipart body) reaches the account bound

  @Test
  fun `test deposit refuses an account longer than a muxed address`() {
    val account = "M" + "A".repeat(99_999)
    assertEquals(100_000, account.length)
    val ex =
      assertThrows<SepValidationException> {
        sep24Service.deposit(
          createTestWebAuthJwt(),
          createTestTransactionRequest(account = account)
        )
      }
    assertEquals("account is too long.", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test withdraw refuses an account longer than a muxed address`() {
    val account = "M" + "A".repeat(99_999)
    assertEquals(100_000, account.length)
    val ex =
      assertThrows<SepValidationException> {
        sep24Service.withdraw(
          createTestWebAuthJwt(),
          createTestTransactionRequest(account = account)
        )
      }
    assertEquals("account is too long.", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test deposit and withdraw accept a muxed account of exactly 69 characters`() {
    val strToken = jwtService.encode(createTestInteractiveJwt(null))
    every { interactiveUrlConstructor.construct(any(), any(), any(), any()) } returns
      "${TEST_SEP24_INTERACTIVE_URL}?lang=en&token=$strToken"
    every { txnStore.save(any()) } returns null
    val muxed =
      org.stellar.sdk.MuxedAccount(TEST_ACCOUNT, java.math.BigInteger.valueOf(42L)).address
    assertEquals(69, muxed.length)

    sep24Service.deposit(createTestWebAuthJwt(), createTestTransactionRequest(account = muxed))
    sep24Service.withdraw(createTestWebAuthJwt(), createTestTransactionRequest(account = muxed))

    verify(exactly = 2) { txnStore.save(any()) }
  }
}
