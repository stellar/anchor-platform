@file:Suppress("unused")

package org.stellar.anchor.sep31

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.*
import io.mockk.impl.annotations.MockK
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.skyscreamer.jsonassert.JSONAssert
import org.slf4j.Logger
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.TestHelper
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.asset.AssetInfo.Field
import org.stellar.anchor.api.asset.Sep31Info
import org.stellar.anchor.api.asset.StellarAssetInfo
import org.stellar.anchor.api.callback.CustomerIntegration
import org.stellar.anchor.api.callback.GetCustomerRequest
import org.stellar.anchor.api.callback.GetCustomerResponse
import org.stellar.anchor.api.callback.GetRateRequest
import org.stellar.anchor.api.callback.GetRateResponse
import org.stellar.anchor.api.callback.RateIntegration
import org.stellar.anchor.api.exception.*
import org.stellar.anchor.api.sep.sep12.Sep12Status
import org.stellar.anchor.api.sep.sep31.*
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest.Sep31TxnFields
import org.stellar.anchor.api.shared.FeeDescription
import org.stellar.anchor.api.shared.FeeDetails
import org.stellar.anchor.api.shared.SepDepositInfo
import org.stellar.anchor.api.shared.StellarId
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.asset.DefaultAssetService
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.client.ClientService
import org.stellar.anchor.client.CustodialClient
import org.stellar.anchor.client.NonCustodialClient
import org.stellar.anchor.config.*
import org.stellar.anchor.config.Sep31Config.PaymentType.STRICT_RECEIVE
import org.stellar.anchor.config.Sep31Config.PaymentType.STRICT_SEND
import org.stellar.anchor.event.EventService
import org.stellar.anchor.event.EventService.EventQueue.TRANSACTION
import org.stellar.anchor.event.EventService.Session
import org.stellar.anchor.sep31.Sep31Service.Context
import org.stellar.anchor.sep38.PojoSep38Quote
import org.stellar.anchor.sep38.Sep38QuoteStore
import org.stellar.anchor.setupMock
import org.stellar.anchor.util.ExchangeAmountsCalculator
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log

@Order(13)
@ExtendWith(LockAndMockTest::class)
class Sep31ServiceTest {
  companion object {
    val gson: Gson = GsonUtils.getInstance()

    private const val stellarUSDC =
      "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"

    private const val stellarJPYC =
      "stellar:JPYC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5"

    private const val requestJson =
      """
        {
          "amount": "500",
          "asset_code": "USDC",
          "sender_id": "3f720570-26bd-4ea6-b0a2-1643ef4149da",
          "receiver_id": "69401a9a-7edb-4121-b507-1089a4389b11",
          "fields": {
            "transaction": {
              "receiver_account_number": "1",
              "type": "SWIFT",
              "receiver_routing_number": "1"
            }
          }
        }
    """

    private const val feeJson =
      """
        {
          "total": "2",
          "asset": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5"
        }
    """

    private const val assetJson =
      """
            {
              "id": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
              "distribution_account": "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
              "significant_decimals": 2,
              "sep31": {
                "enabled": true,
                "receive": {
                  "min_amount": 1,
                  "max_amount": 1000000,
                  "methods": [
                    "SEPA",
                    "SWIFT"
                  ]
                },
                "quotes_supported": true,
                "quotes_required": true
              },
              "sep38": {
                "enabled": true,
                "exchangeable_assets": [
                  "iso4217:USD"
                ]
              }
            }

        """

    private const val txnJson =
      """
    {
      "id": "a2392add-87c9-42f0-a5c1-5f1728030b68",
      "status": "pending_sender",
      "statusEta": "100",
      "amountIn": "100",
      "amountInAsset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
      "amountOut": "98",
      "amountOutAsset": "USD",
      "amountFee": "2",
      "amountFeeAsset": "USDC",
      "toAccount": "GAYR3FVW2PCXTNHHWHEAFOCKZQV4PEY2ZKGIKB47EKPJ3GSBYA52XJBY",
      "fromAccount": "GDQPA2BWGDZJAOQRLEVLV2BQGD5NCU4PXIBCVHGZL5ILUSZKAAPNLYZL",
      "stellarMemo": "123456",
      "stellarMemoType": "text",
      "startedAt": "2022-04-18T14:00:00.000Z",
      "transferReceivedAt": "2022-04-18T14:30:00.000Z",
      "updatedAt": "2022-04-18T15:00:00.000Z",
      "completedAt": "2022-04-18T15:00:00.000Z",
      "stellarTransactionId": "18db1b8dffa78a0567faadeab7b08b7be8b3f65c40018d609cc530b757e67bc2",
      "externalTransactionId": "external-id",
      "requiredInfoMessage": "Don't forget to foo bar",
      "quoteId": "quote_id",
      "clientDomain": "demo-wallet-server.stellar.org",
      "requiredInfoUpdates" : {
        "transaction" : {
          "type": {
            "description": "type of deposit to make",
            "choices": [
              "SEPA",
              "SWIFT"
            ],
            "optional": false
          }
        }
      },
      "fields": {
        "receiver_account_number": "1",
        "type": "SWIFT",
        "receiver_routing_number": "1"
      },
      "refunded": true,
      "refunds": {
        "amountRefunded": "90",
        "amountFee": "8",
        "refundPayments": [
          {
            "id": "111",
            "amount": "50",
            "fee": 4
          },
          {
            "id": "222",
            "amount": "40",
            "fee": 4
          }
        ]
      },
      "stellarTransactions": [],
      "amountExpected": "100",
      "receiverId": "6820d44d-0881-4c94-aa55-1f4166b912f0",
      "senderId": "3e3fa1f8-f24f-4be0-aab9-407b17753624",
      "creator": {
        "id": "5d35ef3f-9b80-457d-90e5-ad888536c6b9"
      }
    }
    """

    private const val quoteJson =
      """
      {
        "id": "de762cda-a193-4961-861e-57b31fed6eb3",
        "expires_at": "2021-04-30T07:42:23",
        "total_price": "0.008",
        "price": "0.0072",
        "sell_asset": "stellar:USDC:GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN",
        "sell_amount": "100",
        "buy_asset": "stellar:JPYC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
        "buy_amount": "12500",
        "fee": {
          "total": "10.00",
          "asset": "stellar:USDC:GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN"
        },
        "creatorAccountId": "GBJDSMTMG4YBP27ZILV665XBISBBNRP62YB7WZA2IQX2HIPK7ABLF4C2",
        "creatorMemo": "123456",
        "creatorMemoType": "id"
      }
  """
    private const val patchTxnRequestJson =
      """
      {
        "id": "a2392add-87c9-42f0-a5c1-5f1728030b68",
        "fields": {
          "transaction": {
            "type": "SEPA"
          }
        }
      }
  """
  }

  private val assetService: AssetService = DefaultAssetService.fromJsonResource("test_assets.json")

  @MockK(relaxed = true) private lateinit var txnStore: Sep31TransactionStore

  @MockK(relaxed = true) lateinit var languageConfig: LanguageConfig
  @MockK(relaxed = true) lateinit var secretConfig: SecretConfig
  @MockK(relaxed = true) lateinit var sep31Config: Sep31Config
  @MockK(relaxed = true) lateinit var sep31DepositInfoGenerator: Sep31DepositInfoGenerator
  @MockK(relaxed = true) lateinit var quoteStore: Sep38QuoteStore
  @MockK(relaxed = true) lateinit var exchangeAmountsCalculator: ExchangeAmountsCalculator
  @MockK(relaxed = true) lateinit var rateIntegration: RateIntegration
  @MockK(relaxed = true) lateinit var customerIntegration: CustomerIntegration
  @MockK(relaxed = true) lateinit var customerIdOwnerStore: Sep31CustomerIdOwnerStore
  @MockK(relaxed = true) lateinit var clientService: ClientService
  @MockK(relaxed = true) lateinit var eventService: EventService
  @MockK(relaxed = true) lateinit var eventSession: Session
  @MockK(relaxed = true) lateinit var logger: Logger

  private lateinit var jwtService: JwtService
  private lateinit var sep31Service: Sep31Service
  private lateinit var request: Sep31PostTransactionRequest
  private lateinit var txn: Sep31Transaction
  private lateinit var fee: FeeDetails
  private lateinit var asset: AssetInfo
  private lateinit var quote: PojoSep38Quote
  private lateinit var patchRequest: Sep31PatchTransactionRequest

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    secretConfig.setupMock()
    every { languageConfig.languages } returns listOf("en")
    every { sep31Config.paymentType } returns STRICT_SEND
    every { txnStore.newTransaction() } returns PojoSep31Transaction()
    every { eventService.createSession(any(), TRANSACTION) } returns eventSession
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any(), any()) } returns true
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().status(Sep12Status.ACCEPTED.getName()).build()

    jwtService = spyk(JwtService(secretConfig))

    sep31Service =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        assetService,
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )

    request = gson.fromJson(requestJson, Sep31PostTransactionRequest::class.java)
    txn = gson.fromJson(txnJson, PojoSep31Transaction::class.java)
    txn.creator = StellarId.builder().account(TestHelper.TEST_ACCOUNT).memo(null).build()
    fee = gson.fromJson(feeJson, FeeDetails::class.java)
    asset = gson.fromJson(assetJson, StellarAssetInfo::class.java)
    quote = gson.fromJson(quoteJson, PojoSep38Quote::class.java)
    patchRequest = gson.fromJson(patchTxnRequestJson, Sep31PatchTransactionRequest::class.java)
  }

  @Test
  fun `test update transaction amounts when no quote was used for STRICT_SEND, same asset`() {
    // request.getAmount() is always denominated in the sell asset -- for STRICT_SEND, amount_in is
    // exactly that, and amount_out (known immediately since no real conversion is involved) is the
    // fee subtracted out.
    every { sep31Config.paymentType } returns STRICT_SEND
    request.amount = "100"
    request.destinationAsset = null
    fee.total = "2"
    fee.asset = asset.id
    Context.get().transaction = txn
    Context.get().request = request
    Context.get().fee = fee
    Context.get().asset = asset

    sep31Service.updateTxAmountsWhenNoQuoteWasUsed()

    assertEquals("100", txn.amountIn)
    assertEquals("98", txn.amountOut)
    assertEquals(asset.id, txn.amountInAsset)
    assertEquals(asset.id, txn.amountOutAsset)
  }

  @Test
  fun `test update transaction amounts when no quote was used for STRICT_RECEIVE, same asset`() {
    // For STRICT_RECEIVE, the fee is added into amount_in (see Sep31Config.PaymentType) --
    // safe here since, with no destination_asset, the fee can only be denominated in the same
    // (sell) asset as the request.
    every { sep31Config.paymentType } returns STRICT_RECEIVE
    request.amount = "100"
    request.destinationAsset = null
    fee.total = "2"
    fee.asset = asset.id
    Context.get().transaction = txn
    Context.get().request = request
    Context.get().fee = fee
    Context.get().asset = asset

    sep31Service.updateTxAmountsWhenNoQuoteWasUsed()

    assertEquals("102", txn.amountIn)
    assertEquals("100", txn.amountOut)
  }

  @Test
  fun `test update transaction amounts when no quote was used defers amount_out for a cross-asset conversion`() {
    // The /rate used here is only INDICATIVE, not firm. Per SEP-31, when destination_asset
    // requests a real conversion, amount_out is only known once the Receiving Anchor actually
    // receives the incoming payment and can apply a firm rate -- so it must be left unset here,
    // regardless of paymentType.
    every { sep31Config.paymentType } returns STRICT_RECEIVE
    request.amount = "100"
    request.destinationAsset = stellarJPYC
    fee.total = "2"
    fee.asset = stellarJPYC // fee denominated in the buy asset -- a valid /rate response shape.
    txn.amountOut = null
    Context.get().transaction = txn
    Context.get().request = request
    Context.get().fee = fee
    Context.get().asset = asset

    sep31Service.updateTxAmountsWhenNoQuoteWasUsed()

    // Cannot be combined with the sell-side amount_in without mixing units, and isn't needed to
    // compute amount_out anyway since amount_out is deferred.
    assertEquals("100", txn.amountIn)
    assertNull(txn.amountOut)
    assertEquals(stellarJPYC, txn.amountOutAsset)
  }

  @Test
  fun `test update transaction amounts when no quote was used still combines a sell-side fee for STRICT_RECEIVE even in a cross-asset conversion`() {
    // The fee happens to be denominated in the sell asset here even though destination_asset
    // requests a real conversion -- combining it into amount_in is still safe (same units), even
    // though amount_out itself remains deferred (see the test above).
    every { sep31Config.paymentType } returns STRICT_RECEIVE
    request.amount = "100"
    request.destinationAsset = stellarJPYC
    fee.total = "2"
    fee.asset = asset.id
    txn.amountOut = null
    Context.get().transaction = txn
    Context.get().request = request
    Context.get().fee = fee
    Context.get().asset = asset

    sep31Service.updateTxAmountsWhenNoQuoteWasUsed()

    assertEquals("102", txn.amountIn)
    assertNull(txn.amountOut)
  }

  @Test
  fun `test update transaction amounts when no quote was used rejects a fee denominated in an unrelated third asset`() {
    // The fee is denominated in neither the sell asset (asset.id) nor the buy asset (stellarJPYC)
    // -- treating it as the buy asset's amount here would silently mix units.
    every { sep31Config.paymentType } returns STRICT_RECEIVE
    request.amount = "100"
    request.destinationAsset = stellarJPYC
    fee.total = "2"
    fee.asset = stellarUSDC
    Context.get().transaction = txn
    Context.get().request = request
    Context.get().fee = fee
    Context.get().asset = asset

    assertThrows<ServerErrorException> { sep31Service.updateTxAmountsWhenNoQuoteWasUsed() }
  }

  @Test
  fun `test updateFee always fixes sell_amount to request amount for STRICT_SEND`() {
    Context.reset()
    Context.get().request = request
    Context.get().webAuthJwt = TestHelper.createWebAuthJwt()
    Context.get().asset = asset
    every { sep31Config.paymentType } returns STRICT_SEND
    val rateRequestSlot = slot<GetRateRequest>()
    every { rateIntegration.getRate(capture(rateRequestSlot)) } returns
      GetRateResponse(GetRateResponse.Rate.builder().fee(fee).build())

    request.amount = "100"
    request.destinationAsset = null
    sep31Service.updateFee()

    assertEquals("100", rateRequestSlot.captured.sellAmount)
    assertNull(rateRequestSlot.captured.buyAmount)
  }

  @Test
  fun `test updateFee always fixes sell_amount to request amount for STRICT_RECEIVE too`() {
    // request.getAmount() is always denominated in the sell asset per SEP-31, regardless of
    // paymentType -- so the /rate request always fixes sell_amount, never buy_amount, to it.
    // Fixing buy_amount instead for STRICT_RECEIVE would ask /rate for exactly request.getAmount()
    // of the *destination* asset, which is a different, unrelated quantity whenever a real
    // cross-asset conversion is involved.
    Context.reset()
    Context.get().request = request
    Context.get().webAuthJwt = TestHelper.createWebAuthJwt()
    Context.get().asset = asset
    every { sep31Config.paymentType } returns STRICT_RECEIVE
    val rateRequestSlot = slot<GetRateRequest>()
    every { rateIntegration.getRate(capture(rateRequestSlot)) } returns
      GetRateResponse(GetRateResponse.Rate.builder().fee(fee).build())

    request.amount = "100"
    request.destinationAsset = stellarJPYC
    sep31Service.updateFee()

    assertEquals("100", rateRequestSlot.captured.sellAmount)
    assertNull(rateRequestSlot.captured.buyAmount)
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `test updateFee does not log client IP or bank fields`() {
    every { Log.getLogger() } returns logger
    val loggedLines = mutableListOf<String>()
    every { logger.isInfoEnabled } returns true
    every { logger.info(capture(loggedLines)) } answers {}

    Context.reset()
    request.requestClientIpAddress = "203.0.113.5"
    request.destinationAsset = stellarJPYC
    request.quoteId = "7a1e2b3c-0000-4000-8000-000000000001"
    Context.get().request = request
    Context.get().webAuthJwt = TestHelper.createWebAuthJwt()
    Context.get().asset = asset
    every { sep31Config.paymentType } returns STRICT_SEND
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(GetRateResponse.Rate.builder().fee(fee).build())

    sep31Service.updateFee()

    assertEquals(2, loggedLines.size)
    val allLogged = loggedLines.joinToString("\n")
    // PII/secret carriers never appear.
    assertFalse(allLogged.contains("203.0.113.5"))
    assertFalse(allLogged.contains("receiver_account_number"))
    assertFalse(allLogged.contains("receiver_routing_number"))
    assertFalse(allLogged.contains("SWIFT"))
    // Non-PII diagnostics remain visible (AC2: asset code, destination asset, amount, quote id).
    assertTrue(allLogged.contains(request.assetCode))
    // ANCHOR-1624 (LOGV-05): the customer ids are not part of the logged view.
    assertFalse(allLogged.contains(request.senderId))
    assertFalse(allLogged.contains(request.receiverId))
    assertTrue(allLogged.contains(request.amount))
    assertTrue(allLogged.contains(request.destinationAsset))
    assertTrue(allLogged.contains(request.quoteId))
    assertTrue(allLogged.contains("GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5"))
  }

  private fun controlChars(length: Int): String = String(CharArray(length) { '\u0001' })

  /** Runs updateFee with the request in the context and returns every line written at INFO. */
  private fun updateFeeLines(): List<String> {
    every { Log.getLogger() } returns logger
    val loggedLines = mutableListOf<String>()
    every { logger.isInfoEnabled } returns true
    every { logger.info(capture(loggedLines)) } answers {}
    Context.reset()
    Context.get().request = request
    Context.get().webAuthJwt = TestHelper.createWebAuthJwt()
    Context.get().asset = asset
    every { sep31Config.paymentType } returns STRICT_SEND
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(GetRateResponse.Rate.builder().fee(fee).build())

    sep31Service.updateFee()

    assertTrue(loggedLines.isNotEmpty())
    return loggedLines
  }

  // ANCHOR-1624 (HackerOne #4265236): LOGV-01, LOGV-05 at the call site.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test updateFee logs a view of the request and never the customer ids`() {
    request.senderId = "SENDER-SENTINEL-7f3a"
    request.receiverId = "RECEIVER-SENTINEL-91c2"
    request.destinationAsset = stellarJPYC

    val lines = updateFeeLines()

    assertEquals(2, lines.size)
    assertTrue(
      lines[0].startsWith(
        """Requesting fee for request:{"values":{"amount":"500","asset_code":"USDC","destination_asset":"$stellarJPYC"}}"""
      ),
      lines[0],
    )
    for (line in lines) {
      assertFalse(line.contains("SENDER-SENTINEL-7f3a"))
      assertFalse(line.contains("RECEIVER-SENTINEL-91c2"))
      assertFalse(line.contains("sender_id"))
      assertFalse(line.contains("receiver_id"))
    }
  }

  // LOGV-06: the line written after the rate call carries the view and the fee, not the request.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test updateFee logs the view and the fee after the rate call`() {
    request.senderId = "SENDER-SENTINEL-7f3a"
    request.destinationAsset = stellarJPYC

    val lines = updateFeeLines()

    assertEquals(2, lines.size)
    assertTrue(lines[1].startsWith("Fee for request:{"), lines[1])
    assertTrue(
      lines[1].contains(
        """"request":{"values":{"amount":"500","asset_code":"USDC","destination_asset":"$stellarJPYC"}}"""
      ),
      lines[1],
    )
    assertTrue(lines[1].contains(""""fee":{"total":"2","asset":"${fee.asset}""""), lines[1])
    assertFalse(lines[1].contains("SENDER-SENTINEL-7f3a"))
  }

  // LOGV-03 at the call site: the unbounded string is cut in what the helper writes.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test updateFee cuts a destination_asset of 1047000 characters in both lines`() {
    val reporterValue = controlChars(1_047_000)
    assertEquals(1_047_000, reporterValue.length)
    request.destinationAsset = reporterValue

    val lines = updateFeeLines()

    assertEquals(2, lines.size)
    val cut = "\\u0001".repeat(200) + "...(length 1047000)"
    for (line in lines) {
      assertTrue(line.contains(""""destination_asset":"$cut""""), "line of ${line.length} chars")
      assertTrue(line.length < 12_000, "line of ${line.length} chars")
    }
  }

  /**
   * Allocation of one updateFee call after `fill` set the request, in bytes on the calling thread.
   */
  private fun updateFeeAllocation(fill: () -> Unit): Long {
    val mx =
      java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    org.junit.jupiter.api.Assumptions.assumeTrue(
      mx.isThreadAllocatedMemorySupported && mx.isThreadAllocatedMemoryEnabled
    )
    fill()
    repeat(5) { updateFeeLines() }
    val tid = Thread.currentThread().id
    val before = mx.getThreadAllocatedBytes(tid)
    updateFeeLines()
    return mx.getThreadAllocatedBytes(tid) - before
  }

  // LOGV-02: the cost of the fee-request log line no longer depends on the size of sender_id. The
  // measure is the allocation of updateFee with 1,047,000-character ids minus the allocation with
  // short ids, so the fixed cost of the mocks cancels out. On 178343d3d the line serialized the
  // request object: 37,722,528 B for sender_id alone.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test updateFee allocation does not grow with sender_id and receiver_id`() {
    val reporterValue = controlChars(1_047_000)
    assertEquals(1_047_000, reporterValue.length)
    request.destinationAsset = stellarJPYC

    val shortBytes = updateFeeAllocation {
      request.senderId = "a".repeat(56)
      request.receiverId = "b".repeat(56)
    }
    val reporterBytes = updateFeeAllocation {
      request.senderId = reporterValue
      request.receiverId = reporterValue
    }

    assertTrue(
      reporterBytes - shortBytes < 64 * 1024,
      "short ids $shortBytes B, reporter ids $reporterBytes B",
    )
  }

  // LOGV-02, LOGV-03: every other free string of the request is bounded by the view. Two lines of
  // five 200-character escaped values allocate about 75 KB; on 178343d3d the same request
  // allocated about 190 MB per call (37.7 MB per string).
  @Test
  @LockAndMockStatic([Log::class])
  fun `test updateFee allocation does not grow with the other request strings`() {
    val reporterValue = controlChars(1_047_000)
    assertEquals(1_047_000, reporterValue.length)

    fun fill(value: String) {
      request.destinationAsset = value
      request.assetIssuer = value
      request.fundingMethod = value
      request.lang = value
      request.refundMemoType = value
    }
    val shortBytes = updateFeeAllocation { fill("a".repeat(56)) }
    val reporterBytes = updateFeeAllocation { fill(reporterValue) }

    assertTrue(
      reporterBytes - shortBytes < 256 * 1024,
      "short values $shortBytes B, reporter values $reporterBytes B",
    )
  }

  // LOGV-14: the rate request is the one the request asked for, whatever the log line holds.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test updateFee sends the rate integration the full request values`() {
    val longDestination = "x".repeat(5_000)
    request.destinationAsset = longDestination
    request.amount = "100"
    val rateRequestSlot = slot<GetRateRequest>()
    updateFeeLines()
    every { rateIntegration.getRate(capture(rateRequestSlot)) } returns
      GetRateResponse(GetRateResponse.Rate.builder().fee(fee).build())

    sep31Service.updateFee()

    assertEquals(asset.id, rateRequestSlot.captured.sellAsset)
    assertEquals("100", rateRequestSlot.captured.sellAmount)
    assertEquals(longDestination, rateRequestSlot.captured.buyAsset)
    assertEquals(TestHelper.createWebAuthJwt().clientName, rateRequestSlot.captured.clientId)
  }

  @Test
  fun `test quotes supported and required validation`() {
    val ex: AnchorException = assertThrows {
      DefaultAssetService.fromJsonResource("test_assets.json.quotes_required_but_not_supported")
    }
    assertInstanceOf(InvalidConfigException::class.java, ex)
    assertEquals(
      "Asset " +
        asset.id +
        ": SEP-31 'quotes_supported' must be true if 'quotes_required' is true.",
      ex.message,
    )
  }

  @Test
  fun `test update tx amounts based on quote`() {
    Context.get().transaction = txn
    Context.get().request = request
    Context.get().fee = fee
    Context.get().quote = quote

    // Fee is as sell asset
    every { sep31Config.paymentType } throws Exception("paymentType must not be called")
    request.quoteId = "quote_id"
    request.amount = "100"
    request.assetCode = "USDC"
    sep31Service.updateTxAmountsBasedOnQuote()

    // TODO: Add fee validation.
    assertEquals("100", txn.amountIn)
    assertEquals(
      "stellar:USDC:GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN",
      txn.amountInAsset,
    )
    assertEquals("12500", txn.amountOut)
    assertEquals(stellarJPYC, txn.amountOutAsset)

    // Test null quote failure
    Context.get().quote = null
    val ex = assertThrows<ServerErrorException> { sep31Service.updateTxAmountsBasedOnQuote() }
    assertEquals("Quote not found.", ex.message)
  }

  @Test
  fun `test GET transaction`() {
    val token = TestHelper.createWebAuthJwt()

    val unauthorizedEx =
      assertThrows<SepNotAuthorizedException> { sep31Service.getTransaction(null, "found") }
    assertEquals("missing token", unauthorizedEx.message)

    assertThrows<BadRequestException> { sep31Service.getTransaction(token, null) }
    assertThrows<BadRequestException> { sep31Service.getTransaction(token, "") }

    every { txnStore.findByTransactionId("not_found") } returns null
    val ex = assertThrows<NotFoundException> { sep31Service.getTransaction(token, "not_found") }
    assertEquals("transaction not found", ex.message)

    every { txnStore.findByTransactionId("other_account") } returns txn
    txn.creator = StellarId.builder().account("GOTHERACCOUNT").memo(null).build()
    val unauthorizedTxnEx =
      assertThrows<NotFoundException> { sep31Service.getTransaction(token, "other_account") }
    assertEquals("transaction not found", unauthorizedTxnEx.message)

    txn.creator =
      StellarId.builder().account(TestHelper.TEST_ACCOUNT).memo("different-memo").build()
    every { txnStore.findByTransactionId("other_memo") } returns txn
    val unauthorizedMemoEx =
      assertThrows<NotFoundException> { sep31Service.getTransaction(token, "other_memo") }
    assertEquals("transaction not found", unauthorizedMemoEx.message)

    txn.creator = StellarId.builder().account(TestHelper.TEST_ACCOUNT).memo(null).build()
    every { txnStore.findByTransactionId("found") } returns txn
    val gotTxResponse = sep31Service.getTransaction(token, "found")

    val wantStartedAt =
      DateTimeFormatter.ISO_INSTANT.parse("2022-04-18T14:00:00.000Z", Instant::from)
    val wantCompletedAt =
      DateTimeFormatter.ISO_INSTANT.parse("2022-04-18T15:00:00.000Z", Instant::from)
    val wantRefunds =
      Sep31GetTransactionResponse.Refunds.builder()
        .amountRefunded("90")
        .amountFee("8")
        .payments(
          listOf(
            Sep31GetTransactionResponse.Sep31RefundPayment.builder()
              .id("111")
              .amount("50")
              .fee("4")
              .build(),
            Sep31GetTransactionResponse.Sep31RefundPayment.builder()
              .id("222")
              .amount("40")
              .fee("4")
              .build(),
          )
        )
        .build()

    val wantRequiredInfoUpdates = Sep31Info.Fields()
    wantRequiredInfoUpdates.transaction =
      mapOf("type" to Field("type of deposit to make", listOf("SEPA", "SWIFT"), false))

    val wantTxResponse =
      Sep31GetTransactionResponse(
        Sep31GetTransactionResponse.TransactionResponse.builder()
          .id("a2392add-87c9-42f0-a5c1-5f1728030b68")
          .status("pending_sender")
          .statusEta(100)
          .amountIn("100")
          .amountInAsset("stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP")
          .amountOut("98")
          .amountOutAsset("USD")
          .feeDetails(FeeDetails("2", "USDC"))
          .quoteId("quote_id")
          .stellarAccountId("GAYR3FVW2PCXTNHHWHEAFOCKZQV4PEY2ZKGIKB47EKPJ3GSBYA52XJBY")
          .stellarMemo("123456")
          .stellarMemoType("text")
          .startedAt(wantStartedAt)
          .completedAt(wantCompletedAt)
          .stellarTransactionId("18db1b8dffa78a0567faadeab7b08b7be8b3f65c40018d609cc530b757e67bc2")
          .externalTransactionId("external-id")
          .refunded(true)
          .refunds(wantRefunds)
          .requiredInfoMessage("Don't forget to foo bar")
          .requiredInfoUpdates(wantRequiredInfoUpdates)
          .build()
      )

    assertEquals(wantTxResponse, gotTxResponse)
  }

  @Test
  fun `test PATCH transaction ok`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    val originalUpdatedAt = txn.updatedAt
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn
    every { txnStore.save(any()) } answers { firstArg() }
    sep31Service.patchTransaction(token, patchRequest)

    assertEquals("SEPA", txn.fields["type"])
    // Per SEP-31, patching every field named in required_info_updates returns the transaction to
    // pending_receiver, clears required_info_updates, and bumps updated_at (SEP-31 defines it as
    // when the transaction reached its current status).
    assertEquals("pending_receiver", txn.status)
    assertEquals(null, txn.requiredInfoUpdates)
    assertTrue(txn.updatedAt.isAfter(originalUpdatedAt))
    // The receiving anchor's business server learns processing can resume via this event.
    verify(exactly = 1) { eventSession.publish(any()) }
  }

  @Test
  fun `test PATCH transaction rejects a partial patch missing a required field as a 400`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    txn.requiredInfoUpdates.transaction =
      mapOf(
        "type" to Field("type of deposit to make", listOf("SEPA", "SWIFT"), false),
        "receiver_bank_account" to Field("bank account", null, false),
      )
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn

    // Per SEP-31, a 200 is only defined when every required field is patched in one request --
    // this request only supplies "type", leaving "receiver_bank_account" unaddressed.
    val ex =
      assertThrows<BadRequestException> { sep31Service.patchTransaction(token, patchRequest) }
    assertEquals("[receiver_bank_account] is required", ex.message)
    assertEquals("pending_transaction_info_update", txn.status)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test PATCH transaction completes regardless of an unpatched field's stale prior value`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn
    every { txnStore.save(any()) } answers { firstArg() }

    // patchRequest already supplies every field named in txn's fixture required_info_updates
    // ("type"); completion must be judged by presence of the field as a request key, not by
    // whether txn.fields already happens to hold some other (possibly stale) value for it.
    txn.fields["type"] = "stale-invalid-value"

    sep31Service.patchTransaction(token, patchRequest)

    assertEquals("SEPA", txn.fields["type"])
    assertEquals("pending_receiver", txn.status)
  }

  @Test
  fun `test PATCH transaction rejects malformed data missing fields as a 400`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn

    val request = Sep31PatchTransactionRequest.builder().id(patchRequest.id).build()
    val ex = assertThrows<BadRequestException> { sep31Service.patchTransaction(token, request) }
    assertEquals("fields.transaction must be specified", ex.message)
  }

  @Test
  fun `test PATCH transaction rejects an empty fields map as a 400`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn

    val request =
      Sep31PatchTransactionRequest.builder()
        .id(patchRequest.id)
        .fields(Sep31TxnFields(hashMapOf()))
        .build()
    val ex = assertThrows<BadRequestException> { sep31Service.patchTransaction(token, request) }
    assertEquals("fields.transaction must be specified", ex.message)
  }

  @Test
  fun `test PATCH transaction rejects a null field value as a 400`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn

    // A JSON `"type": null` in the request body deserializes to a null map entry -- this must not
    // silently count as the field having been supplied.
    val request =
      gson.fromJson(
        """{"id": "${patchRequest.id}", "fields": {"transaction": {"type": null}}}""",
        Sep31PatchTransactionRequest::class.java,
      )
    val ex = assertThrows<BadRequestException> { sep31Service.patchTransaction(token, request) }
    assertEquals("[type] must not be null", ex.message)
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test PATCH transaction refuses a fields value of 1025 characters and leaves the row as it was`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    val fieldsBefore = HashMap(txn.fields)
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn

    val request =
      Sep31PatchTransactionRequest.builder()
        .id(patchRequest.id)
        .fields(Sep31TxnFields(hashMapOf("type" to "S".repeat(1025))))
        .build()
    val ex = assertThrows<BadRequestException> { sep31Service.patchTransaction(token, request) }

    assertEquals("fields.transaction value for [type] exceeds 1024 characters", ex.message)
    assertEquals(fieldsBefore, txn.fields)
    assertEquals("pending_transaction_info_update", txn.status)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test PATCH transaction refuses a fields value holding a NUL and leaves the row as it was`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    val fieldsBefore = HashMap(txn.fields)
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn

    val request =
      Sep31PatchTransactionRequest.builder()
        .id(patchRequest.id)
        .fields(Sep31TxnFields(hashMapOf("type" to "SWIFT\u0000")))
        .build()
    val ex = assertThrows<BadRequestException> { sep31Service.patchTransaction(token, request) }

    assertEquals("fields.transaction value for [type] contains a NUL character", ex.message)
    assertEquals(fieldsBefore, txn.fields)
    assertEquals("pending_transaction_info_update", txn.status)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test PATCH transaction stores a fields value of exactly 1024 characters`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn
    every { txnStore.save(any()) } answers { firstArg() }

    val value = "S".repeat(1024)
    val request =
      Sep31PatchTransactionRequest.builder()
        .id(patchRequest.id)
        .fields(Sep31TxnFields(hashMapOf("type" to value)))
        .build()
    sep31Service.patchTransaction(token, request)

    assertEquals(value, txn.fields["type"])
    assertEquals("pending_receiver", txn.status)
  }

  @Test
  fun `test PATCH transaction failure`() {
    val token = TestHelper.createWebAuthJwt()

    val unauthorizedEx =
      assertThrows<SepNotAuthorizedException> { sep31Service.patchTransaction(null, patchRequest) }
    assertEquals("missing token", unauthorizedEx.message)

    val unauthorizedExWithNullRequest =
      assertThrows<SepNotAuthorizedException> { sep31Service.patchTransaction(null, null) }
    assertEquals("missing token", unauthorizedExWithNullRequest.message)

    val ex1 = assertThrows<BadRequestException> { sep31Service.patchTransaction(token, null) }
    assertEquals("request cannot be null", ex1.message)

    val ex2 =
      assertThrows<BadRequestException> {
        sep31Service.patchTransaction(token, Sep31PatchTransactionRequest.builder().build())
      }
    assertEquals("id cannot be null nor empty", ex2.message)

    every { txnStore.findByTransactionId(any()) } returns null
    val ex3 = assertThrows<NotFoundException> { sep31Service.patchTransaction(token, patchRequest) }
    assertEquals("transaction not found", ex3.message)

    txn.creator = StellarId.builder().account("GOTHERACCOUNT").memo(null).build()
    every { txnStore.findByTransactionId(any()) } returns txn
    val exUnauthorized =
      assertThrows<NotFoundException> { sep31Service.patchTransaction(token, patchRequest) }
    assertEquals("transaction not found", exUnauthorized.message)

    txn.creator = StellarId.builder().account(TestHelper.TEST_ACCOUNT).memo(null).build()
    patchRequest.fields.transaction.clear()
    patchRequest.fields.transaction["unexpected_field"] = "unexpected_field_value"
    txn.status = "pending_transaction_info_update"
    every { txnStore.findByTransactionId(any()) } returns txn
    val ex4 =
      assertThrows<BadRequestException> { sep31Service.patchTransaction(token, patchRequest) }
    assertEquals("[unexpected_field] is not a expected field", ex4.message)

    txn.requiredInfoUpdates = null
    every { txnStore.findByTransactionId(any()) } returns txn
    val ex5 =
      assertThrows<BadRequestException> { sep31Service.patchTransaction(token, patchRequest) }
    assertEquals("Transaction (${txn.id}) is not expecting any updates", ex5.message)

    txn.status = "completed"
    every { txnStore.findByTransactionId(any()) } returns txn
    val ex6 =
      assertThrows<BadRequestException> { sep31Service.patchTransaction(token, patchRequest) }
    assertEquals("transaction (id=${txn.id}) does not need update", ex6.message)
  }

  // ANCHOR-1612 (HackerOne #4261200): an over-long asset_code or asset_issuer was copied into a log
  // line and the error message of the unknown-asset path.
  private fun sep31ServiceWithSpiedAssets(): Pair<Sep31Service, AssetService> {
    val spiedAssets = spyk(assetService)
    val service =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        spiedAssets,
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )
    return Pair(service, spiedAssets)
  }

  private fun overLongAssetPostRequest(input: String): Sep31PostTransactionRequest {
    val reporterValue = "stellar:" + "a:".repeat(470_000)
    assertEquals(940_008, reporterValue.length)
    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.assetCode = "USDC"
    when (input) {
      "code-201" -> postTxRequest.assetCode = "a".repeat(201)
      "code-reporter" -> postTxRequest.assetCode = reporterValue
      "issuer-201" -> postTxRequest.assetIssuer = "a".repeat(201)
      else -> throw IllegalArgumentException(input)
    }
    return postTxRequest
  }

  @ParameterizedTest
  @ValueSource(strings = ["code-201", "code-reporter", "issuer-201"])
  fun `test POST transaction refuses an over-long asset before the lookup`(input: String) {
    val (service, spiedAssets) = sep31ServiceWithSpiedAssets()

    val ex =
      assertThrows<BadRequestException> {
        service.postTransaction(TestHelper.createWebAuthJwt(), overLongAssetPostRequest(input))
      }

    assertEquals("asset is not supported.", ex.message)
    verify(exactly = 0) { spiedAssets.getAsset(any(), any()) }
  }

  @ParameterizedTest
  @ValueSource(strings = ["code-201", "code-reporter", "issuer-201"])
  @LockAndMockStatic([Log::class])
  fun `test POST transaction copies no part of an over-long asset into a log line`(input: String) {
    val logged = mutableListOf<Any?>()
    fun record(args: List<Any?>) {
      logged.addAll(args.flatMap { if (it is Array<*>) it.toList() else listOf(it) })
    }
    every { Log.info(any<String>()) } answers
      {
        record(args)
        Unit
      }
    every { Log.infoF(any(), *anyVararg()) } answers
      {
        record(args)
        Unit
      }
    every { Log.debugF(any(), *anyVararg()) } answers
      {
        record(args)
        Unit
      }

    val postTxRequest = overLongAssetPostRequest(input)
    val overLong =
      if (input.startsWith("code")) postTxRequest.assetCode else postTxRequest.assetIssuer
    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(TestHelper.createWebAuthJwt(), postTxRequest)
      }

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
  @ValueSource(strings = ["code-200", "issuer-200"])
  fun `test POST transaction looks up an asset parameter of exactly 200 characters`(input: String) {
    val (service, spiedAssets) = sep31ServiceWithSpiedAssets()
    val bound = "a".repeat(200)
    assertEquals(200, bound.length)
    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.assetCode = if (input == "code-200") bound else "USDC"
    if (input == "issuer-200") postTxRequest.assetIssuer = bound
    val expectedMessage =
      if (input == "code-200") "asset $bound:null is not supported."
      else "asset USDC:$bound is not supported."

    val ex =
      assertThrows<BadRequestException> {
        service.postTransaction(TestHelper.createWebAuthJwt(), postTxRequest)
      }

    assertEquals(expectedMessage, ex.message)
    verify(exactly = 1) { spiedAssets.getAsset(any(), any()) }
  }

  @Test
  fun `test POST transaction failures`() {
    val jwtToken = TestHelper.createWebAuthJwt()

    // missing asset code
    val postTxRequest = Sep31PostTransactionRequest()
    var ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("asset null:null is not supported.", ex.message)

    // invalid asset code
    postTxRequest.assetCode = "FOO"
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("asset FOO:null is not supported.", ex.message)

    // invalid asset issuer
    postTxRequest.assetCode = "USDC"
    postTxRequest.assetIssuer = "BAR"
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("asset USDC:BAR is not supported.", ex.message)

    // missing amount
    postTxRequest.assetIssuer = null
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("amount cannot be empty", ex.message)

    // invalid amount (not a number)
    postTxRequest.amount = "FOO BAR"
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("amount is invalid", ex.message)

    // invalid amount (not a positive number)
    postTxRequest.amount = "-0.01"
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("amount should be positive", ex.message)

    // invalid amount (not a positive number)
    postTxRequest.amount = "0"
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("amount should be positive", ex.message)

    postTxRequest.lang = "en"
    postTxRequest.amount = "1"
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("funding_method cannot be empty", ex.message)

    postTxRequest.fundingMethod = "SEPA"
    // ----- QUOTE_ID IS USED ⬇️ -----
    // not found quote_id
    val fields =
      hashMapOf(
        "receiver_account_number" to "1",
        "type" to "1",
        "receiver_routing_number" to "SWIFT",
      )
    postTxRequest.fields = Sep31TxnFields(fields)
    postTxRequest.quoteId = "not-found-quote-id"
    every { quoteStore.findByQuoteId(any()) } returns null
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("quote(id=not-found-quote-id) was not found.", ex.message)

    // expired quote_id
    val expiredQuoteId = "expired-quote-id"
    val expiredQuote = PojoSep38Quote()
    expiredQuote.sellAmount = "100"
    expiredQuote.sellAsset = stellarUSDC
    expiredQuote.creatorAccountId = TestHelper.TEST_ACCOUNT
    expiredQuote.expiresAt = Instant.parse("2000-01-01T00:00:00Z")
    expiredQuote.fee = FeeDetails("2", stellarUSDC)
    expiredQuote.creatorAccountId = TestHelper.TEST_ACCOUNT
    postTxRequest.amount = "100"
    postTxRequest.quoteId = expiredQuoteId
    every { quoteStore.findByQuoteId(expiredQuoteId) } returns expiredQuote
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertTrue(ex.message!!.startsWith("quote(id=expired-quote-id) has expired at"))

    // quote and tx amounts don't match
    val quoteId = "de762cda-a193-4961-861e-57b31fed6eb3"
    val quote = PojoSep38Quote()
    quote.creatorAccountId = TestHelper.TEST_ACCOUNT
    quote.sellAmount = "100.1"
    postTxRequest.amount = "100"
    postTxRequest.quoteId = quoteId
    every { quoteStore.findByQuoteId(quoteId) } returns quote

    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals(
      "Quote sell amount [100.1] is different from the SEP-31 transaction amount [100]",
      ex.message,
    )

    // quote and tx assets don't match (quote.sell_asset is null)
    quote.sellAmount = "100.00000"
    every { quoteStore.findByQuoteId(quoteId) } returns quote
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals(
      "Quote sell asset [null] is different from the SEP-31 transaction asset [stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP]",
      ex.message,
    )

    // quote and tx assets don't match
    quote.sellAsset = "stellar:USDC:zzz"
    every { quoteStore.findByQuoteId(quoteId) } returns quote
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals(
      "Quote sell asset [stellar:USDC:zzz] is different from the SEP-31 transaction asset [stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP]",
      ex.message,
    )

    // quote is missing the `fee` field
    quote.sellAsset = stellarUSDC
    every { quoteStore.findByQuoteId(quoteId) } returns quote
    ex = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(SepValidationException::class.java, ex)
    assertEquals("Quote is missing the 'fee' field", ex.message)
  }

  @Test
  fun `test POST transaction rejects a quote_id owned by a different account`() {
    quote.expiresAt = Instant.now().plus(1, ChronoUnit.DAYS)
    quote.sellAsset = stellarUSDC
    quote.sellAmount = "100"
    every { quoteStore.findByQuoteId(quote.id) } returns quote

    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.amount = "100"
    postTxRequest.assetCode = "USDC"
    postTxRequest.assetIssuer = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    postTxRequest.quoteId = quote.id
    postTxRequest.fundingMethod = "SEPA"
    postTxRequest.fields =
      Sep31TxnFields(
        hashMapOf(
          "receiver_account_number" to "1",
          "type" to "1",
          "receiver_routing_number" to "SWIFT",
        )
      )

    val jwtToken =
      TestHelper.createWebAuthJwt(
        "GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO",
        TestHelper.TEST_MEMO
      )
    val ex =
      assertThrows<BadRequestException> { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertEquals("quote(id=${quote.id}) was not found.", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test POST transaction with quote`() {
    val tomorrow = Instant.now().plus(1, ChronoUnit.DAYS)
    quote.expiresAt = tomorrow
    quote.id = "my_quote_id"
    quote.creatorAccountId = TestHelper.TEST_ACCOUNT
    quote.creatorMemo = TestHelper.TEST_MEMO
    quote.creatorMemoType = "id"
    quote.sellAsset = stellarUSDC
    quote.sellAmount = "100"
    quote.buyAsset = stellarJPYC
    quote.buyAmount = "12500"
    quote.totalPrice = "0.008"
    quote.price = "0.0072"
    quote.expiresAt = tomorrow
    quote.fee = FeeDetails("10", stellarUSDC)
    every { quoteStore.findByQuoteId("my_quote_id") } returns quote

    val senderId = "d2bd1412-e2f6-4047-ad70-a1a2f133b25c"
    val receiverId = "137938d4-43a7-4252-a452-842adcee474c"
    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.amount = "100"
    postTxRequest.assetCode = "USDC"
    postTxRequest.assetIssuer = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    postTxRequest.senderId = senderId
    postTxRequest.receiverId = receiverId
    postTxRequest.quoteId = "my_quote_id"
    postTxRequest.fundingMethod = "SEPA"
    postTxRequest.fields =
      Sep31TxnFields(
        hashMapOf(
          "receiver_account_number" to "1",
          "type" to "1",
          "receiver_routing_number" to "SWIFT",
        )
      )

    // Make sure we can get the sender and receiver customers
    val mockCustomer = GetCustomerResponse()
    mockCustomer.status = Sep12Status.ACCEPTED.name
    every { customerIntegration.getCustomer(any()) } returns mockCustomer

    // mock sep31 deposit info generation
    val txForDepositInfoGenerator = slot<Sep31Transaction>()
    every { sep31DepositInfoGenerator.generate(capture(txForDepositInfoGenerator)) } answers
      {
        val tx: Sep31Transaction = txForDepositInfoGenerator.captured
        val memo = (10000..20000).random().toString()
        SepDepositInfo(tx.toAccount, memo)
      }

    // mock transaction save
    val slotTxn = slot<Sep31Transaction>()
    every { txnStore.save(capture(slotTxn)) } answers
      {
        firstArg<Sep31Transaction>().id = "ABC-123"
        firstArg()
      }
    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    jwtToken.clientName = "vibrant"
    var gotResponse: Sep31PostTransactionResponse? = null
    assertDoesNotThrow { gotResponse = sep31Service.postTransaction(jwtToken, postTxRequest) }

    // verify if the mocks were called
    verify(exactly = 1) { quoteStore.findByQuoteId("my_quote_id") }
    verify(exactly = 1) { exchangeAmountsCalculator.bindQuoteToTransaction("my_quote_id", any()) }
    verify(exactly = 1) { eventSession.publish(any()) }

    // validate the values of the saved sep31Transaction
    val gotTx = gson.toJson(slotTxn.captured)
    val txId = slotTxn.captured.id
    val txStartedAt = slotTxn.captured.startedAt
    val wantTx =
      """{
      "id": "$txId",
      "status": "pending_receiver",
      "fundingMethod": "SEPA",
      "amountFee": "10",
      "amountFeeAsset": "$stellarUSDC",
      "startedAt": "$txStartedAt",
      "updatedAt": "$txStartedAt",
      "quoteId": "my_quote_id",
      "clientDomain": "vibrant.stellar.org",
      "clientName": "vibrant",
      "fields": {
        "receiver_account_number": "1",
        "type": "1",
        "receiver_routing_number": "SWIFT"
      },
      "amountExpected": "100",
      "amountIn": "100",
      "amountInAsset": "$stellarUSDC",
      "amountOut": "12500",
      "amountOutAsset": "$stellarJPYC",
      "receiverId":"137938d4-43a7-4252-a452-842adcee474c",
      "senderId":"d2bd1412-e2f6-4047-ad70-a1a2f133b25c",
      "creator": {
        "account": "GBJDSMTMG4YBP27ZILV665XBISBBNRP62YB7WZA2IQX2HIPK7ABLF4C2",
        "memo": "123456"
      }
    }"""
        .trimMargin()
    JSONAssert.assertEquals(wantTx, gotTx, true)

    // validate the final response
    val wantResponse = Sep31PostTransactionResponse.builder().id(txId).build()
    assertEquals(wantResponse, gotResponse)
  }

  private fun useQuotesNotSupportedAssetService() {
    val assetServiceQuotesNotSupported: AssetService =
      DefaultAssetService.fromJsonResource("test_assets.json.quotes_not_supported")
    sep31Service =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        assetServiceQuotesNotSupported,
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(
        GetRateResponse.Rate.builder()
          .fee(
            FeeDetails("2", "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5")
          )
          .build()
      )
  }

  private val noSep12AssetJson =
    """
    {
      "items": [
        {
          "id": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
          "distribution_account": "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
          "significant_decimals": 2,
          "sep31": {
            "enabled": true,
            "receive": {"min_amount": 1, "max_amount": 1000000, "methods": ["SEPA", "SWIFT"]},
            "quotes_supported": false,
            "quotes_required": false,
            "fields": {
              "transaction": {
                "receiver_account_number": {"description": "bank account number", "optional": true},
                "receiver_routing_number": {"description": "routing number", "optional": true},
                "type": {"description": "type of deposit to make", "optional": true}
              }
            }
          }
        }
      ]
    }
    """
      .trimIndent()

  /**
   * `noSep12AssetJson` with `fields.transaction` replaced by exactly [keys], all optional: for
   * tests of the size limits, whose requests carry many keys that the POST key check must let
   * through.
   */
  private fun noSep12AssetJsonAdvertising(keys: Collection<String>): String {
    val root = JsonParser.parseString(noSep12AssetJson).asJsonObject
    val transaction = JsonObject()
    for (key in keys) {
      transaction.add(
        key,
        JsonObject().apply {
          addProperty("description", "d")
          addProperty("optional", true)
        }
      )
    }
    root
      .getAsJsonArray("items")[0]
      .asJsonObject
      .getAsJsonObject("sep31")
      .getAsJsonObject("fields")
      .add("transaction", transaction)
    return root.toString()
  }

  private fun useNoSep12AssetService(assetJson: String = noSep12AssetJson) {
    sep31Service =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        DefaultAssetService.fromJsonContent(assetJson),
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(
        GetRateResponse.Rate.builder()
          .fee(
            FeeDetails("2", "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5")
          )
          .build()
      )
  }

  private fun ownershipTestRequest(senderId: String? = null, receiverId: String? = null) =
    Sep31PostTransactionRequest().apply {
      amount = "100"
      assetCode = "USDC"
      assetIssuer = "GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5"
      this.senderId = senderId
      this.receiverId = receiverId
      fundingMethod = "SEPA"
      fields =
        Sep31TxnFields(
          hashMapOf(
            "receiver_account_number" to "1",
            "type" to "1",
            "receiver_routing_number" to "SWIFT",
          )
        )
    }

  @Test
  fun `test postTransaction rejects receiver_id not owned by caller`() {
    useQuotesNotSupportedAssetService()
    every { customerIdOwnerStore.verifyOrClaim("victim-customer-id", any(), any(), any()) } returns
      false

    val postTxRequest =
      ownershipTestRequest(senderId = "generic-sender", receiverId = "victim-customer-id")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(SepNotAuthorizedException::class.java, ex)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction verifies ownership of sender_id and receiver_id using caller identity`() {
    useQuotesNotSupportedAssetService()
    val postTxRequest =
      ownershipTestRequest(senderId = "sender-customer-id", receiverId = "receiver-customer-id")

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "sender-customer-id",
        TestHelper.TEST_ACCOUNT,
        TestHelper.TEST_MEMO,
        true,
      )
    }
    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "receiver-customer-id",
        TestHelper.TEST_ACCOUNT,
        TestHelper.TEST_MEMO,
        true,
      )
    }
  }

  @Test
  fun `test postTransaction resolves ownerMemo from muxed account id, not accountMemo`() {
    useQuotesNotSupportedAssetService()
    val postTxRequest =
      ownershipTestRequest(senderId = "generic-sender", receiverId = "muxed-receiver-id")

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createMuxedWebAuthJwt(muxedId = 42L)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim("muxed-receiver-id", jwtToken.muxedAccount, "42", true)
    }
  }

  @Test
  fun `test postTransaction rejects a different account under the same client name from claiming another user's receiver_id`() {
    useQuotesNotSupportedAssetService()

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken1 = TestHelper.createWebAuthJwt(account = TestHelper.TEST_ACCOUNT)
    jwtToken1.clientName = "vibrant"
    sep31Service.postTransaction(
      jwtToken1,
      ownershipTestRequest(senderId = "generic-sender", receiverId = "shared-receiver-id"),
    )

    val secondSigningKey = "GAXLBAY4YSF6RRZTMV2CKS4NDVCMAYVKQGV3GNPUR2WWQVEFF6UYS4XZ"
    val jwtToken2 = TestHelper.createWebAuthJwt(account = secondSigningKey)
    jwtToken2.clientName = "vibrant"
    every {
      customerIdOwnerStore.verifyOrClaim(
        "shared-receiver-id",
        "vibrant:$secondSigningKey",
        null,
        true,
      )
    } returns false

    val ex: AnchorException = assertThrows {
      sep31Service.postTransaction(
        jwtToken2,
        ownershipTestRequest(senderId = "generic-sender", receiverId = "shared-receiver-id"),
      )
    }
    assertInstanceOf(SepNotAuthorizedException::class.java, ex)

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "shared-receiver-id",
        "vibrant:${TestHelper.TEST_ACCOUNT}",
        null,
        true,
      )
    }
    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "shared-receiver-id",
        "vibrant:$secondSigningKey",
        null,
        true,
      )
    }
  }

  @Test
  fun `test postTransaction claims and verifies a custodial client under the client name for every signing key`() {
    useQuotesNotSupportedAssetService()
    val secondSigningKey = "GAXLBAY4YSF6RRZTMV2CKS4NDVCMAYVKQGV3GNPUR2WWQVEFF6UYS4XZ"
    every { clientService.getClientConfigByName("vibrant") } returns
      CustodialClient.builder()
        .name("vibrant")
        .signingKeys(setOf(TestHelper.TEST_ACCOUNT, secondSigningKey))
        .build()
    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    for (account in listOf(TestHelper.TEST_ACCOUNT, secondSigningKey)) {
      val jwtToken = TestHelper.createWebAuthJwt(account = account)
      jwtToken.clientName = "vibrant"
      assertDoesNotThrow {
        sep31Service.postTransaction(
          jwtToken,
          ownershipTestRequest(senderId = "generic-sender", receiverId = "shared-receiver-id"),
        )
      }
    }

    verify(exactly = 2) {
      customerIdOwnerStore.verifyOrClaim("shared-receiver-id", "vibrant", null, false)
    }
    verify(exactly = 0) {
      customerIdOwnerStore.verifyOrClaim(any(), match { it.startsWith("vibrant:") }, any(), any())
    }
  }

  @Test
  fun `test postTransaction reconciles a legacy wallet-only key for the true owner via the callback`() {
    useNoSep12AssetService()
    every {
      customerIdOwnerStore.verifyOrClaim(
        "legacy-receiver-id",
        "vibrant:${TestHelper.TEST_ACCOUNT}",
        null,
        true,
      )
    } returns false
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse().apply { id = "legacy-receiver-id" }
    every { customerIdOwnerStore.getCreatorMemo("legacy-receiver-id") } returns null
    every {
      customerIdOwnerStore.reconcileLegacyKey(
        "legacy-receiver-id",
        "vibrant",
        null,
        "vibrant:${TestHelper.TEST_ACCOUNT}",
        null,
      )
    } returns true

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(account = TestHelper.TEST_ACCOUNT)
    jwtToken.clientName = "vibrant"

    assertDoesNotThrow {
      sep31Service.postTransaction(
        jwtToken,
        ownershipTestRequest(receiverId = "legacy-receiver-id")
      )
    }
  }

  @Test
  fun `test postTransaction keeps memo distinct per sub-user even when a client name resolves`() {
    useQuotesNotSupportedAssetService()

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val subUserA =
      TestHelper.createWebAuthJwt(
        account = TestHelper.TEST_ACCOUNT,
        accountMemo = TestHelper.TEST_MEMO,
      )
    subUserA.clientName = "vibrant"
    sep31Service.postTransaction(
      subUserA,
      ownershipTestRequest(senderId = "generic-sender", receiverId = "sub-user-a-id")
    )

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "sub-user-a-id",
        subUserA.ownerKey,
        TestHelper.TEST_MEMO,
        true,
      )
    }

    val subUserB = TestHelper.createMuxedWebAuthJwt(muxedId = 99L)
    subUserB.clientName = "vibrant"
    sep31Service.postTransaction(
      subUserB,
      ownershipTestRequest(senderId = "generic-sender", receiverId = "sub-user-b-id")
    )

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim("sub-user-b-id", subUserB.ownerKey, "99", true)
    }
    assertNotEquals(subUserA.ownerKey, subUserB.ownerKey)
  }

  private val custodialSecondKey = "GAXLBAY4YSF6RRZTMV2CKS4NDVCMAYVKQGV3GNPUR2WWQVEFF6UYS4XZ"

  // Runs postTransaction against the real ownership comparison (an in-memory store with the JDBC
  // store's semantics) so the tests assert who is refused instead of which argument was passed.
  private fun useInMemoryOwnerStore(): InMemoryCustomerIdOwnerStore {
    val store = InMemoryCustomerIdOwnerStore()
    sep31Service =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        DefaultAssetService.fromJsonContent(noSep12AssetJson),
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        store,
        customerIntegration,
        clientService,
      )
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(
        GetRateResponse.Rate.builder()
          .fee(
            FeeDetails("2", "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5")
          )
          .build()
      )
    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }
    every { clientService.getClientConfigByName("vibrant") } returns
      CustodialClient.builder()
        .name("vibrant")
        .signingKeys(setOf(TestHelper.TEST_ACCOUNT, custodialSecondKey))
        .build()
    return store
  }

  private fun clientToken(
    clientName: String,
    memo: String?,
    account: String = TestHelper.TEST_ACCOUNT,
  ) =
    TestHelper.createWebAuthJwt(account = account, accountMemo = memo).also {
      it.clientName = clientName
    }

  @Test
  fun `test postTransaction refuses a receiver_id owned by another end user of the same custodial client`() {
    val store = useInMemoryOwnerStore()
    store.verifyOrClaim("customer-b", "vibrant", "222", false)

    val ex: AnchorException = assertThrows {
      sep31Service.postTransaction(
        clientToken("vibrant", "111"),
        ownershipTestRequest(receiverId = "customer-b"),
      )
    }

    assertInstanceOf(SepNotAuthorizedException::class.java, ex)
    assertEquals("sender_id/receiver_id does not belong to the authenticated client", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction refuses a sender_id owned by another end user of the same custodial client`() {
    val store = useInMemoryOwnerStore()
    store.verifyOrClaim("customer-b", "vibrant", "222", false)

    val ex: AnchorException = assertThrows {
      sep31Service.postTransaction(
        clientToken("vibrant", "111"),
        ownershipTestRequest(senderId = "customer-b"),
      )
    }

    assertInstanceOf(SepNotAuthorizedException::class.java, ex)
    assertEquals("sender_id/receiver_id does not belong to the authenticated client", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction accepts a customer id owned by the same custodial end user under every signing key`() {
    val store = useInMemoryOwnerStore()
    store.verifyOrClaim("customer-b", "vibrant", "222", false)

    for (account in listOf(TestHelper.TEST_ACCOUNT, custodialSecondKey)) {
      assertDoesNotThrow {
        sep31Service.postTransaction(
          clientToken("vibrant", "222", account),
          ownershipTestRequest(receiverId = "customer-b"),
        )
      }
    }
  }

  @Test
  fun `test postTransaction refuses a custodial end user without a memo on a customer id owned under a memo`() {
    val store = useInMemoryOwnerStore()
    store.verifyOrClaim("customer-b", "vibrant", "222", false)

    assertThrows<SepNotAuthorizedException> {
      sep31Service.postTransaction(
        clientToken("vibrant", null),
        ownershipTestRequest(receiverId = "customer-b"),
      )
    }
  }

  @Test
  fun `test postTransaction accepts a custodial end user without a memo on a customer id it owns`() {
    val store = useInMemoryOwnerStore()
    store.verifyOrClaim("customer-c", "vibrant", null, false)

    assertDoesNotThrow {
      sep31Service.postTransaction(
        clientToken("vibrant", null),
        ownershipTestRequest(receiverId = "customer-c"),
      )
    }
  }

  @Test
  fun `test postTransaction accepts a custodial muxed end user on a customer id owned under its muxed id`() {
    val store = useInMemoryOwnerStore()
    store.verifyOrClaim("customer-m", "vibrant", "42", false)
    val muxedToken =
      TestHelper.createMuxedWebAuthJwt(muxedId = 42L).also { it.clientName = "vibrant" }

    assertDoesNotThrow {
      sep31Service.postTransaction(muxedToken, ownershipTestRequest(receiverId = "customer-m"))
    }
  }

  @Test
  fun `test postTransaction refuses a custodial caller on a customer id owned by another custodial client`() {
    val store = useInMemoryOwnerStore()
    every { clientService.getClientConfigByName("other") } returns
      CustodialClient.builder().name("other").signingKeys(setOf(TestHelper.TEST_ACCOUNT)).build()
    store.verifyOrClaim("customer-b", "vibrant", "222", false)

    assertThrows<SepNotAuthorizedException> {
      sep31Service.postTransaction(
        clientToken("other", "222"),
        ownershipTestRequest(receiverId = "customer-b"),
      )
    }
  }

  @Test
  fun `test postTransaction keeps accepting a customer id owned under a different memo for a non-custodial client`() {
    val store = useInMemoryOwnerStore()
    every { clientService.getClientConfigByName("wallet") } returns
      NonCustodialClient.builder().name("wallet").domains(setOf("wallet.org")).build()
    store.verifyOrClaim("customer-b", "wallet:${TestHelper.TEST_ACCOUNT}", "222", false)

    assertDoesNotThrow {
      sep31Service.postTransaction(
        clientToken("wallet", "111"),
        ownershipTestRequest(receiverId = "customer-b"),
      )
    }
  }

  @Test
  fun `test postTransaction keeps accepting a customer id owned under a different memo when the client registry fails`() {
    val store = useInMemoryOwnerStore()
    every { clientService.getClientConfigByName("vibrant") } throws RuntimeException("db down")
    store.verifyOrClaim("customer-b", "vibrant:${TestHelper.TEST_ACCOUNT}", "222", false)

    assertDoesNotThrow {
      sep31Service.postTransaction(
        clientToken("vibrant", "111"),
        ownershipTestRequest(receiverId = "customer-b"),
      )
    }
  }

  @Test
  fun `test postTransaction does not let a registry failure reach a custodial end user's customer id`() {
    val store = useInMemoryOwnerStore()
    every { clientService.getClientConfigByName("vibrant") } throws RuntimeException("db down")
    store.verifyOrClaim("customer-b", "vibrant", "222", false)

    assertThrows<SepNotAuthorizedException> {
      sep31Service.postTransaction(
        clientToken("vibrant", "111"),
        ownershipTestRequest(receiverId = "customer-b"),
      )
    }
  }

  @Test
  fun `test postTransaction decides key and memo rule from one registry lookup`() {
    val store = useInMemoryOwnerStore()
    store.verifyOrClaim("customer-b", "vibrant", "222", false)
    // The registry answers the first lookup and fails afterwards.
    every { clientService.getClientConfigByName("vibrant") } returnsMany
      listOf(
        CustodialClient.builder()
          .name("vibrant")
          .signingKeys(setOf(TestHelper.TEST_ACCOUNT))
          .build()
      ) andThenThrows
      RuntimeException("db down")

    assertThrows<SepNotAuthorizedException> {
      sep31Service.postTransaction(
        clientToken("vibrant", "111"),
        ownershipTestRequest(receiverId = "customer-b"),
      )
    }
  }

  @Test
  fun `test postTransaction skips ownership check when sender_id and receiver_id are absent and KYC is not required`() {
    useNoSep12AssetService()
    val postTxRequest = ownershipTestRequest()

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    verify(exactly = 0) { customerIdOwnerStore.verifyOrClaim(any(), any(), any(), any()) }
    verify(exactly = 0) { customerIntegration.getCustomer(any()) }
  }

  @Test
  fun `test postTransaction verifies a legacy customer id against the callback before claiming it`() {
    useNoSep12AssetService()
    every { customerIdOwnerStore.isClaimed("legacy-receiver-id") } returns false
    val legacyCustomer = GetCustomerResponse()
    legacyCustomer.id = "legacy-receiver-id"
    every { customerIntegration.getCustomer(any()) } returns legacyCustomer

    val postTxRequest = ownershipTestRequest(receiverId = "legacy-receiver-id")
    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "legacy-receiver-id",
        TestHelper.TEST_ACCOUNT,
        TestHelper.TEST_MEMO,
        true,
      )
    }
  }

  @Test
  fun `test postTransaction fails closed for an unclaimed customer id the caller cannot verify via the callback`() {
    useNoSep12AssetService()
    every { customerIdOwnerStore.isClaimed("victim-legacy-id") } returns false
    every { customerIntegration.getCustomer(any()) } returns null

    val postTxRequest = ownershipTestRequest(receiverId = "victim-legacy-id")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(SepNotAuthorizedException::class.java, ex)

    verify(exactly = 0) { customerIdOwnerStore.verifyOrClaim(any(), any(), any(), any()) }
  }

  @Test
  fun `test postTransaction stores the sending anchor's requested refund memo`() {
    useNoSep12AssetService()
    val postTxRequest =
      ownershipTestRequest().apply {
        refundMemo = "my-refund-memo"
        refundMemoType = "text"
      }

    val txnSlot = slot<Sep31Transaction>()
    every { txnStore.save(capture(txnSlot)) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals("my-refund-memo", txnSlot.captured.refundMemo)
    assertEquals("text", txnSlot.captured.refundMemoType)
  }

  @Test
  fun `test postTransaction carries the fee breakdown through the no-quote path`() {
    useNoSep12AssetService()
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(
        GetRateResponse.Rate.builder()
          .fee(
            FeeDetails(
              "2",
              "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
              listOf(FeeDescription("Sell fee", null, "2"))
            )
          )
          .build()
      )
    val postTxRequest = ownershipTestRequest()

    val txnSlot = slot<Sep31Transaction>()
    every { txnStore.save(capture(txnSlot)) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals(listOf(FeeDescription("Sell fee", null, "2")), txnSlot.captured.feeDetails.details)
  }

  // HackerOne #4267842: fields.transaction is stored in a JSON column parsed on every load of the
  // row, so a 1 MiB value of 0x01 (6 MB once escaped) cost 43.8 MiB per GET of that row.
  @Test
  fun `test postTransaction refuses a 1 MiB fields value before any callback or store write`() {
    useNoSep12AssetService()
    val postTxRequest =
      ownershipTestRequest().apply {
        fields = Sep31TxnFields(hashMapOf("receiver_account_number" to "\u0001".repeat(1_048_576)))
      }
    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val refuse = {
      assertThrows<BadRequestException> { sep31Service.postTransaction(jwtToken, postTxRequest) }
    }
    refuse() // loads the classes on the path, so the measured call counts only the request

    var ex: BadRequestException? = null
    val allocated = allocatedBytes { ex = refuse() }

    assertEquals(
      "fields.transaction value for [receiver_account_number] exceeds 1024 characters",
      ex!!.message,
    )
    assertTrue(allocated < 1024 * 1024, "allocated $allocated bytes")
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { rateIntegration.getRate(any()) }
    verify(exactly = 0) { customerIntegration.getCustomer(any()) }
  }

  // HackerOne #4287827: a NUL in a stored value cannot be updated under the jsonb binding.
  @Test
  fun `test postTransaction refuses a fields value holding a NUL before any callback or store write`() {
    useNoSep12AssetService()
    val postTxRequest =
      ownershipTestRequest().apply {
        fields = Sep31TxnFields(hashMapOf("receiver_account_number" to "123\u0000456"))
      }
    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex =
      assertThrows<BadRequestException> { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals(
      "fields.transaction value for [receiver_account_number] contains a NUL character",
      ex.message,
    )
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { rateIntegration.getRate(any()) }
    verify(exactly = 0) { customerIntegration.getCustomer(any()) }
  }

  @Test
  fun `test postTransaction stores a fields value of exactly 1024 characters unchanged`() {
    useNoSep12AssetService()
    val value = "1".repeat(1024)
    val postTxRequest =
      ownershipTestRequest().apply {
        fields = Sep31TxnFields(hashMapOf("receiver_account_number" to value))
      }
    val txnSlot = slot<Sep31Transaction>()
    every { txnStore.save(capture(txnSlot)) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals(value, txnSlot.captured.fields["receiver_account_number"])
  }

  @Test
  fun `test postTransaction refuses a fields value of 1025 characters`() {
    useNoSep12AssetService()
    val postTxRequest =
      ownershipTestRequest().apply {
        fields = Sep31TxnFields(hashMapOf("receiver_account_number" to "1".repeat(1025)))
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex =
      assertThrows<BadRequestException> { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals(
      "fields.transaction value for [receiver_account_number] exceeds 1024 characters",
      ex.message,
    )
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction accepts fields whose keys and values add up to exactly 8192 characters`() {
    val fields = fieldsOfTotalLength(8192)
    useNoSep12AssetService(noSep12AssetJsonAdvertising(fields.keys))
    val postTxRequest = ownershipTestRequest().apply { this.fields = Sep31TxnFields(fields) }
    val txnSlot = slot<Sep31Transaction>()
    every { txnStore.save(capture(txnSlot)) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals(fields, txnSlot.captured.fields)
  }

  @Test
  fun `test postTransaction refuses fields whose keys and values add up to 8193 characters`() {
    val fields = fieldsOfTotalLength(8193)
    useNoSep12AssetService(noSep12AssetJsonAdvertising(fields.keys))
    val postTxRequest = ownershipTestRequest().apply { this.fields = Sep31TxnFields(fields) }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex =
      assertThrows<BadRequestException> { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals("fields.transaction exceeds 8192 characters in total", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction refuses 1 MiB of short fields keys with short values`() {
    useNoSep12AssetService()
    val fields = LinkedHashMap<String, String>()
    var i = 0
    while (fields.size * 20 < 1_048_576) fields["k%09d".format(i++)] = "v".repeat(10)
    val postTxRequest = ownershipTestRequest().apply { this.fields = Sep31TxnFields(fields) }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex =
      assertThrows<BadRequestException> { sep31Service.postTransaction(jwtToken, postTxRequest) }

    // None of these keys is advertised, so the key check refuses the first one before the size
    // limit is reached; the size limit on advertised keys is covered by the 8192/8193 tests.
    assertEquals("[k000000000] is not an expected field", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { rateIntegration.getRate(any()) }
  }

  /** A map whose key lengths and value lengths add up to [total], every value within 1024. */
  private fun fieldsOfTotalLength(total: Int): HashMap<String, String> {
    val fields = HashMap<String, String>()
    var remaining = total
    var i = 0
    while (remaining > 1024) {
      fields["f%03d".format(i++)] = "v".repeat(1020)
      remaining -= 1024
    }
    fields["z"] = "v".repeat(remaining - 1)
    assertEquals(total, fields.entries.sumOf { it.key.length + it.value.length })
    return fields
  }

  private fun allocatedBytes(block: () -> Unit): Long {
    val mx =
      java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
    org.junit.jupiter.api.Assumptions.assumeTrue(mx != null && mx.isThreadAllocatedMemorySupported)
    mx!!.isThreadAllocatedMemoryEnabled = true
    val id = Thread.currentThread().id
    val before = mx.getThreadAllocatedBytes(id)
    block()
    return mx.getThreadAllocatedBytes(id) - before
  }

  @Test
  fun `test postTransaction rejects a refund memo without a refund memo type`() {
    useNoSep12AssetService()
    val postTxRequest = ownershipTestRequest().apply { refundMemo = "my-refund-memo" }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex =
      assertThrows<SepValidationException> { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals(
      "refund_memo and refund_memo_type must both be specified or both be omitted",
      ex.message
    )
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction rejects an unsupported refund memo type as a 400`() {
    useNoSep12AssetService()
    val postTxRequest =
      ownershipTestRequest().apply {
        refundMemo = "my-refund-memo"
        refundMemoType = "return"
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex =
      assertThrows<SepValidationException> { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertTrue(ex.message!!.contains("Invalid refund_memo/refund_memo_type"))
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction rejects a malformed hash refund memo as a 400`() {
    useNoSep12AssetService()
    val postTxRequest =
      ownershipTestRequest().apply {
        refundMemo = "not-valid-base64!!"
        refundMemoType = "hash"
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex =
      assertThrows<SepValidationException> { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertTrue(ex.message!!.contains("Invalid refund_memo/refund_memo_type"))
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction rejects a refund memo type without a refund memo`() {
    useNoSep12AssetService()
    val postTxRequest = ownershipTestRequest().apply { refundMemoType = "text" }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex =
      assertThrows<SepValidationException> { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals(
      "refund_memo and refund_memo_type must both be specified or both be omitted",
      ex.message
    )
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction rejects a missing sender_id when the asset requires SEP-12 KYC for senders`() {
    useQuotesNotSupportedAssetService()
    val postTxRequest = ownershipTestRequest()

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertInstanceOf(Sep31CustomerInfoNeededException::class.java, ex)
    assertEquals("sep31-sender", (ex as Sep31CustomerInfoNeededException).type)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction verifies a legacy customer id against the callback using the base account for a muxed caller`() {
    useNoSep12AssetService()
    every { customerIdOwnerStore.isClaimed("legacy-receiver-id") } returns false
    val legacyCustomer = GetCustomerResponse()
    legacyCustomer.id = "legacy-receiver-id"
    val getCustomerRequestSlot = slot<GetCustomerRequest>()
    every { customerIntegration.getCustomer(capture(getCustomerRequestSlot)) } returns
      legacyCustomer

    val postTxRequest = ownershipTestRequest(receiverId = "legacy-receiver-id")
    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createMuxedWebAuthJwt(muxedId = 42L)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertEquals(TestHelper.TEST_ACCOUNT, getCustomerRequestSlot.captured.account)
    assertEquals("42", getCustomerRequestSlot.captured.memo)
    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "legacy-receiver-id",
        jwtToken.ownerAccount,
        "42",
        true,
      )
    }
  }

  @Test
  fun `test postTransaction rejects a missing receiver_id when the asset requires SEP-12 KYC for receivers`() {
    useQuotesNotSupportedAssetService()
    val postTxRequest = ownershipTestRequest(senderId = "sender-accepted")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertInstanceOf(Sep31CustomerInfoNeededException::class.java, ex)
    assertEquals("sep31-receiver", (ex as Sep31CustomerInfoNeededException).type)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction rejects when sender_id needs more SEP-12 info`() {
    useQuotesNotSupportedAssetService()
    every { customerIntegration.getCustomer(match { it.id == "sender-needs-info" }) } returns
      GetCustomerResponse.builder().status(Sep12Status.NEEDS_INFO.getName()).build()
    val postTxRequest = ownershipTestRequest(senderId = "sender-needs-info")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertInstanceOf(Sep31CustomerInfoNeededException::class.java, ex)
    assertEquals("sep31-sender", (ex as Sep31CustomerInfoNeededException).type)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction rejects when receiver_id needs more SEP-12 info`() {
    useQuotesNotSupportedAssetService()
    every { customerIntegration.getCustomer(match { it.id == "receiver-needs-info" }) } returns
      GetCustomerResponse.builder().status(Sep12Status.NEEDS_INFO.getName()).build()
    val postTxRequest =
      ownershipTestRequest(senderId = "generic-sender", receiverId = "receiver-needs-info")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertInstanceOf(Sep31CustomerInfoNeededException::class.java, ex)
    assertEquals("sep31-receiver", (ex as Sep31CustomerInfoNeededException).type)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction rejects a customer with a REJECTED SEP-12 KYC status`() {
    useQuotesNotSupportedAssetService()
    every { customerIntegration.getCustomer(match { it.id == "receiver-rejected" }) } returns
      GetCustomerResponse.builder().status(Sep12Status.REJECTED.getName()).build()
    val postTxRequest =
      ownershipTestRequest(senderId = "generic-sender", receiverId = "receiver-rejected")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertInstanceOf(SepNotAuthorizedException::class.java, ex)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction allows a customer with a PROCESSING SEP-12 KYC status`() {
    useQuotesNotSupportedAssetService()
    every { customerIntegration.getCustomer(match { it.id == "receiver-processing" }) } returns
      GetCustomerResponse.builder().status(Sep12Status.PROCESSING.getName()).build()
    val postTxRequest =
      ownershipTestRequest(senderId = "generic-sender", receiverId = "receiver-processing")

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }
  }

  @Test
  fun `test postTransaction succeeds and queries SEP-12 with the right id and type when KYC is accepted`() {
    useQuotesNotSupportedAssetService()
    val postTxRequest =
      ownershipTestRequest(senderId = "sender-accepted", receiverId = "receiver-accepted")

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    verify(exactly = 1) {
      customerIntegration.getCustomer(
        match { it.id == "sender-accepted" && it.type == "sep31-sender" }
      )
    }
    verify(exactly = 1) {
      customerIntegration.getCustomer(
        match { it.id == "receiver-accepted" && it.type == "sep31-receiver" }
      )
    }
  }

  @Test
  fun `test postTransaction fails closed when the callback returns a different customer id`() {
    useNoSep12AssetService()
    every { customerIdOwnerStore.isClaimed("victim-legacy-id") } returns false
    val someoneElsesCustomer = GetCustomerResponse()
    someoneElsesCustomer.id = "unrelated-customer-id"
    every { customerIntegration.getCustomer(any()) } returns someoneElsesCustomer

    val postTxRequest = ownershipTestRequest(receiverId = "victim-legacy-id")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(SepNotAuthorizedException::class.java, ex)
    verify(exactly = 0) { customerIdOwnerStore.verifyOrClaim(any(), any(), any(), any()) }
  }

  @Test
  fun `test postTransaction does not query SEP-12 for a customer_id it doesn't own`() {
    useQuotesNotSupportedAssetService()
    every { customerIdOwnerStore.verifyOrClaim("victim-customer-id", any(), any(), any()) } returns
      false
    val postTxRequest =
      ownershipTestRequest(senderId = "generic-sender", receiverId = "victim-customer-id")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertInstanceOf(SepNotAuthorizedException::class.java, ex)
    verify(exactly = 0) { customerIntegration.getCustomer(match { it.id == "victim-customer-id" }) }
  }

  @Test
  fun `test postTransaction rejects with customer_info_needed when the referenced customer does not exist`() {
    useQuotesNotSupportedAssetService()
    every { customerIntegration.getCustomer(match { it.id == "fabricated-customer-id" }) } throws
      NotFoundException("customer not found")
    val postTxRequest =
      ownershipTestRequest(senderId = "generic-sender", receiverId = "fabricated-customer-id")

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }

    assertInstanceOf(Sep31CustomerInfoNeededException::class.java, ex)
    assertEquals("sep31-receiver", (ex as Sep31CustomerInfoNeededException).type)
    verify(exactly = 0) { txnStore.save(any()) }
  }

  @Test
  fun `test postTransaction claims a customer_id registered under a different identity than the caller`() {
    // A common sending-anchor pattern: a sending anchor
    // registers a sender and a receiver customer via SEP-12 under the same Stellar account but
    // different memos, then calls POST /transactions authenticated as just one of those memos.
    // The receiver is already claimed under its own memo by then (Sep12Service claims any new
    // customer, not just sep31-typed ones), so this exercises the ignoreMemo=true ownership
    // check rather than a fresh claim -- same account, different memo, still allowed for
    // Sep31Service specifically. KYC is still checked by id regardless.
    useQuotesNotSupportedAssetService()
    every { customerIdOwnerStore.isClaimed("receiver-under-other-memo") } returns true
    val postTxRequest =
      ownershipTestRequest(senderId = "generic-sender", receiverId = "receiver-under-other-memo")

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "receiver-under-other-memo",
        TestHelper.TEST_ACCOUNT,
        TestHelper.TEST_MEMO,
        true,
      )
    }
    verify(exactly = 1) {
      customerIntegration.getCustomer(
        match { it.id == "receiver-under-other-memo" && it.type == "sep31-receiver" }
      )
    }
  }

  @Test
  fun `test postTransaction skips SEP-12 KYC status check when the asset does not advertise sep12 for that role`() {
    useNoSep12AssetService()
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().status(Sep12Status.NEEDS_INFO.getName()).build()
    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    val postTxRequest = ownershipTestRequest(receiverId = "needs-info-but-not-required")
    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)

    assertDoesNotThrow { sep31Service.postTransaction(jwtToken, postTxRequest) }

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim("needs-info-but-not-required", any(), any(), any())
    }
    verify(exactly = 0) { customerIntegration.getCustomer(any()) }
  }

  @Test
  fun `test preValidateQuote rejects already-bound quote`() {
    val tomorrow = Instant.now().plus(1, ChronoUnit.DAYS)
    val boundQuote =
      PojoSep38Quote().apply {
        creatorAccountId = TestHelper.TEST_ACCOUNT
        creatorMemo = TestHelper.TEST_MEMO
        creatorMemoType = "id"
        id = "bound-quote-id"
        sellAsset = stellarUSDC
        sellAmount = "100"
        buyAsset = stellarJPYC
        buyAmount = "12500"
        expiresAt = tomorrow
        fee = FeeDetails("10", stellarUSDC)
        transactionId = "already-used-txn"
        creatorAccountId = TestHelper.TEST_ACCOUNT
        creatorMemo = TestHelper.TEST_MEMO
        creatorMemoType = "id"
      }
    every { quoteStore.findByQuoteId("bound-quote-id") } returns boundQuote

    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.amount = "100"
    postTxRequest.assetCode = "USDC"
    postTxRequest.assetIssuer = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    postTxRequest.quoteId = "bound-quote-id"
    postTxRequest.fundingMethod = "SEPA"
    postTxRequest.fields =
      Sep31TxnFields(
        hashMapOf(
          "receiver_account_number" to "1",
          "type" to "SWIFT",
          "receiver_routing_number" to "1"
        )
      )

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex = assertThrows<AnchorException> { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test POST transaction atomic bind failure rejects second use`() {
    val tomorrow = Instant.now().plus(1, ChronoUnit.DAYS)
    val quoteId = "race-quote-id"
    val freshQuote =
      PojoSep38Quote().apply {
        creatorAccountId = TestHelper.TEST_ACCOUNT
        creatorMemo = TestHelper.TEST_MEMO
        creatorMemoType = "id"
        id = quoteId
        sellAsset = stellarUSDC
        sellAmount = "100"
        buyAsset = stellarJPYC
        buyAmount = "12500"
        expiresAt = tomorrow
        fee = FeeDetails("10", stellarUSDC)
        creatorAccountId = TestHelper.TEST_ACCOUNT
        creatorMemo = TestHelper.TEST_MEMO
        creatorMemoType = "id"
      }
    every { quoteStore.findByQuoteId(quoteId) } returns freshQuote
    every { exchangeAmountsCalculator.bindQuoteToTransaction(quoteId, any()) } throws
      BadRequestException("quote(id=$quoteId) has already been used")

    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.amount = "100"
    postTxRequest.assetCode = "USDC"
    postTxRequest.assetIssuer = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    postTxRequest.quoteId = quoteId
    postTxRequest.fundingMethod = "SEPA"
    postTxRequest.fields =
      Sep31TxnFields(
        hashMapOf(
          "receiver_account_number" to "1",
          "type" to "SWIFT",
          "receiver_routing_number" to "1"
        )
      )

    val mockCustomer = GetCustomerResponse()
    mockCustomer.status = Sep12Status.ACCEPTED.name
    every { customerIntegration.getCustomer(any()) } returns mockCustomer
    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "TXN-RACE" }
      }

    val jwtToken = TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO)
    val ex = assertThrows<AnchorException> { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assert(ex.message!!.contains("has already been used"))
  }

  @Test
  fun `test POST transaction without quote and quote is required`() {
    Context.get().asset = asset
    val senderId = "d2bd1412-e2f6-4047-ad70-a1a2f133b25c"
    val receiverId = "137938d4-43a7-4252-a452-842adcee474c"
    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.amount = "100"
    postTxRequest.assetCode = "USDC"
    postTxRequest.assetIssuer = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    postTxRequest.senderId = senderId
    postTxRequest.receiverId = receiverId
    postTxRequest.fundingMethod = "SEPA"
    postTxRequest.fields =
      Sep31TxnFields(
        hashMapOf(
          "receiver_account_number" to "1",
          "type" to "1",
          "receiver_routing_number" to "SWIFT",
        )
      )

    // Make sure we can get the sender and receiver customers
    val mockCustomer = GetCustomerResponse()
    mockCustomer.status = Sep12Status.ACCEPTED.name
    every { customerIntegration.getCustomer(any()) } returns mockCustomer

    // POST transaction
    val jwtToken = TestHelper.createWebAuthJwt()
    val ex: AnchorException = assertThrows { sep31Service.postTransaction(jwtToken, postTxRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("quotes_required is set to true; quote id cannot be empty", ex.message)
  }

  @Test
  fun `test post transaction when quote is not supported`() {
    every { sep31DepositInfoGenerator.generate(any()) } returns
      SepDepositInfo(
        "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
        "123456",
      )

    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().id = "ABC-123"
        firstArg()
      }

    val assetServiceQuotesNotSupported: AssetService =
      DefaultAssetService.fromJsonResource("test_assets.json.quotes_not_supported")
    sep31Service =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        assetServiceQuotesNotSupported,
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )

    val senderId = "d2bd1412-e2f6-4047-ad70-a1a2f133b25c"
    val receiverId = "137938d4-43a7-4252-a452-842adcee474c"
    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.amount = "100"
    postTxRequest.assetCode = "USDC"
    postTxRequest.assetIssuer = "GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5"
    postTxRequest.senderId = senderId
    postTxRequest.receiverId = receiverId
    postTxRequest.fundingMethod = "SEPA"
    postTxRequest.fields =
      Sep31TxnFields(
        hashMapOf(
          "receiver_account_number" to "1",
          "type" to "1",
          "receiver_routing_number" to "SWIFT",
        )
      )

    // Provide fee response.
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(
        GetRateResponse.Rate.builder()
          .fee(
            FeeDetails("2", "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5")
          )
          .build()
      )

    // Make sure we can get the sender and receiver customers
    val mockCustomer = GetCustomerResponse()
    mockCustomer.status = Sep12Status.ACCEPTED.name
    every { customerIntegration.getCustomer(any()) } returns mockCustomer

    // POST transaction
    val jwtToken = TestHelper.createWebAuthJwt()
    var gotResponse: Sep31PostTransactionResponse? = null
    assertDoesNotThrow { gotResponse = sep31Service.postTransaction(jwtToken, postTxRequest) }

    val wantResponse = Sep31PostTransactionResponse.builder().id(gotResponse!!.id).build()
    assertEquals(wantResponse, gotResponse)
  }

  private val jpycJson =
    """
      {"enabled":true,"quotes_supported":true,"quotes_required":true,"min_amount":1,"max_amount":1000000,"funding_methods":["SEPA","SWIFT"]}
    """
      .trimIndent()

  private val usdcJson =
    """
    {
      "enabled":true,
      "quotes_supported":true,
      "quotes_required":true,
      "min_amount":1,
      "max_amount":1000000,
      "funding_methods":["SEPA","SWIFT"],
      "fields": {
        "transaction": {
          "receiver_account_number": {"description": "bank account number of the destination", "optional": false},
          "type": {"description": "type of deposit to make", "choices": ["SEPA", "SWIFT"], "optional": false},
          "receiver_routing_number": {"description": "routing number of the destination bank account", "optional": false},
          "receiver_phone_number": {"description": "phone number of the receiver", "optional": true}
        }
      }
    }
  """
      .trimIndent()

  @Test
  fun `test INFO response`() {
    val info = sep31Service.info
    val gotJpyc = info.receive["JPYC"]!!
    val gotUsdc = info.receive["USDC"]!!

    val wantJpyc = gson.fromJson(jpycJson, Sep31InfoResponse.AssetResponse::class.java)
    val wantUsdc = gson.fromJson(usdcJson, Sep31InfoResponse.AssetResponse::class.java)

    assertEquals(wantJpyc, gotJpyc)
    assertEquals(wantUsdc, gotUsdc)
  }

  @Test
  fun `test INFO response advertises sep12 when the asset configures it`() {
    val withSep12AssetJson =
      """
      {
        "items": [
          {
            "id": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
            "distribution_account": "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
            "significant_decimals": 2,
            "sep31": {
              "enabled": true,
              "receive": {"min_amount": 1, "max_amount": 1000000, "methods": ["SEPA", "SWIFT"]},
              "quotes_supported": false,
              "quotes_required": false,
              "sep12": {
                "sender": {"description": "the sender's KYC information"},
                "receiver": {"description": "the receiver's KYC information"}
              }
            }
          }
        ]
      }
      """
        .trimIndent()
    val infoOnlyService =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        DefaultAssetService.fromJsonContent(withSep12AssetJson),
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )

    val sep12 = infoOnlyService.info.receive["USDC"]!!.sep12
    assertEquals("the sender's KYC information", sep12.sender.types["sep31-sender"]!!.description)
    assertEquals(
      "the receiver's KYC information",
      sep12.receiver.types["sep31-receiver"]!!.description
    )
  }

  @Test
  fun `test INFO response advertises fields when the asset configures it`() {
    val withFieldsAssetJson =
      """
      {
        "items": [
          {
            "id": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
            "distribution_account": "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
            "significant_decimals": 2,
            "sep31": {
              "enabled": true,
              "receive": {"min_amount": 1, "max_amount": 1000000, "methods": ["SEPA", "SWIFT"]},
              "quotes_supported": false,
              "quotes_required": false,
              "fields": {
                "transaction": {
                  "receiver_account_number": {
                    "description": "Bank account number of the receiver.",
                    "optional": false
                  }
                }
              }
            }
          }
        ]
      }
      """
        .trimIndent()
    val infoOnlyService =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        DefaultAssetService.fromJsonContent(withFieldsAssetJson),
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )

    val fields = infoOnlyService.info.receive["USDC"]!!.fields
    assertEquals(setOf("receiver_account_number"), fields.transaction.keys)
    val field = fields.transaction["receiver_account_number"]!!
    assertEquals("Bank account number of the receiver.", field.description)
    assertFalse(field.isOptional)
  }

  @Test
  fun `test INFO response omits fields when the asset doesn't configure it`() {
    assertNull(sep31Service.info.receive["JPYC"]!!.fields)
  }

  @Test
  fun `test asset config silently drops a null field definition instead of crashing`() {
    // A bare "receiver_account_number:" in YAML (or a literal JSON null) deserializes to a null
    // map value, but DefaultAssetService's internal round-trip (raw Map -> gson.toJson ->
    // JsonObject -> gson.toJson -> StellarAssetInfo) uses a default (non-serializeNulls) Gson,
    // which drops null map entries when re-serializing -- confirmed by reproducing the exact
    // pipeline standalone. So a null field entry never reaches AssetValidator or Sep31Service at
    // all: it's silently absent from the loaded config rather than rejected at startup or causing
    // an NPE. This is a pre-existing quirk of the shared parsing pipeline (affects any Map-valued
    // asset config, not unique to `fields`); documenting the actual behavior here rather than
    // fixing the broader pipeline, which is outside this field-validation work's scope.
    val nullFieldDefinitionJson =
      """
      {
        "items": [
          {
            "id": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
            "distribution_account": "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
            "significant_decimals": 2,
            "sep31": {
              "enabled": true,
              "receive": {"min_amount": 1, "max_amount": 1000000, "methods": ["SEPA", "SWIFT"]},
              "quotes_supported": false,
              "quotes_required": false,
              "fields": {
                "transaction": {
                  "receiver_account_number": null
                }
              }
            }
          }
        ]
      }
      """
        .trimIndent()

    val nullFieldAssetService = DefaultAssetService.fromJsonContent(nullFieldDefinitionJson)
    val fields = nullFieldAssetService.getAssets().first().sep31.fields
    assertTrue(fields == null || fields.transaction.isEmpty())
  }

  @Test
  fun `test asset config rejects a blank field description`() {
    val blankFieldDescriptionJson =
      """
      {
        "items": [
          {
            "id": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
            "distribution_account": "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
            "significant_decimals": 2,
            "sep31": {
              "enabled": true,
              "receive": {"min_amount": 1, "max_amount": 1000000, "methods": ["SEPA", "SWIFT"]},
              "quotes_supported": false,
              "quotes_required": false,
              "fields": {
                "transaction": {
                  "receiver_account_number": {"optional": false}
                }
              }
            }
          }
        ]
      }
      """
        .trimIndent()

    assertThrows<InvalidConfigException> {
      DefaultAssetService.fromJsonContent(blankFieldDescriptionJson)
    }
  }

  @Test
  fun `test asset config rejects a blank sep12 description`() {
    val blankSep12DescriptionJson =
      """
      {
        "items": [
          {
            "id": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
            "distribution_account": "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
            "significant_decimals": 2,
            "sep31": {
              "enabled": true,
              "receive": {"min_amount": 1, "max_amount": 1000000, "methods": ["SEPA", "SWIFT"]},
              "quotes_supported": false,
              "quotes_required": false,
              "sep12": {
                "sender": {}
              }
            }
          }
        ]
      }
      """
        .trimIndent()

    assertThrows<InvalidConfigException> {
      DefaultAssetService.fromJsonContent(blankSep12DescriptionJson)
    }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `test validate required fields`() {
    every { Log.getLogger() } returns logger
    val loggedLines = mutableListOf<String>()
    every { logger.isInfoEnabled } returns true
    every { logger.info(capture(loggedLines)) } answers {}

    Context.reset()
    request.requestClientIpAddress = "203.0.113.7"
    Context.get().request = request
    val ex1 = assertThrows<BadRequestException> { sep31Service.validateRequiredFields() }
    assertEquals("Missing asset information.", ex1.message)

    val assetInfo = assetService.getAsset("USDC") as StellarAssetInfo
    val originalId = assetInfo.id
    Context.get().asset = assetInfo
    assetInfo.id = "stellar:BAD:issuer"
    val ex2 = assertThrows<BadRequestException> { sep31Service.validateRequiredFields() }
    assertEquals("Asset [BAD] has no fields definition", ex2.message)

    assetInfo.id = originalId
    val ex3 = assertThrows<BadRequestException> { sep31Service.validateRequiredFields() }
    assertEquals("'fields' field must have one 'transaction' field", ex3.message)

    // USDC's config (test_assets.json) marks receiver_routing_number/receiver_account_number/type
    // as required -- /info advertises that, so it must actually be enforced here. A missing
    // required field must surface as the SEP-31 transaction_info_needed contract, not a plain
    // BadRequestException, so sending anchors can discover what to add before retrying.
    Context.get().transactionFields = mapOf("receiver_routing_number" to "123", "type" to "SWIFT")
    val ex4 = assertThrows<Sep31MissingFieldException> { sep31Service.validateRequiredFields() }
    assertEquals(setOf("receiver_account_number"), ex4.missingFields.transaction.keys)
    assertEquals(
      "bank account number of the destination",
      ex4.missingFields.transaction["receiver_account_number"]!!.description,
    )

    // A whitespace-only value must not satisfy a required field either.
    Context.get().transactionFields =
      mapOf(
        "receiver_routing_number" to "123",
        "receiver_account_number" to "   ",
        "type" to "SWIFT",
      )
    val ex5 = assertThrows<Sep31MissingFieldException> { sep31Service.validateRequiredFields() }
    assertEquals(setOf("receiver_account_number"), ex5.missingFields.transaction.keys)

    // Every missing field must be reported together, not just the first one encountered.
    Context.get().transactionFields = mapOf("receiver_routing_number" to "123")
    val ex6 = assertThrows<Sep31MissingFieldException> { sep31Service.validateRequiredFields() }
    assertEquals(setOf("receiver_account_number", "type"), ex6.missingFields.transaction.keys)

    Context.get().transactionFields =
      mapOf(
        "receiver_routing_number" to "123",
        "receiver_account_number" to "456",
        "type" to "SWIFT"
      )
    assertDoesNotThrow { sep31Service.validateRequiredFields() }

    // ANCHOR-1395 (HackerOne #4107899): every failure path above logs the request at INFO; none
    // of them may carry the client IP or the deprecated bank/routing fields. The field *names*
    // ("receiver_account_number" etc.) legitimately still appear via `missingFields.keySet()` on
    // the last path (ex4-ex6) -- that is the schema label, not submitted data -- so the exclusion
    // is checked by the absence of the serialized `fields`/`requestClientIpAddress` keys and the
    // IP's literal value, not by the field names.
    assertTrue(loggedLines.isNotEmpty())
    val allLogged = loggedLines.joinToString("\n")
    assertFalse(allLogged.contains("203.0.113.7"))
    assertFalse(allLogged.contains("requestClientIpAddress"))
    assertFalse(allLogged.contains("\"transaction\""))
    assertTrue(allLogged.contains(request.assetCode))
  }

  // ANCHOR-1624 (HackerOne #4265236): LOGV-10, 11, 12 and LOGV-03 on the four failing validations.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test validate required fields logs a bounded view of the request on each failure`() {
    every { Log.getLogger() } returns logger
    val loggedLines = mutableListOf<String>()
    every { logger.isInfoEnabled } returns true
    every { logger.info(capture(loggedLines)) } answers {}
    val reporterValue = controlChars(1_047_000)
    assertEquals(1_047_000, reporterValue.length)
    val cut = "\\u0001".repeat(200) + "...(length 1047000)"
    val view = """{"values":{"amount":"500","asset_code":"USDC","destination_asset":"$cut"}}"""

    Context.reset()
    request.senderId = "SENDER-SENTINEL-7f3a"
    request.receiverId = "RECEIVER-SENTINEL-91c2"
    request.destinationAsset = reporterValue
    Context.get().request = request
    assertThrows<BadRequestException> { sep31Service.validateRequiredFields() }

    val assetInfo = assetService.getAsset("USDC") as StellarAssetInfo
    val originalId = assetInfo.id
    Context.get().asset = assetInfo
    assetInfo.id = "stellar:BAD:issuer"
    assertThrows<BadRequestException> { sep31Service.validateRequiredFields() }

    assetInfo.id = originalId
    assertThrows<BadRequestException> { sep31Service.validateRequiredFields() }

    Context.get().transactionFields = mapOf("receiver_routing_number" to "123", "type" to "SWIFT")
    assertThrows<Sep31MissingFieldException> { sep31Service.validateRequiredFields() }

    assertEquals(
      listOf(
        "Missing asset information for request:$view",
        "Asset has no fields definition for request:$view",
        "'fields' field must have one 'transaction' field for request:$view",
        """Missing required transaction fields for request:{"missingFields":["receiver_account_number"],"request":$view}""",
      ),
      loggedLines,
    )
    for (line in loggedLines) {
      assertFalse(line.contains("SENDER-SENTINEL-7f3a"))
      assertFalse(line.contains("RECEIVER-SENTINEL-91c2"))
      assertTrue(line.length < 12_000, "line of ${line.length} chars")
    }
  }

  // LOGV-13: the PATCH flow reaches validateRequiredFields with no request in the context.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test validate required fields logs an empty view when the context has no request`() {
    every { Log.getLogger() } returns logger
    val loggedLines = mutableListOf<String>()
    every { logger.isInfoEnabled } returns true
    every { logger.info(capture(loggedLines)) } answers {}

    Context.reset()
    assertNull(Context.get().request)
    val ex1 = assertThrows<BadRequestException> { sep31Service.validateRequiredFields() }
    assertEquals("Missing asset information.", ex1.message)

    Context.get().asset = assetService.getAsset("USDC") as StellarAssetInfo
    Context.get().transactionFields = mapOf("receiver_routing_number" to "123", "type" to "SWIFT")
    val ex2 = assertThrows<Sep31MissingFieldException> { sep31Service.validateRequiredFields() }
    assertEquals(setOf("receiver_account_number"), ex2.missingFields.transaction.keys)

    assertEquals(
      listOf(
        """Missing asset information for request:{"values":{}}""",
        """Missing required transaction fields for request:{"missingFields":["receiver_account_number"],"request":{"values":{}}}""",
      ),
      loggedLines,
    )
  }

  @Test
  fun `Test update fee ok`() {
    val jwtToken = TestHelper.createWebAuthJwt()
    Context.get().request = request
    Context.get().webAuthJwt = jwtToken

    // With quote
    Context.get().quote = quote
    request.destinationAsset = "USDC"
    sep31Service.updateFee()
    var fee = Context.get().fee
    assertEquals(quote.fee.total, fee.total)
    assertEquals(quote.fee.asset, fee.asset)

    // No quote
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(
        GetRateResponse.Rate.builder()
          .fee(
            FeeDetails(
              "10",
              "stellar:USDC:GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN",
            )
          )
          .build()
      )
    Context.get().quote = null
    Context.get().asset = asset
    request.destinationAsset = "USDC"
    sep31Service.updateFee()
    fee = Context.get().fee
    assertEquals("10", fee.total)
    assertEquals("stellar:USDC:GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN", fee.asset)

    request.destinationAsset = null
    sep31Service.updateFee()
    fee = Context.get().fee
    assertEquals("10", fee.total)
    assertEquals("stellar:USDC:GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN", fee.asset)
  }

  @Test
  fun `test update fee failure`() {
    val jwtToken = TestHelper.createWebAuthJwt()
    Context.get().request = request
    Context.get().webAuthJwt = jwtToken

    // With quote
    Context.get().quote = quote
    quote.fee = null
    val ex = assertThrows<SepValidationException> { sep31Service.updateFee() }
    assertEquals("Quote is missing the 'fee' field", ex.message)
  }

  @Test
  fun `test getClientName reads directly from the token, resolved once at SEP-10 time`() {
    val jwtToken = TestHelper.createWebAuthJwt()
    jwtToken.clientName = "vibrant"
    Context.get().webAuthJwt = jwtToken

    assertEquals("vibrant", sep31Service.getClientName())
  }

  @Test
  fun `test getClientName is null when SEP-10 never resolved a client for this token`() {
    val jwtToken = TestHelper.createWebAuthJwt()
    Context.get().webAuthJwt = jwtToken

    assertNull(sep31Service.getClientName())
  }

  // --- quote ownership: the quote must have been created by the request's own identity (SEP38OW)
  // ---

  private fun quoteStepRequest(quoteId: String): Sep31PostTransactionRequest {
    val postTxRequest = Sep31PostTransactionRequest()
    postTxRequest.assetCode = "USDC"
    postTxRequest.amount = "100"
    postTxRequest.lang = "en"
    postTxRequest.fundingMethod = "SEPA"
    postTxRequest.fields =
      Sep31TxnFields(
        hashMapOf(
          "receiver_account_number" to "1",
          "type" to "1",
          "receiver_routing_number" to "SWIFT",
        )
      )
    postTxRequest.quoteId = quoteId
    return postTxRequest
  }

  /** A quote created by the identity of `TestHelper.createWebAuthJwt()` (no memo). */
  private fun ownedQuote(id: String) =
    PojoSep38Quote().apply {
      this.id = id
      creatorAccountId = TestHelper.TEST_ACCOUNT
      sellAmount = "100"
      sellAsset = stellarUSDC
      expiresAt = Instant.now().plus(1, ChronoUnit.DAYS)
      fee = FeeDetails("2", stellarUSDC)
    }

  private fun otherIdentityJwt() =
    TestHelper.createWebAuthJwt(
      account = "GAEIMQ7O3YDFOCF6SFWG3FNJLUWWLOLXBIGS7S2RIQ4CYQMOIGVOFVFK"
    )

  @Test
  fun `test POST transaction rejects a quote created by another identity and saves nothing`() {
    every { quoteStore.findByQuoteId("q1") } returns ownedQuote("q1")

    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(otherIdentityJwt(), quoteStepRequest("q1"))
      }

    assertEquals("quote(id=q1) was not found.", ex.message)
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { exchangeAmountsCalculator.bindQuoteToTransaction(any(), any()) }
  }

  @Test
  fun `test POST transaction rejects the same account under another memo`() {
    every { quoteStore.findByQuoteId("q1") } returns ownedQuote("q1")

    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(
          TestHelper.createWebAuthJwt(accountMemo = "999"),
          quoteStepRequest("q1"),
        )
      }

    assertEquals("quote(id=q1) was not found.", ex.message)
  }

  @Test
  fun `test a non-owner gets the not found message for a used quote`() {
    every { quoteStore.findByQuoteId("q1") } returns
      ownedQuote("q1").apply { transactionId = "existing-txn-id" }

    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(otherIdentityJwt(), quoteStepRequest("q1"))
      }

    assertEquals("quote(id=q1) was not found.", ex.message)
  }

  @Test
  fun `test a non-owner gets the not found message for an expired quote`() {
    every { quoteStore.findByQuoteId("q1") } returns
      ownedQuote("q1").apply { expiresAt = Instant.parse("2000-01-01T00:00:00Z") }

    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(otherIdentityJwt(), quoteStepRequest("q1"))
      }

    assertEquals("quote(id=q1) was not found.", ex.message)
  }

  @Test
  fun `test the owner of a used quote still gets the already used message`() {
    every { quoteStore.findByQuoteId("q1") } returns
      ownedQuote("q1").apply { transactionId = "existing-txn-id" }

    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(TestHelper.createWebAuthJwt(), quoteStepRequest("q1"))
      }

    assertEquals("quote(id=q1) has already been used", ex.message)
  }

  @Test
  fun `test a quote whose expires_at equals the clock instant is expired`() {
    val now = Instant.parse("2030-01-01T00:00:00Z")
    val serviceAtNow =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        assetService,
        rateIntegration,
        eventService,
        Clock.fixed(now, ZoneOffset.UTC),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )
    every { quoteStore.findByQuoteId("q1") } returns ownedQuote("q1").apply { expiresAt = now }

    val ex =
      assertThrows<BadRequestException> {
        serviceAtNow.postTransaction(TestHelper.createWebAuthJwt(), quoteStepRequest("q1"))
      }

    assertEquals("quote(id=q1) has expired at 2030-01-01T00:00:00Z", ex.message)
  }

  // --- funding_method must agree with the quote's buy_delivery_method (ANCHOR-1341) ---

  private fun methodQuote(id: String, buyDeliveryMethod: String?) =
    ownedQuote(id).apply {
      buyAsset = stellarJPYC
      buyAmount = "12500"
      this.buyDeliveryMethod = buyDeliveryMethod
    }

  private fun methodRequest(quoteId: String, fundingMethod: String) =
    quoteStepRequest(quoteId).apply {
      this.fundingMethod = fundingMethod
      assetIssuer = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
      senderId = "d2bd1412-e2f6-4047-ad70-a1a2f133b25c"
      receiverId = "137938d4-43a7-4252-a452-842adcee474c"
    }

  private fun stubSuccessfulPost() {
    every { sep31DepositInfoGenerator.generate(any()) } answers
      {
        SepDepositInfo(firstArg<Sep31Transaction>().toAccount, "12345")
      }
    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().id = "ABC-123"
        firstArg()
      }
  }

  @Test
  fun `test POST transaction rejects a SEPA quote spent as SWIFT`() {
    every { quoteStore.findByQuoteId("q1") } returns methodQuote("q1", "SEPA")

    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(TestHelper.createWebAuthJwt(), methodRequest("q1", "SWIFT"))
      }

    assertEquals("funding_method(SWIFT) does not match quote buy delivery method(SEPA)", ex.message)
  }

  @Test
  fun `test POST transaction rejects a SWIFT quote spent as SEPA`() {
    every { quoteStore.findByQuoteId("q1") } returns methodQuote("q1", "SWIFT")

    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(TestHelper.createWebAuthJwt(), methodRequest("q1", "SEPA"))
      }

    assertEquals("funding_method(SEPA) does not match quote buy delivery method(SWIFT)", ex.message)
  }

  @Test
  fun `test POST transaction with matching funding method accepts the quote and keeps its amounts`() {
    stubSuccessfulPost()
    for (method in listOf("SEPA", "SWIFT")) {
      every { quoteStore.findByQuoteId("q-$method") } returns methodQuote("q-$method", method)
      val saved = slot<Sep31Transaction>()
      every { txnStore.save(capture(saved)) } answers
        {
          firstArg<Sep31Transaction>().id = "ABC-123"
          firstArg()
        }

      val response =
        sep31Service.postTransaction(
          TestHelper.createWebAuthJwt(),
          methodRequest("q-$method", method)
        )

      assertEquals("ABC-123", response.id)
      assertEquals(method, saved.captured.fundingMethod)
      assertEquals("q-$method", saved.captured.quoteId)
      assertEquals("100", saved.captured.amountIn)
      assertEquals("12500", saved.captured.amountOut)
    }
  }

  @Test
  fun `test POST transaction with a quote without a buy delivery method accepts any funding method`() {
    stubSuccessfulPost()
    for (quoteMethod in listOf(null, "")) {
      for (method in listOf("SEPA", "SWIFT")) {
        val quoteId = "q-${quoteMethod ?: "null"}-$method"
        every { quoteStore.findByQuoteId(quoteId) } returns methodQuote(quoteId, quoteMethod)

        val response =
          sep31Service.postTransaction(
            TestHelper.createWebAuthJwt(),
            methodRequest(quoteId, method)
          )

        assertEquals("ABC-123", response.id)
      }
    }
  }

  @Test
  fun `test POST transaction earlier quote check wins over the funding method`() {
    // every quote below is priced for SEPA and spent as SWIFT, and also fails an earlier check
    val cases =
      listOf<Triple<String, (PojoSep38Quote) -> Unit, String>>(
        Triple(
          "used",
          { it.transactionId = "existing-txn-id" },
          "quote(id=q1) has already been used"
        ),
        Triple(
          "expired",
          { it.expiresAt = Instant.parse("2000-01-01T00:00:00Z") },
          "quote(id=q1) has expired at 2000-01-01T00:00:00Z"
        ),
        Triple(
          "wrong amount",
          { it.sellAmount = "50" },
          "Quote sell amount [50] is different from the SEP-31 transaction amount [100]"
        ),
        Triple(
          "wrong asset",
          { it.sellAsset = stellarJPYC },
          "Quote sell asset [$stellarJPYC] is different from the SEP-31 transaction asset [$stellarUSDC]"
        ),
      )
    for ((label, breakQuote, wantMessage) in cases) {
      every { quoteStore.findByQuoteId("q1") } returns
        methodQuote("q1", "SEPA").also { breakQuote(it) }

      val ex =
        assertThrows<BadRequestException>(label) {
          sep31Service.postTransaction(TestHelper.createWebAuthJwt(), methodRequest("q1", "SWIFT"))
        }

      assertEquals(wantMessage, ex.message, label)
    }

    // a quote created by another identity is reported as not found, before anything else
    every { quoteStore.findByQuoteId("q1") } returns methodQuote("q1", "SEPA")
    val foreign =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(otherIdentityJwt(), methodRequest("q1", "SWIFT"))
      }
    assertEquals("quote(id=q1) was not found.", foreign.message)
  }

  @Test
  fun `test POST transaction method rejection leaves the quote unbound`() {
    val quote = methodQuote("q1", "SEPA")
    every { quoteStore.findByQuoteId("q1") } returns quote

    assertThrows<BadRequestException> {
      sep31Service.postTransaction(TestHelper.createWebAuthJwt(), methodRequest("q1", "SWIFT"))
    }

    assertNull(quote.transactionId)
    verify(exactly = 0) { exchangeAmountsCalculator.bindQuoteToTransaction(any(), any()) }
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { eventSession.publish(any()) }
  }

  @Test
  fun `test POST transaction compares the funding method case-sensitively`() {
    // the asset lists `SEPA`; a quote priced for `sepa` is another method, not the same one
    every { quoteStore.findByQuoteId("q1") } returns methodQuote("q1", "sepa")

    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(TestHelper.createWebAuthJwt(), methodRequest("q1", "SEPA"))
      }

    assertEquals("funding_method(SEPA) does not match quote buy delivery method(sepa)", ex.message)
  }

  // --- fields.transaction keys: only the names the asset advertises are accepted (ANCHOR-1604) ---

  private val noFieldsAssetJson =
    """
    {
      "items": [
        {
          "id": "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5",
          "distribution_account": "GA7FYRB5VREZKOBIIKHG5AVTPFGWUBPOBF7LTYG4GTMFVIOOD2DWAL7I",
          "significant_decimals": 2,
          "sep31": {
            "enabled": true,
            "receive": {"min_amount": 1, "max_amount": 1000000, "methods": ["SEPA", "SWIFT"]},
            "quotes_supported": false,
            "quotes_required": false
          }
        }
      ]
    }
    """
      .trimIndent()

  private fun useNoFieldsAssetService() {
    sep31Service =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        DefaultAssetService.fromJsonContent(noFieldsAssetJson),
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )
  }

  /** The USDC of `useQuotesNotSupportedAssetService` advertises exactly these three keys. */
  private fun requestWithFields(fields: Map<String, String>) =
    ownershipTestRequest(senderId = "sender-customer-id", receiverId = "receiver-customer-id")
      .apply { this.fields = Sep31TxnFields(LinkedHashMap(fields)) }

  private fun assertRejectedWithoutSideEffects(request: Sep31PostTransactionRequest): String {
    val ex =
      assertThrows<BadRequestException> {
        sep31Service.postTransaction(TestHelper.createWebAuthJwt(), request)
      }
    verify(exactly = 0) { txnStore.save(any()) }
    verify(exactly = 0) { rateIntegration.getRate(any()) }
    verify(exactly = 0) { customerIntegration.getCustomer(any()) }
    verify(exactly = 0) { customerIdOwnerStore.verifyOrClaim(any(), any(), any(), any()) }
    verify(exactly = 0) { quoteStore.findByQuoteId(any()) }
    return ex.message!!
  }

  @Test
  fun `test POST transaction rejects a fields transaction key the asset does not advertise`() {
    useQuotesNotSupportedAssetService()
    val request =
      requestWithFields(
        linkedMapOf(
          "receiver_account_number" to "1",
          "not_advertised" to "x",
          "another_unknown" to "y",
        )
      )

    assertEquals(
      "[not_advertised] is not an expected field",
      assertRejectedWithoutSideEffects(request)
    )
  }

  @Test
  fun `test POST transaction echoes at most 64 characters of an unknown key`() {
    useQuotesNotSupportedAssetService()
    val request = requestWithFields(mapOf("k".repeat(100_000) to "x"))

    val message = assertRejectedWithoutSideEffects(request)

    assertEquals("[${"k".repeat(64)}...] is not an expected field", message)
  }

  @Test
  fun `test POST transaction echoes an unknown key of exactly 64 characters whole`() {
    useQuotesNotSupportedAssetService()
    val request = requestWithFields(mapOf("k".repeat(64) to "x"))

    assertEquals(
      "[${"k".repeat(64)}] is not an expected field",
      assertRejectedWithoutSideEffects(request)
    )
  }

  @Test
  fun `test POST transaction treats a key differing only by case or whitespace as unknown`() {
    useQuotesNotSupportedAssetService()

    assertEquals(
      "[Type] is not an expected field",
      assertRejectedWithoutSideEffects(requestWithFields(mapOf("Type" to "SWIFT")))
    )
    assertEquals(
      "[ type] is not an expected field",
      assertRejectedWithoutSideEffects(requestWithFields(mapOf(" type" to "SWIFT")))
    )
  }

  @Test
  fun `test POST transaction reports the unknown key before a missing required key`() {
    // test_assets.json USDC requires receiver_routing_number and receiver_account_number.
    val request = Sep31PostTransactionRequest()
    request.amount = "100"
    request.assetCode = "USDC"
    request.assetIssuer = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    request.fundingMethod = "SEPA"
    request.fields = Sep31TxnFields(hashMapOf("not_advertised" to "x"))

    assertEquals(
      "[not_advertised] is not an expected field",
      assertRejectedWithoutSideEffects(request)
    )
  }

  @Test
  fun `test POST transaction rejects any key when the asset advertises no fields`() {
    useNoFieldsAssetService()
    val request = requestWithFields(mapOf("receiver_account_number" to "1"))

    assertEquals(
      "[receiver_account_number] is not an expected field",
      assertRejectedWithoutSideEffects(request)
    )
  }

  @Test
  fun `test POST transaction accepts an empty fields map when the asset advertises no fields`() {
    useNoFieldsAssetService()
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(
        GetRateResponse.Rate.builder()
          .fee(
            FeeDetails("2", "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5")
          )
          .build()
      )
    val request = ownershipTestRequest().apply { fields = Sep31TxnFields(hashMapOf()) }
    val txnSlot = slot<Sep31Transaction>()
    every { txnStore.save(capture(txnSlot)) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    assertDoesNotThrow {
      sep31Service.postTransaction(
        TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO),
        request
      )
    }

    assertEquals(emptyMap<String, String>(), txnSlot.captured.fields)
  }

  @Test
  fun `test POST transaction stores the advertised keys with the values sent`() {
    useQuotesNotSupportedAssetService()
    val sent =
      linkedMapOf(
        "receiver_account_number" to "a".repeat(300),
        "receiver_routing_number" to "r0123",
        "type" to "SWIFT",
      )
    val request =
      ownershipTestRequest(senderId = "sender-customer-id", receiverId = "receiver-customer-id")
        .apply { fields = Sep31TxnFields(LinkedHashMap(sent)) }
    val txnSlot = slot<Sep31Transaction>()
    every { txnStore.save(capture(txnSlot)) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    assertDoesNotThrow {
      sep31Service.postTransaction(
        TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO),
        request
      )
    }

    assertEquals(sent, txnSlot.captured.fields)
  }

  @Test
  fun `test PATCH transaction still accepts a transaction whose stored fields hold a legacy key`() {
    // Rows stored before the POST check existed may carry keys the asset never advertised; the
    // PATCH merge and its required-field check must keep working on them.
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    txn.fields["legacy_unadvertised_${"k".repeat(1000)}"] = "x"
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn
    every { txnStore.save(any()) } answers { firstArg() }

    sep31Service.patchTransaction(token, patchRequest)

    assertEquals("SEPA", txn.fields["type"])
    assertEquals("pending_receiver", txn.status)
  }

  // --- verifier follow-ups (ANCHOR-1604): edge cases of the key check ---

  @Test
  fun `test POST transaction accepts advertised keys of 64 and 100 characters`() {
    // The 64 characters bound only what an unknown key echoes; an advertised key is never cut or
    // refused for its length.
    val key64 = "a".repeat(64)
    val key100 = "b".repeat(100)
    val assetJson =
      noFieldsAssetJson.replace(
        """"quotes_required": false""",
        """"quotes_required": false,
          "fields": {"transaction": {
            "$key64": {"description": "64 characters", "optional": true},
            "$key100": {"description": "100 characters", "optional": true}
          }}"""
      )
    sep31Service =
      Sep31Service(
        languageConfig,
        sep31Config,
        txnStore,
        quoteStore,
        DefaultAssetService.fromJsonContent(assetJson),
        rateIntegration,
        eventService,
        Clock.systemUTC(),
        exchangeAmountsCalculator,
        customerIdOwnerStore,
        customerIntegration,
        clientService,
      )
    every { rateIntegration.getRate(any()) } returns
      GetRateResponse(
        GetRateResponse.Rate.builder()
          .fee(
            FeeDetails("2", "stellar:USDC:GBBD47IF6LWK7P7MDEVSCWR7DPUWV3NY3DTQEVFL4NAT4AQH3ZLLFLA5")
          )
          .build()
      )
    val sent = linkedMapOf(key64 to "x", key100 to "y")
    val request = ownershipTestRequest().apply { fields = Sep31TxnFields(LinkedHashMap(sent)) }
    val txnSlot = slot<Sep31Transaction>()
    every { txnStore.save(capture(txnSlot)) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }

    assertDoesNotThrow {
      sep31Service.postTransaction(
        TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO),
        request
      )
    }

    assertEquals(sent, txnSlot.captured.fields)
  }

  @Test
  fun `test POST transaction rejects an unknown key before the quote is looked up`() {
    // test_assets.json USDC supports quotes, so a quote_id would reach quoteStore if the key check
    // did not run first.
    val request = Sep31PostTransactionRequest()
    request.amount = "100"
    request.assetCode = "USDC"
    request.assetIssuer = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    request.fundingMethod = "SEPA"
    request.quoteId = "q-never-looked-up"
    request.fields = Sep31TxnFields(hashMapOf("not_advertised" to "x"))

    assertEquals(
      "[not_advertised] is not an expected field",
      assertRejectedWithoutSideEffects(request)
    )
  }

  @Test
  fun `test POST transaction with 10000 unknown keys is rejected on the first`() {
    useQuotesNotSupportedAssetService()
    val fields = linkedMapOf<String, String>()
    for (i in 0 until 10_000) fields["unknown_$i"] = "x"

    assertEquals(
      "[unknown_0] is not an expected field",
      assertRejectedWithoutSideEffects(requestWithFields(fields))
    )
  }

  // --- ANCHOR-1604: the per-request context must not outlive the request ---

  @Test
  fun `test POST transaction leaves no context on the thread after an accepted request`() {
    useQuotesNotSupportedAssetService()
    val request =
      requestWithFields(linkedMapOf("receiver_account_number" to "1", "type" to "SWIFT"))
    every { txnStore.save(any()) } answers
      {
        firstArg<Sep31Transaction>().also { it.id = "ABC-123" }
      }
    Context.reset()

    sep31Service.postTransaction(
      TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO),
      request
    )

    assertFalse(Context.isPresent())
  }

  @Test
  fun `test POST transaction leaves no context on the thread after a rejected request`() {
    useQuotesNotSupportedAssetService()
    val request = requestWithFields(mapOf("k".repeat(1_000) to "x"))
    Context.reset()

    assertRejectedWithoutSideEffects(request)

    assertFalse(Context.isPresent())
  }

  @Test
  fun `test POST transaction leaves no context on the thread after an unexpected exception`() {
    useQuotesNotSupportedAssetService()
    val request =
      requestWithFields(linkedMapOf("receiver_account_number" to "1", "type" to "SWIFT"))
    every { txnStore.save(any()) } throws IllegalStateException("store down")
    Context.reset()

    assertThrows<IllegalStateException> {
      sep31Service.postTransaction(
        TestHelper.createWebAuthJwt(accountMemo = TestHelper.TEST_MEMO),
        request
      )
    }

    assertFalse(Context.isPresent())
  }

  @Test
  fun `test PATCH transaction leaves no context on the thread after success and failure`() {
    val token = TestHelper.createWebAuthJwt()
    txn.status = "pending_transaction_info_update"
    every { txnStore.findByTransactionId("a2392add-87c9-42f0-a5c1-5f1728030b68") } returns txn
    every { txnStore.save(any()) } answers { firstArg() }
    Context.reset()

    sep31Service.patchTransaction(token, patchRequest)
    assertFalse(Context.isPresent(), "after a successful PATCH")

    // The status is no longer pending_transaction_info_update, so this one is refused.
    assertThrows<BadRequestException> { sep31Service.patchTransaction(token, patchRequest) }
    assertFalse(Context.isPresent(), "after a refused PATCH")

    // Refused before the context is even created.
    assertThrows<SepNotAuthorizedException> { sep31Service.patchTransaction(null, patchRequest) }
    assertFalse(Context.isPresent(), "after a PATCH without a token")
  }
}
