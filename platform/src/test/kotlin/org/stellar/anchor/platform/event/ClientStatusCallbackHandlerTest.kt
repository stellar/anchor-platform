package org.stellar.anchor.platform.event

import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.*
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.event.AnchorEvent
import org.stellar.anchor.api.platform.GetTransactionResponse
import org.stellar.anchor.api.platform.PlatformTransactionData.Kind
import org.stellar.anchor.api.platform.PlatformTransactionData.Sep.*
import org.stellar.anchor.api.sep.SepTransactionStatus.COMPLETED
import org.stellar.anchor.api.sep.SepTransactionStatus.PENDING_RECEIVER
import org.stellar.anchor.api.sep.SepTransactionStatus.PENDING_USR_TRANSFER_START
import org.stellar.anchor.api.sep.sep12.Sep12GetCustomerResponse
import org.stellar.anchor.api.sep.sep24.TransactionResponse
import org.stellar.anchor.api.sep.sep6.Sep6TransactionResponse
import org.stellar.anchor.api.shared.Amount
import org.stellar.anchor.api.shared.FeeDetails
import org.stellar.anchor.api.shared.RefundPayment
import org.stellar.anchor.api.shared.Refunds
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.client.ClientConfig.CallbackUrls
import org.stellar.anchor.client.CustodialClient
import org.stellar.anchor.client.NonCustodialClient
import org.stellar.anchor.platform.config.PropertySecretConfig
import org.stellar.anchor.platform.service.Sep24MoreInfoUrlConstructor
import org.stellar.anchor.platform.service.Sep6MoreInfoUrlConstructor
import org.stellar.anchor.platform.utils.setupMock
import org.stellar.anchor.sep24.Sep24Helper
import org.stellar.anchor.sep24.Sep24Helper.fromTxn
import org.stellar.anchor.sep24.Sep24TransactionStore
import org.stellar.anchor.sep31.Sep31TransactionStore
import org.stellar.anchor.sep6.Sep6Transaction
import org.stellar.anchor.sep6.Sep6TransactionStore
import org.stellar.anchor.sep6.Sep6TransactionUtils
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.StringHelper.json
import org.stellar.sdk.KeyPair

@ExtendWith(LockAndMockTest::class)
class ClientStatusCallbackHandlerTest {
  private lateinit var handler: ClientStatusCallbackHandler
  private lateinit var secretConfig: PropertySecretConfig
  private lateinit var clientConfig: CustodialClient
  private lateinit var signer: KeyPair
  private lateinit var ts: String
  private lateinit var event: AnchorEvent

  @MockK(relaxed = true) private lateinit var sep6TransactionStore: Sep6TransactionStore
  @MockK(relaxed = true) private lateinit var sep24TransactionStore: Sep24TransactionStore
  @MockK(relaxed = true) private lateinit var sep31TransactionStore: Sep31TransactionStore
  @MockK(relaxed = true) private lateinit var assetService: AssetService
  @MockK(relaxed = true) lateinit var sep6MoreInfoUrlConstructor: Sep6MoreInfoUrlConstructor
  @MockK(relaxed = true) lateinit var sep24MoreInfoUrlConstructor: Sep24MoreInfoUrlConstructor

  @BeforeEach
  fun setUp() {
    clientConfig =
      CustodialClient.builder()
        .name("circle")
        .signingKeys(
          setOf(
            TestAccounts.CUSTODIAL_SIGNING_KEY,
            TestAccounts.CLIENT_SIGNING_KEY,
          )
        )
        .callbackUrls(
          CallbackUrls.builder()
            .sep6("https://callback.circle.com/api/v1/anchor/callback/sep6")
            .sep24("https://callback.circle.com/api/v1/anchor/callback/sep24")
            .sep31("https://callback.circle.com/api/v1/anchor/callback/sep31")
            .sep12("https://callback.circle.com/api/v1/anchor/callback/sep12")
            .build()
        )
        .allowAnyDestination(false)
        .destinationAccounts(emptySet())
        .build()
    sep6TransactionStore = mockk<Sep6TransactionStore>()
    every { sep6TransactionStore.findByTransactionId(any()) } returns null

    sep24TransactionStore = mockk<Sep24TransactionStore>()
    sep31TransactionStore = mockk<Sep31TransactionStore>()
    every { sep24TransactionStore.findByTransactionId(any()) } returns null

    assetService = mockk<AssetService>()
    every { assetService.getAsset(null, null) } returns null

    assetService = mockk<AssetService>()
    sep6MoreInfoUrlConstructor = mockk<Sep6MoreInfoUrlConstructor>()
    sep24MoreInfoUrlConstructor = mockk<Sep24MoreInfoUrlConstructor>()
    every { sep6MoreInfoUrlConstructor.construct(any(), any()) } returns "https://example.com"
    every { sep24MoreInfoUrlConstructor.construct(any(), any()) } returns "https://example.com"

    secretConfig = mockk()
    secretConfig.setupMock()
    signer = KeyPair.fromSecretSeed(secretConfig.sep10SigningSeed)

    ts = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()).toString()
    event = AnchorEvent()
    event.transaction = GetTransactionResponse()
    event.transaction.sep = SEP_24
    event.transaction.kind = Kind.DEPOSIT
    event.transaction.status = COMPLETED

    handler =
      ClientStatusCallbackHandler(
        secretConfig,
        clientConfig,
        assetService,
        sep6MoreInfoUrlConstructor,
        sep24MoreInfoUrlConstructor,
        mockk(relaxed = true),
      )
  }

  @Test
  @LockAndMockStatic([Sep24Helper::class, Sep6TransactionUtils::class])
  fun `test verify request signature`() {
    // header example: "X-Stellar-Signature": "t=....., s=......"
    // Get the signature from request

    every { Sep6TransactionUtils.fromTxn(any(), any(), any()) } returns
      mockk<Sep6TransactionResponse>()
    every { fromTxn(any(), any(), any(), any()) } returns mockk<TransactionResponse>()

    val payload = json(event)
    val request =
      ClientStatusCallbackHandler.buildHttpRequest(signer, payload, clientConfig.callbackUrls.sep6)
    val requestHeader = request.headers["Signature"]
    val parsedSignature = requestHeader?.split(", ")?.get(1)?.substring(2)
    val decodedSignature = Base64.getDecoder().decode(parsedSignature)

    // re-compose the signature from request info for verify
    val tsInRequest = requestHeader?.split(", ")?.get(0)?.substring(2)
    val payloadToVerify = tsInRequest + "." + request.url.host + "." + payload
    val signatureToVerify = signer.sign(payloadToVerify.toByteArray())

    Assertions.assertArrayEquals(decodedSignature, signatureToVerify)
  }

  // SEP24IF-28..31, SEP24IF-35: the signature a wallet server verifies is bound to host:port, a
  // fresh timestamp
  // and the exact body; the test checks it with the public key only, as a wallet server would.
  @Test
  fun `test request signature verifies with the public key over host and port`() {
    val body = """{"transaction":{"id":"txn-1","status":"completed"}}"""
    val verifier = KeyPair.fromAccountId(signer.accountId)
    val before = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis())

    val request =
      ClientStatusCallbackHandler.buildHttpRequest(
        signer,
        body,
        "http://wallet.example:8092/callbacks/sep24",
      )

    val after = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis())
    // The wallet server verifies the bytes it receives, so verify over the body the request
    // carries.
    val sentBody = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
    assertEquals(body, sentBody)
    val header = request.header("Signature")!!
    val match = Regex("^t=(\\d+), s=([A-Za-z0-9+/]+=*)$").matchEntire(header)
    assertNotNull(match, "unexpected Signature header shape: $header")
    val (t, s) = match!!.destructured
    val signature = Base64.getDecoder().decode(s)

    assertTrue(verifier.verify("$t.wallet.example:8092.$sentBody".toByteArray(), signature))
    assertFalse(verifier.verify("$t.wallet.example.$sentBody".toByteArray(), signature))
    assertTrue(t.toLong() in before..after, "t=$t outside [$before, $after]")
  }

  @Test
  fun `test getCallbackUrl with SEP-6 event`() {
    event.transaction.sep = SEP_6
    clientConfig.callbackUrls.sep6 = "https://callback.circle.com/api/v1/anchor/callback/sep6"
    val url = handler.getCallbackUrl(event)

    assertEquals(clientConfig.callbackUrls.sep6, url)
  }

  @Test
  fun `test getCallbackUrl with SEP-24 event`() {
    event.transaction.sep = SEP_24
    clientConfig.callbackUrls.sep24 = "https://callback.circle.com/api/v1/anchor/callback/sep24"
    val url = handler.getCallbackUrl(event)

    assertEquals(clientConfig.callbackUrls.sep24, url)
  }

  @Test
  fun `test getCallbackUrl with SEP-31 event`() {
    event.transaction.sep = SEP_31
    clientConfig.callbackUrls.sep31 = "https://callback.circle.com/api/v1/anchor/callback/sep31"
    val url = handler.getCallbackUrl(event)

    assertEquals(clientConfig.callbackUrls.sep31, url)
  }

  @Test
  fun `test getCallbackUrl with SEP-12 event`() {
    event.transaction = null
    event.customer = Sep12GetCustomerResponse.builder().build()
    clientConfig.callbackUrls.sep12 = "https://callback.circle.com/api/v1/anchor/callback/sep12"
    val url = handler.getCallbackUrl(event)

    assertEquals(clientConfig.callbackUrls.sep12, url)
  }

  @Test
  fun `test buildHttpRequest with no callback URLs defined`() {
    clientConfig.callbackUrls.sep6 = null
    clientConfig.callbackUrls.sep24 = null
    clientConfig.callbackUrls.sep31 = null
    clientConfig.callbackUrls.sep12 = null

    val request = handler.buildHttpRequest(signer, event)
    Assertions.assertNull(request)
  }

  @Test
  fun `fromSep6Txn should map GetTransactionResponse to Sep6Transaction correctly`() {
    // Arrange
    val amountIn = Amount("100.0", "USD")
    val amountOut = Amount("99.0", "USD")
    val feeDetails = FeeDetails("1.0", "USD", emptyList())
    val txnResponse =
      GetTransactionResponse.builder()
        .id("test-id")
        .sep(SEP_6)
        .kind(Kind.WITHDRAWAL)
        .status(PENDING_USR_TRANSFER_START)
        .startedAt(java.time.Instant.now())
        .completedAt(java.time.Instant.now())
        .transferReceivedAt(java.time.Instant.now())
        .type("bank_account")
        .amountIn(amountIn)
        .amountOut(amountOut)
        .feeDetails(feeDetails)
        .amountExpected(amountIn)
        .sourceAccount("source-account")
        .destinationAccount("dest-account")
        .externalTransactionId("ext-id")
        .memo("memo")
        .memoType("id")
        .clientDomain("client.com")
        .quoteId("quote-id")
        .message("message")
        .locationId("store-42")
        .build()

    // Act
    val sep6Txn: Sep6Transaction = ClientStatusCallbackHandler.fromSep6Txn(txnResponse)

    // Assert
    assertEquals("test-id", sep6Txn.id)
    assertEquals("test-id", sep6Txn.transactionId)
    assertEquals("ext-id", sep6Txn.externalTransactionId)
    assertEquals("pending_user_transfer_start", sep6Txn.status)
    assertEquals("bank_account", sep6Txn.type)
    assertEquals("100.0", sep6Txn.amountIn)
    assertEquals("USD", sep6Txn.amountInAsset)
    assertEquals("99.0", sep6Txn.amountOut)
    assertEquals("USD", sep6Txn.amountOutAsset)
    assertEquals(feeDetails, sep6Txn.feeDetails)
    assertEquals("100.0", sep6Txn.amountExpected)
    assertEquals("source-account", sep6Txn.fromAccount)
    assertEquals("dest-account", sep6Txn.toAccount)
    assertEquals("memo", sep6Txn.memo)
    assertEquals("id", sep6Txn.memoType)
    assertEquals("client.com", sep6Txn.clientDomain)
    assertEquals("quote-id", sep6Txn.quoteId)
    assertEquals("message", sep6Txn.message)
    assertEquals("store-42", sep6Txn.locationId)
  }

  @Test
  fun `fromSep24Txn should map GetTransactionResponse to Sep24Transaction correctly`() {
    // Arrange
    val amountIn = Amount("200.0", "USD")
    val amountOut = Amount("198.0", "USD")
    val feeDetails = FeeDetails("2.0", "USD", emptyList())
    val txnResponse =
      GetTransactionResponse.builder()
        .id("sep24-id")
        .sep(SEP_24)
        .kind(Kind.DEPOSIT)
        .status(PENDING_USR_TRANSFER_START)
        .startedAt(java.time.Instant.now())
        .completedAt(java.time.Instant.now())
        .transferReceivedAt(java.time.Instant.now())
        .amountIn(amountIn)
        .amountOut(amountOut)
        .feeDetails(feeDetails)
        .amountExpected(amountIn)
        .sourceAccount("source-account")
        .destinationAccount("dest-account")
        .externalTransactionId("ext-id")
        .memo("memo")
        .memoType("id")
        .clientDomain("client.com")
        .quoteId("quote-id")
        .message("message")
        .build()

    // Act
    val sep24Txn = ClientStatusCallbackHandler.fromSep24Txn(txnResponse)

    // Assert
    assertEquals("sep24-id", sep24Txn.id)
    assertEquals("sep24-id", sep24Txn.transactionId)
    assertEquals("ext-id", sep24Txn.externalTransactionId)
    assertEquals("pending_user_transfer_start", sep24Txn.status)
    assertEquals("200.0", sep24Txn.amountIn)
    assertEquals("USD", sep24Txn.amountInAsset)
    assertEquals("198.0", sep24Txn.amountOut)
    assertEquals("USD", sep24Txn.amountOutAsset)
    assertEquals(feeDetails, sep24Txn.feeDetails)
    assertEquals("200.0", sep24Txn.amountExpected)
    assertEquals("source-account", sep24Txn.fromAccount)
    assertEquals("dest-account", sep24Txn.toAccount)
    assertEquals("memo", sep24Txn.memo)
    assertEquals("id", sep24Txn.memoType)
    assertEquals("client.com", sep24Txn.clientDomain)
    assertEquals("quote-id", sep24Txn.quoteId)
    assertEquals("message", sep24Txn.message)
  }

  private fun sep24WithdrawalWithRefund(id: String, refundAmount: String): AnchorEvent =
    AnchorEvent().apply {
      transaction =
        GetTransactionResponse().apply {
          this.id = id
          sep = SEP_24
          kind = Kind.WITHDRAWAL
          status = COMPLETED
          clientName = "circle"
          refunds =
            Refunds.builder()
              .amountRefunded(Amount(refundAmount, "USD"))
              .amountFee(Amount("0", "USD"))
              .payments(
                arrayOf(
                  RefundPayment.builder()
                    .id("refund-$id")
                    .idType(RefundPayment.IdType.EXTERNAL)
                    .amount(Amount(refundAmount, "USD"))
                    .fee(Amount("0", "USD"))
                    .build()
                )
              )
              .build()
        }
    }

  @Test
  fun `handleEvent should skip an event whose refund amount is out of range and still deliver the next one`() {
    val assetInfo = mockk<AssetInfo>()
    every { assetInfo.significantDecimals } returns 7
    every { assetService.getAsset(any(), any()) } returns assetInfo

    val server = MockWebServer()
    server.start()
    try {
      server.enqueue(MockResponse().setResponseCode(200))
      val client =
        CustodialClient.builder()
          .name("circle")
          .signingKeys(setOf(TestAccounts.CUSTODIAL_SIGNING_KEY))
          .callbackUrls(
            CallbackUrls.builder().sep24(server.url("/callback/sep24").toString()).build()
          )
          .allowAnyDestination(false)
          .destinationAccounts(emptySet())
          .build()
      val serverHandler =
        ClientStatusCallbackHandler(
          secretConfig,
          client,
          assetService,
          sep6MoreInfoUrlConstructor,
          sep24MoreInfoUrlConstructor,
          mockk(relaxed = true),
        )

      // the poisoned event is acknowledged (true) and nothing is sent
      assertEquals(
        true,
        serverHandler.handleEvent(sep24WithdrawalWithRefund("poisoned", "1e20000000"))
      )
      assertEquals(0, server.requestCount)

      // the next, valid event in the same queue is delivered normally
      assertEquals(true, serverHandler.handleEvent(sep24WithdrawalWithRefund("valid", "1")))
      assertEquals(1, server.requestCount)
    } finally {
      server.shutdown()
    }
  }

  private fun deliverableHandler(server: MockWebServer): ClientStatusCallbackHandler {
    val assetInfo = mockk<AssetInfo>()
    every { assetInfo.significantDecimals } returns 7
    every { assetService.getAsset(any(), any()) } returns assetInfo
    val client =
      CustodialClient.builder()
        .name("circle")
        .signingKeys(setOf(TestAccounts.CUSTODIAL_SIGNING_KEY))
        .callbackUrls(
          CallbackUrls.builder().sep24(server.url("/callback/sep24").toString()).build()
        )
        .allowAnyDestination(false)
        .destinationAccounts(emptySet())
        .build()
    return ClientStatusCallbackHandler(
      secretConfig,
      client,
      assetService,
      sep6MoreInfoUrlConstructor,
      sep24MoreInfoUrlConstructor,
      mockk(relaxed = true),
    )
  }

  @ParameterizedTest
  @ValueSource(ints = [300, 301, 302, 303, 307, 308, 399])
  fun `handleEvent fails on a redirect status`(status: Int) {
    val server = MockWebServer()
    server.start()
    try {
      server.enqueue(MockResponse().setResponseCode(status))

      assertFalse(deliverableHandler(server).handleEvent(sep24WithdrawalWithRefund("id", "1")))
      assertEquals(1, server.requestCount)
    } finally {
      server.shutdown()
    }
  }

  @ParameterizedTest
  @ValueSource(ints = [400, 404, 500])
  fun `handleEvent fails on a client or server error status`(status: Int) {
    val server = MockWebServer()
    server.start()
    try {
      server.enqueue(MockResponse().setResponseCode(status))

      assertFalse(deliverableHandler(server).handleEvent(sep24WithdrawalWithRefund("id", "1")))
      assertEquals(1, server.requestCount)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun `handleEvent fails on a status below 200`() {
    val server = MockWebServer()
    server.start()
    try {
      server.enqueue(MockResponse().setResponseCode(101))

      assertFalse(deliverableHandler(server).handleEvent(sep24WithdrawalWithRefund("id", "1")))
      assertEquals(1, server.requestCount)
    } finally {
      server.shutdown()
    }
  }

  @ParameterizedTest
  @ValueSource(ints = [200, 299])
  fun `handleEvent succeeds on status 200 and 299`(status: Int) {
    val server = MockWebServer()
    server.start()
    try {
      server.enqueue(MockResponse().setResponseCode(status))

      assertTrue(deliverableHandler(server).handleEvent(sep24WithdrawalWithRefund("id", "1")))
      assertEquals(1, server.requestCount)
    } finally {
      server.shutdown()
    }
  }

  private fun redirectingServers(
    origin: MockWebServer,
    target: MockWebServer,
    status: Int,
    locationOnTarget: Boolean,
    path: String = "/elsewhere",
  ) {
    val locationUrl = if (locationOnTarget) target.url(path) else origin.url(path)
    origin.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
          if (request.path == path) MockResponse().setResponseCode(200)
          else MockResponse().setResponseCode(status).setHeader("Location", locationUrl.toString())
      }
    target.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
          MockResponse().setResponseCode(200)
      }
  }

  @Test
  fun `handleEvent refuses a cross-origin redirect and sends nothing to the target`() {
    val origin = MockWebServer()
    val target = MockWebServer()
    origin.start()
    target.start()
    try {
      redirectingServers(origin, target, 307, locationOnTarget = true, path = "/")

      assertFalse(deliverableHandler(origin).handleEvent(sep24WithdrawalWithRefund("id", "1")))

      assertEquals(1, origin.requestCount)
      assertEquals(0, target.requestCount)
    } finally {
      origin.shutdown()
      target.shutdown()
    }
  }

  @ParameterizedTest
  @CsvSource("302,origin", "301,target", "303,target")
  fun `handler client refuses same-origin and get-converting redirects`(
    status: Int,
    location: String,
  ) {
    val origin = MockWebServer()
    val target = MockWebServer()
    origin.start()
    target.start()
    try {
      redirectingServers(origin, target, status, locationOnTarget = location == "target")

      assertFalse(deliverableHandler(origin).handleEvent(sep24WithdrawalWithRefund("id", "1")))

      assertEquals(1, origin.requestCount)
      assertEquals(0, target.requestCount)
    } finally {
      origin.shutdown()
      target.shutdown()
    }
  }

  @Test
  fun `handler client still sends the signature header to the callback URL`() {
    val server = MockWebServer()
    server.start()
    try {
      server.enqueue(MockResponse().setResponseCode(200))

      assertTrue(deliverableHandler(server).handleEvent(sep24WithdrawalWithRefund("id", "1")))

      val signature = server.takeRequest().getHeader("Signature")!!
      assertTrue(Regex("t=\\d+, s=.+").matches(signature))
    } finally {
      server.shutdown()
    }
  }

  private fun handlerHttpClient(): OkHttpClient {
    val field = ClientStatusCallbackHandler::class.java.getDeclaredField("httpClient")
    field.isAccessible = true
    return field.get(null) as OkHttpClient
  }

  @Test
  fun `handler client disables redirects`() {
    assertFalse(handlerHttpClient().followRedirects)
    assertFalse(handlerHttpClient().followSslRedirects)
  }

  @Test
  fun `handler client keeps its timeouts`() {
    val tenMinutesMillis = 10 * 60 * 1000
    val client = handlerHttpClient()

    assertEquals(tenMinutesMillis, client.connectTimeoutMillis)
    assertEquals(tenMinutesMillis, client.readTimeoutMillis)
    assertEquals(tenMinutesMillis, client.writeTimeoutMillis)
    assertEquals(tenMinutesMillis, client.callTimeoutMillis)
  }

  @Test
  fun `fromSep24Txn restores the request asset from the expected amount asset`() {
    fun txnWithExpectedAsset(asset: String) =
      GetTransactionResponse.builder()
        .id("sep24-id")
        .sep(SEP_24)
        .kind(Kind.WITHDRAWAL)
        .status(COMPLETED)
        .amountExpected(Amount("10", asset))
        .build()

    val issued = ClientStatusCallbackHandler.fromSep24Txn(txnWithExpectedAsset(USDC_ID))
    assertEquals("USDC", issued.requestAssetCode)
    assertEquals(USDC_ISSUER, issued.requestAssetIssuer)

    val native = ClientStatusCallbackHandler.fromSep24Txn(txnWithExpectedAsset("stellar:native"))
    assertEquals("native", native.requestAssetCode)
    Assertions.assertNull(native.requestAssetIssuer)

    val fiat = ClientStatusCallbackHandler.fromSep24Txn(txnWithExpectedAsset("iso4217:USD"))
    Assertions.assertNull(fiat.requestAssetCode)
    Assertions.assertNull(fiat.requestAssetIssuer)
  }

  @Test
  fun `buildHttpRequest delivers a SEP-24 callback for a completed withdrawal with refund payments`() {
    // Resolves an asset exactly as the real service does: a known code and issuer, otherwise null.
    val usdc = mockk<AssetInfo>(relaxed = true)
    every { usdc.significantDecimals } returns 7
    every { assetService.getAsset(any(), any()) } answers
      {
        if (firstArg<String?>() == "USDC" && secondArg<String?>() == USDC_ISSUER) usdc else null
      }
    val refundedEvent = AnchorEvent()
    refundedEvent.transaction =
      GetTransactionResponse.builder()
        .id("sep24-id")
        .sep(SEP_24)
        .kind(Kind.WITHDRAWAL)
        .status(COMPLETED)
        .startedAt(java.time.Instant.now())
        .amountExpected(Amount("1", USDC_ID))
        .amountIn(Amount("1", USDC_ID))
        .amountOut(Amount("1", "iso4217:USD"))
        .refunds(
          Refunds.builder()
            .amountRefunded(Amount("1", USDC_ID))
            .amountFee(Amount("0.1", USDC_ID))
            .payments(
              arrayOf(
                RefundPayment.builder()
                  .id("1")
                  .idType(RefundPayment.IdType.STELLAR)
                  .amount(Amount("0.6", USDC_ID))
                  .fee(Amount("0.1", USDC_ID))
                  .build(),
                RefundPayment.builder()
                  .id("2")
                  .idType(RefundPayment.IdType.STELLAR)
                  .amount(Amount("0.4", USDC_ID))
                  .fee(Amount("0", USDC_ID))
                  .build(),
              )
            )
            .build()
        )
        .build()

    val request = handler.buildHttpRequest(signer, refundedEvent)

    assertNotNull(request)
    val body = okio.Buffer().also { request!!.body!!.writeTo(it) }.readUtf8()
    val transaction = JsonParser.parseString(body).asJsonObject.getAsJsonObject("transaction")
    assertEquals("sep24-id", transaction.get("id").asString)
    assertEquals(true, transaction.get("refunded").asBoolean)
    val refunds = transaction.getAsJsonObject("refunds")
    assertEquals(
      0,
      java.math.BigDecimal("1").compareTo(refunds.get("amount_refunded").asBigDecimal)
    )
    assertEquals(2, refunds.getAsJsonArray("payments").size())
  }

  @Test
  fun `handleEvent should skip and return true when transaction belongs to a different client`() {
    val handlerSpy = spyk(handler)
    event.transaction.clientName = "wallet-a"
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    val result = handlerSpy.handleEvent(event)

    Assertions.assertTrue(result)
    verify(exactly = 0) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  fun `handleEvent should build and send request when transaction clientName matches handler client`() {
    val handlerSpy = spyk(handler)
    event.transaction.clientName = "circle"
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    handlerSpy.handleEvent(event)

    verify(exactly = 1) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  fun `handleEvent should not send callback when transaction is unattributed (clientName and clientDomain both null)`() {
    val handlerSpy = spyk(handler)
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    handlerSpy.handleEvent(event)

    verify(exactly = 0) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  fun `handleEvent should skip customer event when clientName does not match`() {
    val handlerSpy = spyk(handler)
    event.transaction = null
    event.clientName = "wallet-a"
    event.customer = Sep12GetCustomerResponse.builder().build()
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    val result = handlerSpy.handleEvent(event)

    Assertions.assertTrue(result)
    verify(exactly = 0) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  fun `handleEvent should not send callback for unattributed customer event (clientName null)`() {
    val handlerSpy = spyk(handler)
    event.transaction = null
    event.clientName = null
    event.customer = Sep12GetCustomerResponse.builder().build()
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    handlerSpy.handleEvent(event)

    verify(exactly = 0) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  fun `handleEvent should fire for customer event when clientName matches`() {
    val handlerSpy = spyk(handler)
    event.transaction = null
    event.clientName = "circle"
    event.customer = Sep12GetCustomerResponse.builder().build()
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    handlerSpy.handleEvent(event)

    verify(exactly = 1) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  fun `handleEvent should fire for noncustodial client customer event when clientDomain matches`() {
    val nonCustodialClient =
      NonCustodialClient.builder()
        .name("noncustodial-wallet")
        .domains(setOf("wallet.example.com"))
        .callbackUrls(
          CallbackUrls.builder().sep12("https://wallet.example.com/callback/sep12").build()
        )
        .build()
    val ncHandler =
      ClientStatusCallbackHandler(
        secretConfig,
        nonCustodialClient,
        assetService,
        sep6MoreInfoUrlConstructor,
        sep24MoreInfoUrlConstructor,
        mockk(relaxed = true),
      )
    val handlerSpy = spyk(ncHandler)
    event.transaction = null
    event.clientName = null
    event.clientDomain = "wallet.example.com"
    event.customer = Sep12GetCustomerResponse.builder().build()
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    handlerSpy.handleEvent(event)

    verify(exactly = 1) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  fun `handleEvent should fire for noncustodial client when clientDomain matches even if clientName is null`() {
    val nonCustodialClient =
      NonCustodialClient.builder()
        .name("noncustodial-wallet")
        .domains(setOf("wallet.example.com"))
        .callbackUrls(
          CallbackUrls.builder().sep24("https://wallet.example.com/callback/sep24").build()
        )
        .build()
    val ncHandler =
      ClientStatusCallbackHandler(
        secretConfig,
        nonCustodialClient,
        assetService,
        sep6MoreInfoUrlConstructor,
        sep24MoreInfoUrlConstructor,
        mockk(relaxed = true),
      )
    val handlerSpy = spyk(ncHandler)
    event.transaction.clientName = null
    event.transaction.clientDomain = "wallet.example.com"
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    handlerSpy.handleEvent(event)

    verify(exactly = 1) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  fun `handleEvent should skip when neither clientName nor clientDomain matches noncustodial client`() {
    val nonCustodialClient =
      NonCustodialClient.builder()
        .name("noncustodial-wallet")
        .domains(setOf("wallet.example.com"))
        .callbackUrls(
          CallbackUrls.builder().sep24("https://wallet.example.com/callback/sep24").build()
        )
        .build()
    val ncHandler =
      ClientStatusCallbackHandler(
        secretConfig,
        nonCustodialClient,
        assetService,
        sep6MoreInfoUrlConstructor,
        sep24MoreInfoUrlConstructor,
        mockk(relaxed = true),
      )
    val handlerSpy = spyk(ncHandler)
    event.transaction.clientName = "other-wallet"
    event.transaction.clientDomain = "other.example.com"
    every { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) } returns null

    val result = handlerSpy.handleEvent(event)

    Assertions.assertTrue(result)
    verify(exactly = 0) { handlerSpy.buildHttpRequest(any<KeyPair>(), any<AnchorEvent>()) }
  }

  @Test
  @LockAndMockStatic([Sep24Helper::class])
  fun `two handlers bound to different clients - only matching handler fires HTTP callback on SEP-24 withdrawal`() {
    val circleServer = MockWebServer()
    val walletBServer = MockWebServer()
    circleServer.start()
    walletBServer.start()
    try {
      circleServer.enqueue(MockResponse().setResponseCode(200))

      val circleClient =
        CustodialClient.builder()
          .name("circle")
          .signingKeys(setOf(TestAccounts.CUSTODIAL_SIGNING_KEY))
          .callbackUrls(
            CallbackUrls.builder().sep24(circleServer.url("/callback/sep24").toString()).build()
          )
          .allowAnyDestination(false)
          .destinationAccounts(emptySet())
          .build()

      val walletBClient =
        CustodialClient.builder()
          .name("wallet-b")
          .signingKeys(setOf(TestAccounts.CLIENT_SIGNING_KEY))
          .callbackUrls(
            CallbackUrls.builder().sep24(walletBServer.url("/callback/sep24").toString()).build()
          )
          .allowAnyDestination(false)
          .destinationAccounts(emptySet())
          .build()

      val circleHandler =
        ClientStatusCallbackHandler(
          secretConfig,
          circleClient,
          assetService,
          sep6MoreInfoUrlConstructor,
          sep24MoreInfoUrlConstructor,
          mockk(relaxed = true),
        )
      val walletBHandler =
        ClientStatusCallbackHandler(
          secretConfig,
          walletBClient,
          assetService,
          sep6MoreInfoUrlConstructor,
          sep24MoreInfoUrlConstructor,
          mockk(relaxed = true),
        )

      val withdrawalEvent =
        AnchorEvent().apply {
          transaction =
            GetTransactionResponse().apply {
              sep = SEP_24
              kind = Kind.WITHDRAWAL
              status = COMPLETED
              clientName = "circle"
            }
        }

      every { fromTxn(any(), any(), any(), any()) } returns mockk(relaxed = true)

      circleHandler.handleEvent(withdrawalEvent)
      walletBHandler.handleEvent(withdrawalEvent)

      assertEquals(
        1,
        circleServer.requestCount,
        "circle's callback receiver should get exactly one POST"
      )
      assertEquals(
        0,
        walletBServer.requestCount,
        "wallet-b's callback receiver must not receive any request"
      )
    } finally {
      circleServer.shutdown()
      walletBServer.shutdown()
    }
  }

  @Test
  fun `handleEvent should carry patched field values in the actual SEP-31 callback JSON`() {
    // fromSep31Txn's own unit test only asserts on the intermediate Sep31Transaction object,
    // which doesn't prove the field values survive into the JSON actually POSTed to the client --
    // this test drives handleEvent end-to-end and inspects the real request body instead.
    val server = MockWebServer()
    server.start()
    try {
      server.enqueue(MockResponse().setResponseCode(200))

      val circleClient =
        CustodialClient.builder()
          .name("circle")
          .signingKeys(setOf(TestAccounts.CUSTODIAL_SIGNING_KEY))
          .callbackUrls(
            CallbackUrls.builder().sep31(server.url("/callback/sep31").toString()).build()
          )
          .allowAnyDestination(false)
          .destinationAccounts(emptySet())
          .build()

      val sep31Handler =
        ClientStatusCallbackHandler(
          secretConfig,
          circleClient,
          assetService,
          sep6MoreInfoUrlConstructor,
          sep24MoreInfoUrlConstructor,
          mockk(relaxed = true),
        )

      val sep31Event =
        AnchorEvent().apply {
          transaction =
            GetTransactionResponse.builder()
              .id("sep31-id")
              .sep(SEP_31)
              .kind(Kind.RECEIVE)
              .status(PENDING_RECEIVER)
              .clientName("circle")
              .requiredInfoUpdates(listOf("receiver_bank_account"))
              .requiredInfoUpdatesFields(
                mapOf(
                  "receiver_bank_account" to
                    AssetInfo.Field.builder()
                      .description("The receiver's bank account number")
                      .build()
                )
              )
              .fields(mapOf("receiver_bank_account" to "12345"))
              .build()
        }

      sep31Handler.handleEvent(sep31Event)

      val request = server.takeRequest(5, TimeUnit.SECONDS)
      assertNotNull(request, "circle's callback receiver should have gotten a POST")
      val body = JsonParser.parseString(request!!.body.readUtf8()).asJsonObject
      val transaction = body.getAsJsonObject("transaction")
      assertEquals(
        "12345",
        transaction.getAsJsonObject("fields").get("receiver_bank_account").asString,
        "the callback payload must carry the patched field values, not just the intermediate mapping",
      )
      assertEquals(
        "The receiver's bank account number",
        transaction
          .getAsJsonObject("required_info_updates")
          .getAsJsonObject("transaction")
          .getAsJsonObject("receiver_bank_account")
          .get("description")
          .asString,
        "the callback payload must carry the real field metadata, not a humanized placeholder",
      )
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun `redactedJson should strip SEP-31 field values before they reach the logs`() {
    val event =
      AnchorEvent().apply {
        transaction =
          GetTransactionResponse.builder()
            .id("sep31-id")
            .sep(SEP_31)
            .kind(Kind.RECEIVE)
            .status(PENDING_RECEIVER)
            .clientName("circle")
            .requiredInfoUpdates(listOf("receiver_bank_account"))
            .fields(mapOf("receiver_bank_account" to "12345"))
            .build()
      }

    val redacted =
      JsonParser.parseString(ClientStatusCallbackHandler.redactedJson(event)).asJsonObject
    val transaction = redacted.getAsJsonObject("transaction")

    assertEquals("sep31-id", transaction.get("id").asString)
    Assertions.assertFalse(
      transaction.has("fields"),
      "raw field values (e.g. bank account/routing numbers) must not reach the logs",
    )
  }

  @Test
  fun `redactedJson should handle an event with no transaction at all`() {
    val event = AnchorEvent().apply { transaction = null }

    // Must not throw when there's no `transaction` object to redact from (e.g. a SEP-12 customer
    // event).
    val redacted = ClientStatusCallbackHandler.redactedJson(event)

    Assertions.assertFalse(JsonParser.parseString(redacted).asJsonObject.has("transaction"))
  }

  @Test
  fun `fromSep31Txn should map GetTransactionResponse to Sep31Transaction correctly`() {
    // Arrange
    val amountIn = Amount("300.0", "USD")
    val amountOut = Amount("295.0", "USD")
    val feeDetails = FeeDetails("5.0", "USD", emptyList())
    val txnResponse =
      GetTransactionResponse.builder()
        .id("sep31-id")
        .sep(SEP_31)
        .kind(Kind.RECEIVE)
        .status(PENDING_USR_TRANSFER_START)
        .startedAt(java.time.Instant.now())
        .completedAt(java.time.Instant.now())
        .transferReceivedAt(java.time.Instant.now())
        .amountIn(amountIn)
        .amountOut(amountOut)
        .feeDetails(feeDetails)
        .amountExpected(amountIn)
        .sourceAccount("source-account")
        .destinationAccount("dest-account")
        .externalTransactionId("ext-id")
        .memo("memo")
        .memoType("id")
        .clientDomain("client.com")
        .quoteId("quote-id")
        .message("message")
        .requiredInfoUpdates(listOf("receiver_bank_account"))
        .fields(mapOf("receiver_bank_account" to "12345"))
        .build()

    // Act
    val sep31Txn = ClientStatusCallbackHandler.fromSep31Txn(txnResponse)

    // Assert
    assertEquals("sep31-id", sep31Txn.id)
    assertEquals("ext-id", sep31Txn.externalTransactionId)
    assertEquals("pending_user_transfer_start", sep31Txn.status)
    assertEquals("300.0", sep31Txn.amountIn)
    assertEquals("USD", sep31Txn.amountInAsset)
    assertEquals("295.0", sep31Txn.amountOut)
    assertEquals("USD", sep31Txn.amountOutAsset)
    assertEquals(feeDetails, sep31Txn.feeDetails)
    assertEquals("300.0", sep31Txn.amountExpected)
    assertEquals("source-account", sep31Txn.fromAccount)
    assertEquals("dest-account", sep31Txn.toAccount)
    assertEquals("client.com", sep31Txn.clientDomain)
    assertEquals("quote-id", sep31Txn.quoteId)
    assertEquals("message", sep31Txn.requiredInfoMessage)
    // The flat field-name list from GetTransactionResponse is expanded back into the
    // Sep31Info.Fields shape a SEP-31 client callback body expects. No requiredInfoUpdatesFields
    // was supplied here, so it falls back to a humanized description -- see the sibling test below
    // for the case where the real metadata is supplied and must be preferred instead.
    assertEquals(setOf("receiver_bank_account"), sep31Txn.requiredInfoUpdates.transaction.keys)
    assertEquals(
      "Receiver bank account",
      sep31Txn.requiredInfoUpdates.transaction["receiver_bank_account"]!!.description,
    )
    assertEquals(mapOf("receiver_bank_account" to "12345"), sep31Txn.fields)
  }

  @Test
  fun `fromSep31Txn should prefer supplied requiredInfoUpdatesFields metadata over a humanized placeholder`() {
    val txnResponse =
      GetTransactionResponse.builder()
        .id("sep31-id")
        .sep(SEP_31)
        .kind(Kind.RECEIVE)
        .status(PENDING_USR_TRANSFER_START)
        .requiredInfoUpdates(listOf("receiver_bank_account", "receiver_routing_number"))
        .requiredInfoUpdatesFields(
          mapOf(
            "receiver_bank_account" to
              AssetInfo.Field.builder()
                .description("The receiver's bank account number")
                .choices(listOf("SEPA", "SWIFT"))
                .optional(false)
                .build()
            // receiver_routing_number is intentionally left unsupplied to verify it still falls
            // back to the humanized default on its own, independent of the other field.
          )
        )
        .build()

    val sep31Txn = ClientStatusCallbackHandler.fromSep31Txn(txnResponse)

    val bankAccountField = sep31Txn.requiredInfoUpdates.transaction["receiver_bank_account"]!!
    assertEquals("The receiver's bank account number", bankAccountField.description)
    assertEquals(listOf("SEPA", "SWIFT"), bankAccountField.choices)

    assertEquals(
      "Receiver routing number",
      sep31Txn.requiredInfoUpdates.transaction["receiver_routing_number"]!!.description,
    )
  }

  // WIRE-05: a response read from the published key reaches the callback, so the metadata cannot
  // sit in a field the getter does not read
  @Test
  fun `fromSep31Txn should read the metadata published under required_info_updates_fields`() {
    val txnResponse =
      GsonUtils.getInstance()
        .fromJson(
          """
          {
            "id": "sep31-id", "sep": "31", "kind": "receive",
            "status": "pending_sender",
            "required_info_updates": ["receiver_bank_account"],
            "required_info_updates_fields": {
              "receiver_bank_account": {
                "description": "The receiver's bank account number",
                "choices": ["SEPA", "SWIFT"]
              }
            }
          }
          """,
          GetTransactionResponse::class.java,
        )

    val sep31Txn = ClientStatusCallbackHandler.fromSep31Txn(txnResponse)

    val field = sep31Txn.requiredInfoUpdates.transaction["receiver_bank_account"]!!
    assertEquals("The receiver's bank account number", field.description)
    assertEquals(listOf("SEPA", "SWIFT"), field.choices)
  }

  // The wallet server verifies the signature over the UTF-8 bytes of the body it receives. A JVM
  // whose default charset is not UTF-8 (java 17 with no LANG set, as in a bare container) used to
  // sign different bytes for any non-ASCII character. Gradle forces UTF-8 on the test JVM, so the
  // signing runs in a child JVM started with an ASCII default.
  @Test
  fun `test request signature is computed over UTF-8 bytes whatever the default charset`() {
    val keyPair = KeyPair.random()
    val java = File(System.getProperty("java.home"), "bin/java").path
    val process =
      ProcessBuilder(
          java,
          "-Dfile.encoding=US-ASCII",
          "-Dsun.jnu.encoding=US-ASCII",
          "-cp",
          System.getProperty("java.class.path"),
          CallbackSigningProbe::class.java.name,
          String(keyPair.secretSeed),
        )
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().readText()
    assertTrue(process.waitFor(60, TimeUnit.SECONDS)) { "probe JVM did not finish: $output" }
    assertEquals(0, process.exitValue()) { "probe JVM failed: $output" }

    val lines = output.lines().associate { it.substringBefore("=") to it.substringAfter("=") }
    val header = lines["SIGNATURE"]!!
    val match = Regex("^t=(\\d+), s=([A-Za-z0-9+/]+=*)$").matchEntire(header)
    assertNotNull(match, "unexpected Signature header: $header")
    val (t, s) = match!!.destructured

    // The body carries the UTF-8 bytes of the payload, and the signature covers the same bytes.
    assertEquals(hex(NON_ASCII_PAYLOAD.toByteArray(StandardCharsets.UTF_8)), lines["BODY_HEX"])
    val signedText = "$t.wallet.example:8092.$NON_ASCII_PAYLOAD"
    val verifier = KeyPair.fromAccountId(keyPair.accountId)
    assertTrue(
      verifier.verify(signedText.toByteArray(StandardCharsets.UTF_8), Base64.getDecoder().decode(s))
    ) {
      "the signature must verify over the UTF-8 bytes of the signed text"
    }
  }

  private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}

/**
 * A payload with a character outside ASCII, written with an escape so no source encoding matters.
 */
const val NON_ASCII_PAYLOAD = "{\"message\":\"pagamento n\u00e3o confirmado\"}"

/**
 * Runs in a child JVM: signs [NON_ASCII_PAYLOAD] with the production code and prints the header and
 * the request body's bytes, so the parent can check them under a non-UTF-8 default charset.
 */
object CallbackSigningProbe {
  @JvmStatic
  fun main(args: Array<String>) {
    val signer = KeyPair.fromSecretSeed(args[0])
    val request =
      ClientStatusCallbackHandler.buildHttpRequest(
        signer,
        NON_ASCII_PAYLOAD,
        "http://wallet.example:8092/callbacks/sep24",
      )
    val body = okio.Buffer().also { request.body!!.writeTo(it) }.readByteArray()
    println("SIGNATURE=" + request.header("Signature"))
    println("BODY_HEX=" + body.joinToString("") { "%02x".format(it) })
  }
}

private const val USDC_ISSUER = TestAccounts.USDC_ISSUER
private const val USDC_ID = "stellar:USDC:$USDC_ISSUER"
