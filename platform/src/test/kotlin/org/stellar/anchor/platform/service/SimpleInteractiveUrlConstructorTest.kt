package org.stellar.anchor.platform.service

import io.mockk.*
import io.mockk.impl.annotations.MockK
import java.time.Instant
import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.web.util.UriComponentsBuilder
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.callback.CustomerIntegration
import org.stellar.anchor.api.callback.GetCustomerResponse
import org.stellar.anchor.api.callback.PutCustomerRequest
import org.stellar.anchor.api.callback.PutCustomerResponse
import org.stellar.anchor.api.exception.SepNotAuthorizedException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.exception.ServerErrorException
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.auth.JwtService.*
import org.stellar.anchor.auth.Sep24InteractiveUrlJwt
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.client.ClientService
import org.stellar.anchor.client.CustodialClient
import org.stellar.anchor.client.DefaultClientService
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.platform.callback.PlatformIntegrationHelperTest.Companion.TEST_HOME_DOMAIN
import org.stellar.anchor.platform.config.PropertySep24Config
import org.stellar.anchor.platform.controller.sep.CapturingLogger
import org.stellar.anchor.platform.data.JdbcSep24Transaction
import org.stellar.anchor.platform.service.SimpleInteractiveUrlConstructor.FORWARD_KYC_CUSTOMER_TYPE
import org.stellar.anchor.platform.utils.setupMock
import org.stellar.anchor.sep31.Sep31CustomerIdOwnerStore
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log

@Suppress("UNCHECKED_CAST")
@ExtendWith(LockAndMockTest::class)
class SimpleInteractiveUrlConstructorTest {
  companion object {
    private val gson = GsonUtils.getInstance()

    @JvmStatic
    fun sep9Keys(): List<String> =
      org.stellar.anchor.sep9.Sep9Fields.SEP_9_FIELDS.filter {
        it !in
          listOf(
            "photo_id_front",
            "photo_id_back",
            "notary_approval_of_photo_id",
            "photo_proof_residence",
            "family_name",
            "given_name",
          ) && !it.startsWith("organization.")
      }

    @JvmStatic
    private fun constructorTestValues() =
      Stream.of(Arguments.of(SEP24_CONFIG_JSON_1, REQUEST_JSON_1, TXN_JSON_1))
  }

  @MockK(relaxed = true) private lateinit var assetService: AssetService
  @MockK(relaxed = true) private lateinit var secretConfig: SecretConfig
  @MockK(relaxed = true) private lateinit var customerIntegration: CustomerIntegration
  @MockK(relaxed = true) private lateinit var testAsset: AssetInfo
  @MockK(relaxed = true) private lateinit var webAuthJwt: WebAuthJwt
  @MockK(relaxed = true) private lateinit var customerIdOwnerStore: Sep31CustomerIdOwnerStore

  private lateinit var jwtService: JwtService
  private lateinit var sep24Config: PropertySep24Config
  private lateinit var request: HashMap<String, String>
  private lateinit var txn: JdbcSep24Transaction
  private lateinit var clientService: ClientService

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    secretConfig.setupMock()
    clientService = DefaultClientService.fromYamlResourceFile("test_clients.yaml")
    every { testAsset.id } returns
      "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    every { webAuthJwt.homeDomain } returns TEST_HOME_DOMAIN
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().id("123").build()

    jwtService = JwtService(secretConfig)
    sep24Config = gson.fromJson(SEP24_CONFIG_JSON_1, PropertySep24Config::class.java)
    request = gson.fromJson(REQUEST_JSON_1, HashMap::class.java) as HashMap<String, String>
    txn = gson.fromJson(TXN_JSON_1, JdbcSep24Transaction::class.java)
  }

  @ParameterizedTest
  @MethodSource("constructorTestValues")
  fun `test correct constructor`(configJson: String, requestJson: String, txnJson: String) {
    val testConfig = gson.fromJson(configJson, PropertySep24Config::class.java)
    val testRequest = gson.fromJson(requestJson, HashMap::class.java)
    val testTxn = gson.fromJson(txnJson, JdbcSep24Transaction::class.java)

    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        testConfig,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )

    var jwt =
      parseJwtFromUrl(
        constructor.construct(
          testTxn,
          testRequest as HashMap<String, String>?,
          testAsset,
          webAuthJwt,
        )
      )
    testJwt(jwt)
    var claims = jwt.claims
    assertEquals("GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO:1234", jwt.sub)
    assertEquals("lobstr.co", claims[CLIENT_DOMAIN] as String)
    assertEquals("lobstr", claims[CLIENT_NAME] as String)
    assertEquals(TEST_HOME_DOMAIN, claims[HOME_DOMAIN])

    // Unknown client domain
    testTxn.webAuthAccountMemo = null
    testTxn.clientDomain = "unknown.com"
    jwt = parseJwtFromUrl(constructor.construct(testTxn, testRequest, testAsset, webAuthJwt))
    claims = jwt.claims
    testJwt(jwt)
    assertEquals("GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO", jwt.sub)
    assertEquals("unknown.com", claims["client_domain"] as String)
    assertEquals(TEST_HOME_DOMAIN, claims[HOME_DOMAIN])
    assertNull(claims["client_name"])

    // Custodial wallet
    testTxn.webAuthAccount = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    testTxn.webAuthAccountMemo = "1234"
    testTxn.clientDomain = null
    jwt = parseJwtFromUrl(constructor.construct(testTxn, testRequest, testAsset, webAuthJwt))
    claims = jwt.claims
    testJwt(jwt)
    assertEquals("GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP:1234", jwt.sub)
    assertEquals(TEST_HOME_DOMAIN, claims[HOME_DOMAIN])
    assertNull(claims["client_domain"])
    assertEquals("some-wallet", claims["client_name"] as String)
  }

  private fun newConstructor() =
    SimpleInteractiveUrlConstructor(
      assetService,
      clientService,
      sep24Config,
      customerIntegration,
      jwtService,
      customerIdOwnerStore,
    )

  // HackerOne #4268606 (ANCHOR-1635): the SEP-9 values are written again as the PUT /customer
  // body, and Gson escapes each control character as six characters.
  private fun forwardingEnabled(): CapturingForwarder {
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account } returns "test_account"
    every { webAuthJwt.ownerMemo } returns "123"
    every { webAuthJwt.ownerKey } returns "test_account"
    val captured = slot<PutCustomerRequest>()
    every { customerIntegration.putCustomer(capture(captured)) } returns
      PutCustomerResponse.builder().id("forwarded-customer-id").build()
    every { customerIntegration.getCustomer(any()) } returns null
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) } returns true
    return CapturingForwarder(captured)
  }

  private class CapturingForwarder(val captured: CapturingSlot<PutCustomerRequest>)

  private fun assertNoCallback() {
    verify(exactly = 0) { customerIntegration.getCustomer(any()) }
    verify(exactly = 0) { customerIntegration.putCustomer(any()) }
  }

  private fun depositRequest(vararg extra: Pair<String, String>) =
    HashMap<String, String>().apply {
      put("asset_code", "USDC")
      put("account", "test_account")
      put("amount", "100")
      putAll(extra)
    }

  private fun withdrawRequest(vararg extra: Pair<String, String>) =
    HashMap<String, String>().apply {
      put("asset_code", "USDC")
      put("account", "test_account")
      putAll(extra)
    }

  @Test
  fun `a 1 MiB SEP-9 value is refused before any callback, on the deposit and the withdraw shape`() {
    forwardingEnabled()
    val bean = java.lang.management.ManagementFactory.getThreadMXBean()
    val sun = bean as? com.sun.management.ThreadMXBean
    org.junit.jupiter.api.Assumptions.assumeTrue(
      sun != null && sun.isThreadAllocatedMemorySupported
    )
    val value = "\u0001".repeat(1_048_576)

    for (shape in
      listOf(depositRequest("first_name" to value), withdrawRequest("first_name" to value))) {
      val before = sun!!.getThreadAllocatedBytes(Thread.currentThread().id)
      val ex =
        assertThrows<SepValidationException> {
          newConstructor().construct(txn, shape, testAsset, webAuthJwt)
        }
      val after = sun.getThreadAllocatedBytes(Thread.currentThread().id)
      assertEquals("first_name exceeds 1024 characters", ex.message)
      assertTrue(after - before < 1_048_576, "allocated ${after - before} bytes")
    }
    assertNoCallback()
  }

  @Test
  fun `a SEP-9 value of exactly 1024 characters is forwarded unchanged`() {
    val forwarder = forwardingEnabled()
    val value = "a".repeat(1024)

    newConstructor().construct(txn, depositRequest("first_name" to value), testAsset, webAuthJwt)

    assertEquals(value, forwarder.captured.captured.firstName)
  }

  @Test
  fun `a SEP-9 value of 1025 characters is refused and never forwarded`() {
    forwardingEnabled()

    assertThrows<SepValidationException> {
      newConstructor()
        .construct(txn, depositRequest("first_name" to "a".repeat(1025)), testAsset, webAuthJwt)
    }

    assertNoCallback()
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.MethodSource("sep9Keys")
  fun `every SEP-9 key forwarded as a String is refused at 1025 characters and named in the message`(
    key: String
  ) {
    forwardingEnabled()

    val ex =
      assertThrows<SepValidationException> {
        newConstructor()
          .construct(txn, depositRequest(key to "a".repeat(1025)), testAsset, webAuthJwt)
      }

    assertEquals("$key exceeds 1024 characters", ex.message)
    assertNoCallback()
  }

  @Test
  fun `an oversized value under a key that is not SEP-9 is neither refused nor forwarded`() {
    val forwarder = forwardingEnabled()

    newConstructor()
      .construct(
        txn,
        depositRequest("zz_note" to "\u0001".repeat(1_048_576), "first_name" to "John"),
        testAsset,
        webAuthJwt,
      )

    val expected =
      PutCustomerRequest.builder()
        .type(FORWARD_KYC_CUSTOMER_TYPE)
        .account("test_account")
        .memo("123")
        .memoType("id")
        .firstName("John")
        .build()
    assertEquals(expected, forwarder.captured.captured)
    verify(exactly = 1) { customerIntegration.putCustomer(any()) }
  }

  @Test
  fun `with forwarding disabled an oversized SEP-9 value is neither refused nor sent`() {
    sep24Config.kycFieldsForwarding.isEnabled = false

    newConstructor()
      .construct(
        txn,
        depositRequest("first_name" to "\u0001".repeat(1_048_576)),
        testAsset,
        webAuthJwt,
      )

    assertNoCallback()
  }

  @Test
  fun `the forwarded request equals the one built through a JSON string for every String SEP-9 key`() {
    val forwarder = forwardingEnabled()
    // the SEP-9 keys that are byte[] on PutCustomerRequest are not Strings in a SEP-24 request
    val binary =
      setOf(
        "photo_id_front",
        "photo_id_back",
        "notary_approval_of_photo_id",
        "photo_proof_residence",
      )
    val values = linkedMapOf<String, String>()
    org.stellar.anchor.sep9.Sep9Fields.SEP_9_FIELDS.filter { it !in binary }
      .forEachIndexed { i, key -> values[key] = "v$i-" + "x".repeat(i) + "é\"<&" }

    newConstructor()
      .construct(txn, depositRequest(*values.toList().toTypedArray()), testAsset, webAuthJwt)

    val expected = gson.fromJson(gson.toJson(values), PutCustomerRequest::class.java)
    expected.type = FORWARD_KYC_CUSTOMER_TYPE
    expected.account = "test_account"
    expected.memo = "123"
    expected.memoType = "id"
    assertEquals(expected, forwarder.captured.captured)
    // spot checks that the comparison is not vacuous
    assertEquals(values["first_name"], forwarder.captured.captured.firstName)
    assertEquals(values["bank_account_number"], forwarder.captured.captured.bankAccountNumber)
  }

  @Test
  fun `the forwarded request of a caller without an owner memo carries no memo`() {
    val forwarder = forwardingEnabled()
    every { webAuthJwt.ownerMemo } returns null

    newConstructor()
      .construct(
        txn,
        depositRequest("first_name" to "John", "email_address" to "j@example.com"),
        testAsset,
        webAuthJwt,
      )

    val expected =
      PutCustomerRequest.builder()
        .type(FORWARD_KYC_CUSTOMER_TYPE)
        .account("test_account")
        .firstName("John")
        .emailAddress("j@example.com")
        .build()
    assertEquals(expected, forwarder.captured.captured)
  }

  @Test
  fun `a 100 KiB base64 photo is forwarded unchanged and is not refused`() {
    val forwarder = forwardingEnabled()
    val photo = ByteArray(100 * 1024) { (it % 251).toByte() }
    val base64 = java.util.Base64.getEncoder().encodeToString(photo)
    assertTrue(base64.length > 1024)

    newConstructor()
      .construct(
        txn,
        depositRequest("first_name" to "John", "photo_id_front" to base64),
        testAsset,
        webAuthJwt,
      )

    assertTrue(photo.contentEquals(forwarder.captured.captured.photoIdFront))
    assertEquals("John", forwarder.captured.captured.firstName)
  }

  @Test
  fun `an oversized value under a SEP-9 key that is not forwarded is not refused and is not copied through a JSON string`() {
    val forwarder = forwardingEnabled()
    val bean = java.lang.management.ManagementFactory.getThreadMXBean()
    val sun = bean as? com.sun.management.ThreadMXBean
    org.junit.jupiter.api.Assumptions.assumeTrue(
      sun != null && sun.isThreadAllocatedMemorySupported
    )
    // These keys are not bounded (PutCustomerRequest has no field for them), so only the copy keeps
    // them cheap: through a JSON string, 1 MiB of 0x01 costs about 25 MiB.
    val request =
      depositRequest(
        "organization.name" to "\u0001".repeat(1_048_576),
        "first_name" to "John",
      )
    // warm up so class loading and lazy initialisation do not count
    newConstructor().construct(txn, request, testAsset, webAuthJwt)

    val before = sun!!.getThreadAllocatedBytes(Thread.currentThread().id)
    newConstructor().construct(txn, request, testAsset, webAuthJwt)
    val after = sun.getThreadAllocatedBytes(Thread.currentThread().id)

    assertEquals("John", forwarder.captured.captured.firstName)
    assertTrue(after - before < 1_048_576, "allocated ${after - before} bytes")
  }

  // ANCHOR-1540 (HackerOne #4207658 follow-up): the token data is built from the SEP-24 request
  // body, which Sep24Controller no longer logs; this line must not write its values either.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test the token data DEBUG line omits request values and keeps the key names`() {
    val logger = CapturingLogger()
    every { Log.getLogger() } returns logger
    request["customer_id"] = "cust-4207658"
    request["amount"] = "100.4207"
    // the customer id is the authenticated client's own, so the ownership check lets it through
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().id("cust-4207658").build()

    newConstructor().construct(txn, request, testAsset, webAuthJwt)

    val attaching = logger.debugLines.filter { it.startsWith("Attaching data to the token") }
    assertEquals(1, attaching.size)
    val allLogged = logger.debugLines.joinToString("\n")
    assertFalse(allLogged.contains("cust-4207658"))
    assertFalse(allLogged.contains("100.4207"))
    assertFalse(allLogged.contains("john_doe@stellar.org"))
    // the names of the attached fields stay visible
    assertTrue(attaching.single().contains("customer_id"))
    assertTrue(attaching.single().contains("amount"))
  }

  @Test
  fun `data client_domain is absent when the transaction has no verified client_domain even if the request carries one`() {
    txn.clientDomain = null
    request["client_domain"] = "lobstr.co"

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    val data = jwt.claims()["data"] as Map<String, String>
    assertFalse(data.containsKey("client_domain"))
    assertNull(jwt.claims()["client_domain"])
  }

  @Test
  fun `data client_domain is the transaction client_domain, not the request value`() {
    txn.clientDomain = "wallet.example"
    request["client_domain"] = "lobstr.co"

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    val data = jwt.claims()["data"] as Map<String, String>
    assertEquals("wallet.example", data["client_domain"])
    assertEquals("wallet.example", jwt.claims()["client_domain"])
  }

  @Test
  fun `data client_domain is the transaction client_domain when the request carries none`() {
    txn.clientDomain = "wallet.example"
    request.remove("client_domain")

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    val data = jwt.claims()["data"] as Map<String, String>
    assertEquals("wallet.example", data["client_domain"])
  }

  private fun givenCaller(clientName: String?) {
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns(null)
    every { webAuthJwt.clientName }.returns(clientName)
    every { webAuthJwt.ownerKey }.returns("${clientName ?: "none"}:test_account")
  }

  @Test
  fun `a customer_id claimed by another owner is refused and no interactive url is returned`() {
    givenCaller(null)
    every { customerIdOwnerStore.isClaimed("123") }.returns(true)
    every { customerIdOwnerStore.verify("123", any(), any()) }.returns(false)

    val ex =
      assertThrows(SepNotAuthorizedException::class.java) {
        newConstructor().construct(txn, request, testAsset, webAuthJwt)
      }

    assertEquals("customer id already claimed by another client", ex.message)
  }

  @Test
  fun `a customer_id claimed by the caller is signed unchanged`() {
    givenCaller("vibrant")
    every { customerIdOwnerStore.isClaimed("123") }.returns(true)
    every { customerIdOwnerStore.verify("123", "vibrant:test_account", null) }.returns(true)

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    assertEquals("123", (jwt.claims()["data"] as Map<String, String>)["customer_id"])
  }

  @Test
  fun `a customer_id claimed by a memo-bearing caller is verified with the owner memo`() {
    givenCaller("vibrant")
    every { webAuthJwt.ownerMemo }.returns("42")
    every { customerIdOwnerStore.isClaimed("123") }.returns(true)
    every { customerIdOwnerStore.verify("123", "vibrant:test_account", "42") }.returns(true)
    every { customerIdOwnerStore.verify("123", "vibrant:test_account", null) }.returns(false)

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    assertEquals("123", (jwt.claims()["data"] as Map<String, String>)["customer_id"])
  }

  @Test
  fun `an empty request client_domain is not signed when the transaction has none`() {
    txn.clientDomain = null
    request["client_domain"] = ""

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    assertFalse((jwt.claims()["data"] as Map<String, String>).containsKey("client_domain"))
  }

  @Test
  fun `an unclaimed customer_id owned by the caller is signed after a business-server check`() {
    givenCaller("vibrant")
    every { customerIdOwnerStore.isClaimed("123") }.returns(false)
    every { customerIntegration.getCustomer(any()) }
      .returns(GetCustomerResponse.builder().id("123").build())

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    assertEquals("123", (jwt.claims()["data"] as Map<String, String>)["customer_id"])
    verify(exactly = 1) { customerIntegration.getCustomer(any()) }
    verify(exactly = 0) { customerIdOwnerStore.verify(any(), any(), any()) }
  }

  @Test
  fun `an unclaimed customer_id not owned by the caller is refused`() {
    givenCaller("vibrant")
    every { customerIdOwnerStore.isClaimed("123") }.returns(false)
    every { customerIntegration.getCustomer(any()) }.returns(null)

    assertThrows(SepNotAuthorizedException::class.java) {
      newConstructor().construct(txn, request, testAsset, webAuthJwt)
    }
  }

  @Test
  fun `a claimed customer_id with a legacy owner key is signed when the business server confirms it`() {
    givenCaller("vibrant")
    every { customerIdOwnerStore.isClaimed("123") }.returns(true)
    every { customerIdOwnerStore.verify("123", any(), any()) }.returns(false)
    every { customerIntegration.getCustomer(any()) }
      .returns(GetCustomerResponse.builder().id("123").build())
    every { customerIdOwnerStore.getCreatorMemo("123") }.returns(null)
    every { customerIdOwnerStore.reconcileLegacyKey("123", "vibrant", null, any(), null) }
      .returns(true)

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    assertEquals("123", (jwt.claims()["data"] as Map<String, String>)["customer_id"])
  }

  @Test
  fun `a claimed customer_id whose legacy owner cannot be confirmed is refused`() {
    givenCaller("vibrant")
    every { customerIdOwnerStore.isClaimed("123") }.returns(true)
    every { customerIdOwnerStore.verify("123", any(), any()) }.returns(false)
    every { customerIntegration.getCustomer(any()) }
      .returns(GetCustomerResponse.builder().id("999").build())

    assertThrows(SepNotAuthorizedException::class.java) {
      newConstructor().construct(txn, request, testAsset, webAuthJwt)
    }
  }

  @Test
  fun `an empty customer_id triggers no ownership lookup and is not signed`() {
    givenCaller("vibrant")
    request["customer_id"] = ""

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    assertFalse((jwt.claims()["data"] as Map<String, String>).containsKey("customer_id"))
    verify(exactly = 0) { customerIdOwnerStore.isClaimed(any()) }
  }

  @Test
  fun `an absent customer_id triggers no ownership lookup and is not signed`() {
    givenCaller("vibrant")
    request.remove("customer_id")

    val jwt = parseJwtFromUrl(newConstructor().construct(txn, request, testAsset, webAuthJwt))

    assertFalse((jwt.claims()["data"] as Map<String, String>).containsKey("customer_id"))
    verify(exactly = 0) { customerIdOwnerStore.isClaimed(any()) }
  }

  @Test
  fun `a failure of the ownership store while verifying a claimed customer_id is not swallowed`() {
    givenCaller("vibrant")
    every { customerIdOwnerStore.isClaimed("123") }.returns(true)
    every { customerIdOwnerStore.verify("123", any(), any()) }
      .throws(IllegalStateException("store down"))

    assertThrows(IllegalStateException::class.java) {
      newConstructor().construct(txn, request, testAsset, webAuthJwt)
    }
  }

  @Test
  fun `when kycFieldsForwarding is enabled, the customerIntegration should receive the kyc fields`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    val capturedPutCustomerRequest = slot<PutCustomerRequest>()
    every { customerIntegration.putCustomer(capture(capturedPutCustomerRequest)) } returns
      PutCustomerResponse.builder().id("forwarded-customer-id").build()
    every { customerIntegration.getCustomer(any()) } returns null
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) } returns true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns("123")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns("123")
    every { webAuthJwt.clientName }.returns(null)
    every { webAuthJwt.ownerKey }.returns("test_account")
    constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)
    assertEquals(capturedPutCustomerRequest.captured.type, FORWARD_KYC_CUSTOMER_TYPE)
    assertEquals(capturedPutCustomerRequest.captured.firstName, request.get("first_name"))
    assertEquals(capturedPutCustomerRequest.captured.lastName, request.get("last_name"))
    assertEquals(capturedPutCustomerRequest.captured.emailAddress, request.get("email_address"))
    assertEquals("test_account", capturedPutCustomerRequest.captured.account)
    assertEquals("123", capturedPutCustomerRequest.captured.memo)
    assertEquals("id", capturedPutCustomerRequest.captured.memoType)
  }

  @Test
  fun `when kycFieldsForwarding is disabled, the customerIntegration should not receive the kyc fields`() {
    val customerIntegration: CustomerIntegration = mockk()
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().id("123").build()
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = false
    constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)
    verify(exactly = 0) { customerIntegration.putCustomer(any()) }
  }

  @Test
  fun `when kycFieldsForwarding is enabled, the forwarded customer id is claimed for the caller`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("forwarded-customer-id").build()
    every { customerIntegration.getCustomer(any()) } returns null
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) } returns true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns("123")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns("123")
    every { webAuthJwt.clientName }.returns(null)
    every { webAuthJwt.ownerKey }.returns("test_account")

    constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim("forwarded-customer-id", "test_account", "123")
    }
  }

  @Test
  fun `when the forwarded id is genuinely new, the callback confirms it before claiming it`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("new-customer-id").build()
    every { customerIdOwnerStore.isClaimed("new-customer-id") } returns false
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().id("new-customer-id").build()
    every { customerIdOwnerStore.verifyOrClaim("new-customer-id", "test_account", "123") } returns
      true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns("123")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns("123")
    every { webAuthJwt.clientName }.returns(null)
    every { webAuthJwt.ownerKey }.returns("test_account")

    assertDoesNotThrow {
      constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)
    }
    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim("new-customer-id", "test_account", "123")
    }
  }

  @Test
  fun `when the forwarded customer id is already claimed by another client, construct throws`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("forwarded-customer-id").build()
    every { customerIntegration.getCustomer(any()) } returns null
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) } returns false
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns("123")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns("123")
    every { webAuthJwt.clientName }.returns(null)

    assertThrows(SepNotAuthorizedException::class.java) {
      constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)
    }
  }

  @Test
  fun `when the pre-check callback lookup fails with a server error, construct aborts without writing`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    every { customerIntegration.getCustomer(any()) } throws RuntimeException("callback unavailable")
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns("123")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns("123")
    every { webAuthJwt.clientName }.returns(null)

    assertThrows(ServerErrorException::class.java) {
      constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)
    }
    verify(exactly = 0) { customerIntegration.putCustomer(any()) }
  }

  @Test
  fun `when the business server resolves the KYC fields to a different unclaimed customer, construct throws instead of claiming it`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("deduped-existing-customer-id").build()
    every { customerIdOwnerStore.isClaimed("deduped-existing-customer-id") } returns false
    every { customerIdOwnerStore.isClaimed("some-other-customer-id") } returns false
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().id("some-other-customer-id").build()
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns("123")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns("123")
    every { webAuthJwt.clientName }.returns(null)

    assertThrows(SepNotAuthorizedException::class.java) {
      constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)
    }
    verify(exactly = 0) { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) }
  }

  @Test
  fun `when the jwt carries a client_name claim, the forwarded id is claimed under that client name`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("forwarded-customer-id").build()
    every { customerIntegration.getCustomer(any()) } returns null
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) } returns true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns(null)
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns(null)
    every { webAuthJwt.clientName }.returns("vibrant")
    every { webAuthJwt.ownerKey }.returns("vibrant:test_account")

    constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim("forwarded-customer-id", "vibrant:test_account", null)
    }
  }

  @Test
  fun `when the client is custodial, the forwarded id is claimed under the bare client name`() {
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    val custodialClients: ClientService = mockk(relaxed = true)
    every { custodialClients.getClientConfigByName("vibrant") } returns
      CustodialClient.builder().name("vibrant").signingKeys(setOf("test_account")).build()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("forwarded-customer-id").build()
    every { customerIntegration.getCustomer(any()) } returns null
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) } returns true
    every { customerIdOwnerStore.verify(any(), "vibrant", "123") } returns true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        custodialClients,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns("123")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns("123")
    every { webAuthJwt.clientName }.returns("vibrant")
    every { webAuthJwt.ownerKey }.returns("vibrant:test_account")

    constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim("forwarded-customer-id", "vibrant", "123")
    }
  }

  @Test
  fun `when the forwarded id is already claimed by a custodial client, it is verified under the client name`() {
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    val custodialClients: ClientService = mockk(relaxed = true)
    every { custodialClients.getClientConfigByName("vibrant") } returns
      CustodialClient.builder().name("vibrant").signingKeys(setOf("test_account")).build()
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().id("claimed-customer-id").build()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("claimed-customer-id").build()
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verify("claimed-customer-id", "vibrant", "123") } returns true
    every { customerIdOwnerStore.verify("123", "vibrant", "123") } returns true
    every { customerIdOwnerStore.verifyOrClaim("claimed-customer-id", "vibrant", "123") } returns
      true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        custodialClients,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns("123")
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns("123")
    every { webAuthJwt.clientName }.returns("vibrant")
    every { webAuthJwt.ownerKey }.returns("vibrant:test_account")

    constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)

    verify(exactly = 1) { customerIdOwnerStore.verify("claimed-customer-id", "vibrant", "123") }
  }

  @Test
  fun `when the forwarded id is a legacy wallet-only key, the callback confirms it and it is reconciled`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("legacy-customer-id").build()
    every { customerIdOwnerStore.isClaimed("legacy-customer-id") } returns true
    every { customerIntegration.getCustomer(any()) } returns
      GetCustomerResponse.builder().id("legacy-customer-id").build()
    every {
      customerIdOwnerStore.verify("legacy-customer-id", "vibrant:test_account", null)
    } returns false
    every {
      customerIdOwnerStore.verifyOrClaim("legacy-customer-id", "vibrant:test_account", null)
    } returns false
    every { customerIdOwnerStore.getCreatorMemo("legacy-customer-id") } returns null
    every {
      customerIdOwnerStore.reconcileLegacyKey(
        "legacy-customer-id",
        "vibrant",
        null,
        "vibrant:test_account",
        null,
      )
    } returns true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    every { webAuthJwt.account }.returns("test_account")
    every { webAuthJwt.accountMemo }.returns(null)
    every { webAuthJwt.ownerAccount }.returns("test_account")
    every { webAuthJwt.ownerMemo }.returns(null)
    every { webAuthJwt.clientName }.returns("vibrant")
    every { webAuthJwt.ownerKey }.returns("vibrant:test_account")

    assertDoesNotThrow {
      constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)
    }
  }

  @Test
  fun `when a custodial client authenticates with a muxed account and the jwt carries no client_name, ownership uses the muxed owner account rather than a re-resolved client name`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    every { customerIntegration.putCustomer(any()) } returns
      PutCustomerResponse.builder().id("forwarded-customer-id").build()
    every { customerIntegration.getCustomer(any()) } returns null
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) } returns true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    val baseAccountRegisteredAsSomeWallet =
      "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    every { webAuthJwt.account }.returns(baseAccountRegisteredAsSomeWallet)
    every { webAuthJwt.accountMemo }.returns(null)
    every { webAuthJwt.ownerAccount }
      .returns("MDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPPAAAAAAAAAAAAJEUC")
    every { webAuthJwt.ownerMemo }.returns(null)
    every { webAuthJwt.clientName }.returns(null)
    every { webAuthJwt.ownerKey }
      .returns("MDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPPAAAAAAAAAAAAJEUC")

    constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)

    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "forwarded-customer-id",
        "MDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPPAAAAAAAAAAAAJEUC",
        null,
      )
    }
  }

  @Test
  fun `when a custodial client authenticates with a muxed account, the forwarded customer callback receives the muxed owner memo, not the account memo`() {
    request.remove("customer_id")
    val customerIntegration: CustomerIntegration = mockk()
    val customerIdOwnerStore: Sep31CustomerIdOwnerStore = mockk()
    val putRequestSlot = slot<PutCustomerRequest>()
    every { customerIntegration.putCustomer(capture(putRequestSlot)) } returns
      PutCustomerResponse.builder().id("forwarded-customer-id").build()
    every { customerIntegration.getCustomer(any()) } returns null
    every { customerIdOwnerStore.isClaimed(any()) } returns true
    every { customerIdOwnerStore.verifyOrClaim(any(), any(), any()) } returns true
    val constructor =
      SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        customerIdOwnerStore,
      )
    sep24Config.kycFieldsForwarding.isEnabled = true
    val baseAccountRegisteredAsSomeWallet =
      "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    every { webAuthJwt.account }.returns(baseAccountRegisteredAsSomeWallet)
    every { webAuthJwt.accountMemo }.returns(null)
    every { webAuthJwt.ownerAccount }
      .returns("MDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPPAAAAAAAAAAAAJEUC")
    every { webAuthJwt.ownerMemo }.returns("42")
    every { webAuthJwt.clientName }.returns(null)
    every { webAuthJwt.ownerKey }
      .returns("MDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPPAAAAAAAAAAAAJEUC")

    constructor.construct(txn, request as HashMap<String, String>?, testAsset, webAuthJwt)

    assertEquals(baseAccountRegisteredAsSomeWallet, putRequestSlot.captured.account)
    assertEquals("42", putRequestSlot.captured.memo)
    verify(exactly = 1) {
      customerIdOwnerStore.verifyOrClaim(
        "forwarded-customer-id",
        "MDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPPAAAAAAAAAAAAJEUC",
        "42",
      )
    }
  }

  private fun parseJwtFromUrl(url: String?): Sep24InteractiveUrlJwt {
    val params = UriComponentsBuilder.fromUriString(url!!).build().queryParams
    val cipher = params["token"]!![0]
    return jwtService.decode(cipher, Sep24InteractiveUrlJwt::class.java)
  }

  private fun testJwt(jwt: Sep24InteractiveUrlJwt) {
    val claims = jwt.claims()
    assertEquals("txn_123", jwt.jti as String)
    assertTrue(Instant.ofEpochSecond(jwt.exp).isAfter(Instant.now()))

    // Transaction data
    val data = claims["data"] as Map<String, String>
    assertEquals("DEPOSIT", data["kind"] as String)
    assertEquals("100", data["amount"] as String)
    assertEquals("en", data["lang"] as String)
    assertEquals("123", data["customer_id"] as String)
    assertEquals(
      "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
      data["asset"] as String,
    )
    assertEquals("en", data["lang"] as String)
    assertNull(data["email_address"])

    // Name is in request but not in transaction. It must not be included.
    assertNull(data["name"])
  }
}

private const val SEP24_CONFIG_JSON_1 =
  """
{
  "enabled": false,
  "interactiveUrl": {
    "baseUrl": "http://localhost:8080/sep24/interactive",
    "jwtExpiration": 600,
    "txnFields": [
      "kind",
      "amount_in",
      "amount_in_asset",
      "asset_code"
    ]
  },
  "kycFieldsForwarding": {
    "enabled": false
  }
}
"""

private const val REQUEST_JSON_1 =
  """
{
  "name": "John Doe",
  "first_name": "John",
  "last_name": "Doe",
  "email_address": "john_doe@stellar.org",
  "lang": "en",
  "customer_id": "123",  
  "amount": "100"
}
"""

private const val TXN_JSON_1 =
  """
{
  "id": "123",
  "transaction_id": "txn_123",
  "status": "incomplete",
  "kind" : "deposit",
  "web_auth_account": "GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO",
  "web_auth_account_memo": "1234",
  "amount_in": "100",
  "amount_in_asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
  "client_domain": "lobstr.co"
}  
"""
