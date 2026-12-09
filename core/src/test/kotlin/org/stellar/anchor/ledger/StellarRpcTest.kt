package org.stellar.anchor.ledger

import io.mockk.*
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.stellar.anchor.api.exception.AccountNotFoundException
import org.stellar.anchor.config.RpcAuthConfig
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.anchor.util.GsonUtils
import org.stellar.sdk.KeyPair
import org.stellar.sdk.SorobanServer
import org.stellar.sdk.StrKey
import org.stellar.sdk.exception.UnknownResponseException
import org.stellar.sdk.responses.sorobanrpc.GetLedgerEntriesResponse
import org.stellar.sdk.responses.sorobanrpc.GetTransactionResponse
import org.stellar.sdk.xdr.LedgerEntry
import org.stellar.sdk.xdr.LedgerEntryType
import org.stellar.sdk.xdr.LedgerKey
import org.stellar.sdk.xdr.OperationType

class StellarRpcTest {

  private val testStellarRpcUrl = "https://horizon-testnet.stellar.org"
  private val testNetworkPassphrase = "Test SDF Network ; September 2015"

  private val gson = GsonUtils.getInstance()
  private lateinit var stellarRpc: StellarRpc
  private lateinit var sorobanServer: SorobanServer
  val stellarNetworkConfig = mockk<StellarNetworkConfig>()

  @BeforeEach
  fun setUp() {
    every { stellarNetworkConfig.rpcUrl } returns testStellarRpcUrl
    every { stellarNetworkConfig.stellarNetworkPassphrase } returns testNetworkPassphrase

    sorobanServer = mockk<SorobanServer>()
    stellarRpc = StellarRpc(stellarNetworkConfig.rpcUrl)
    stellarRpc.sorobanServer = sorobanServer
  }

  @Test
  fun `test hasTrustline() is true`() {
    val capturedKeys = slot<Collection<LedgerKey>>()
    every { sorobanServer.getLedgerEntries(capture(capturedKeys)) } returns
      gson.fromJson(trustlineTestResponse, GetLedgerEntriesResponse::class.java)

    val result =
      stellarRpc.hasTrustline(
        "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG",
        "USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
      )

    assertTrue(result)
    verify(exactly = 1) { sorobanServer.getLedgerEntries(any()) }

    val keys = capturedKeys.captured
    assertEquals(1, keys.size)
    val key = keys.first()
    assertNotNull(key.trustLine)
    assertEquals(
      "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG",
      StrKey.encodeEd25519PublicKey(key.trustLine?.accountID?.accountID?.ed25519?.uint256),
    )
  }

  @Test
  fun `test hasTrustline() is false`() {
    val emptyResponse = mockk<GetLedgerEntriesResponse>()
    every { emptyResponse.entries } returns emptyList()
    every { sorobanServer.getLedgerEntries(any()) } returns emptyResponse

    val result =
      stellarRpc.hasTrustline(
        "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG",
        "USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
      )

    assertFalse(result)
    verify(exactly = 1) { sorobanServer.getLedgerEntries(any()) }
  }

  @Test
  fun `test getAccount()`() {
    val capturedKeys = slot<Collection<LedgerKey>>()
    every { sorobanServer.getLedgerEntries(capture(capturedKeys)) } returns
      gson.fromJson(accountTestResponse, GetLedgerEntriesResponse::class.java)

    val result = stellarRpc.getAccount("GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG")

    assertEquals(result.accountId, "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG")
    assertEquals(result.thresholds.getLow(), 0)
    assertEquals(result.thresholds.getMedium(), 0)
    assertEquals(result.thresholds.getHigh(), 0)
    assertEquals(result.signers[0].key, "GATEYCIMJZ2F6Y437QSYH4XFQ6HLD5YP4MBJZFFPZVEQDJOY4QTCB7BB")
    assertEquals(result.signers[1].key, "GC6X2ANA2OS3O2ESHUV6X44NH6J46EP2EO2JB7563Y7DYOIXFKHMHJ5O")
    assertEquals(result.signers[2].key, "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG")

    verify(exactly = 1) { sorobanServer.getLedgerEntries(any()) }

    val keys = capturedKeys.captured
    assertEquals(1, keys.size)
    val key = keys.first()
    assertNotNull(key.account)
    assertEquals(
      "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG",
      StrKey.encodeEd25519PublicKey(key.account?.accountID?.accountID?.ed25519?.uint256),
    )
  }

  @Test
  fun `getAccount throws AccountNotFoundException when account does not exist`() {
    val emptyResponse = mockk<GetLedgerEntriesResponse>()
    every { emptyResponse.entries } returns emptyList()
    every { sorobanServer.getLedgerEntries(any()) } returns emptyResponse

    assertThrows<AccountNotFoundException> {
      stellarRpc.getAccount("GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG")
    }
  }

  @Test
  fun `getAccount encodes non-ed25519 signers without NPE`() {
    val accountId = "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG"
    val hashXBytes = ByteArray(32) { it.toByte() }

    val signerKey =
      org.stellar.sdk.xdr.SignerKey().apply {
        discriminant = org.stellar.sdk.xdr.SignerKeyType.SIGNER_KEY_TYPE_HASH_X
        hashX = org.stellar.sdk.xdr.Uint256().apply { uint256 = hashXBytes }
      }
    val xdrSigner =
      org.stellar.sdk.xdr.Signer().apply {
        key = signerKey
        weight = org.stellar.sdk.xdr.Uint32(org.stellar.sdk.xdr.XdrUnsignedInteger(1))
      }
    val seqNum =
      org.stellar.sdk.xdr.SequenceNumber().apply {
        sequenceNumber = org.stellar.sdk.xdr.Int64().apply { int64 = 0L }
      }
    val accountEntry =
      org.stellar.sdk.xdr.AccountEntry.builder()
        .accountID(KeyPair.fromAccountId(accountId).xdrAccountId)
        .balance(org.stellar.sdk.xdr.Int64().apply { int64 = 1_000_000L })
        .seqNum(seqNum)
        .numSubEntries(org.stellar.sdk.xdr.Uint32(org.stellar.sdk.xdr.XdrUnsignedInteger(1)))
        .inflationDest(null)
        .flags(org.stellar.sdk.xdr.Uint32(org.stellar.sdk.xdr.XdrUnsignedInteger(0)))
        .homeDomain(
          org.stellar.sdk.xdr.String32().apply { string32 = org.stellar.sdk.xdr.XdrString("") }
        )
        .thresholds(org.stellar.sdk.xdr.Thresholds().apply { thresholds = byteArrayOf(0, 1, 1, 1) })
        .signers(arrayOf(xdrSigner))
        .ext(org.stellar.sdk.xdr.AccountEntry.AccountEntryExt.builder().discriminant(0).build())
        .build()
    val ledgerEntryData =
      LedgerEntry.LedgerEntryData.builder()
        .discriminant(LedgerEntryType.ACCOUNT)
        .account(accountEntry)
        .build()
    val xdrBase64 = ledgerEntryData.toXdrBase64()
    val response =
      GetLedgerEntriesResponse(
        listOf(GetLedgerEntriesResponse.LedgerEntryResult("", xdrBase64, 12345L, null)),
        12345L,
      )
    every { sorobanServer.getLedgerEntries(any()) } returns response

    val result = stellarRpc.getAccount(accountId)

    assertEquals(accountId, result.accountId)
    assertTrue(result.signers.any { it.key == StrKey.encodeSha256Hash(hashXBytes) })
    assertTrue(result.signers.any { it.key == accountId })
  }

  @Test
  fun `test getTransaction()`() {
    every {
      sorobanServer.getTransaction(
        "4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5"
      )
    } returns gson.fromJson(txnTestResponse, GetTransactionResponse::class.java)

    val txn =
      stellarRpc.getTransaction("4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5")

    assertEquals("4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5", txn.hash)
    assertEquals("GABCKCYPAGDDQMSCTMSBO7C2L34NU3XXCW7LR4VVSWCCXMAJY3B4YCZP", txn.sourceAccount)
    assertEquals("Hello Stellar!", txn.memo.text.toString())
    assertEquals(1708638, txn.sequenceNumber)
    assertEquals(1, txn.operations.size)
    assertEquals(OperationType.PAYMENT, txn.operations[0].type)
    assertEquals("7338544330723329", txn.operations[0].paymentOperation.id)

    verify(exactly = 1) {
      sorobanServer.getTransaction(
        "4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5"
      )
    }
  }

  @Test
  fun `test getTransaction() not found`() {
    every {
      sorobanServer.getTransaction(
        "4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5"
      )
    } returns gson.fromJson(txnNotFoundResponse, GetTransactionResponse::class.java)

    val result =
      stellarRpc.getTransaction("4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5")

    assertNull(result)
  }

  @ParameterizedTest
  @ValueSource(
    strings =
      [
        "https://rpc-url",
        "https://soroban-testnet.stellar.org",
        "https://soroban-mainnet.stellar.org/1234567/"
      ]
  )
  fun `When auth is NONE, SorobanServer is created with the correct URL`(testUrl: String) {
    val config = mockk<StellarNetworkConfig>()
    val secret = mockk<SecretConfig>()
    val rpcAuth = mockk<RpcAuthConfig>()
    every { config.rpcAuth } returns rpcAuth
    every { rpcAuth.type } returns RpcAuthConfig.RpcAuthType.NONE
    every { config.rpcUrl } returns testUrl
    every { config.maxResponseBytes } returns StellarNetworkConfig.DEFAULT_MAX_RESPONSE_BYTES

    val slot = slot<OkHttpClient>()
    val rpc = spyk(StellarRpc(config, secret))
    every { rpc.createSorobanServerWithHttpClient(testUrl, capture(slot)) } returns sorobanServer

    val capturedKeys = slot<Collection<LedgerKey>>()
    every { sorobanServer.getLedgerEntries(capture(capturedKeys)) } returns
      gson.fromJson(trustlineTestResponse, GetLedgerEntriesResponse::class.java)

    rpc.createSimpleRpcServer(config)
    // run code that constructs SorobanServer("https://rpc-url")
    verify { rpc.createSorobanServer(testUrl) }
  }

  @ParameterizedTest
  @ValueSource(
    strings =
      [
        "https://rpc-url",
        "https://soroban-testnet.stellar.org",
        "https://soroban-mainnet.stellar.org/1234567/"
      ]
  )
  fun `When auth is HEADER, SorobanServer is created with the correct URL and HEADER`(
    testUrl: String
  ) {
    // slots
    val slotUrl = slot<String>()
    val slotHeaderValue = slot<String>()
    val slotHeaderName = slot<String>()
    val slotOkHttpClient = slot<OkHttpClient>()

    // inputs
    val config = mockk<StellarNetworkConfig>()
    val secret = mockk<SecretConfig>()
    val rpcAuth = mockk<RpcAuthConfig>()
    val headerConfig = RpcAuthConfig.HeaderConfig("Authorization")
    val chain = mockk<Interceptor.Chain>()
    val originalRequest = Request.Builder().url(testUrl).build()
    val proceedSlot = slot<Request>()

    every { config.rpcAuth } returns rpcAuth
    every { rpcAuth.type } returns RpcAuthConfig.RpcAuthType.HEADER
    every { rpcAuth.headerConfig } returns headerConfig
    every { secret.rpcAuthSecret } returns "test-token"
    every { config.rpcUrl } returns testUrl
    every { config.maxResponseBytes } returns StellarNetworkConfig.DEFAULT_MAX_RESPONSE_BYTES
    every { chain.request() } returns originalRequest
    every { chain.proceed(capture(proceedSlot)) } returns mockk()

    // action
    val rpc = spyk(StellarRpc(config, secret))
    every {
      rpc.createSorobanServerWithHttpClient(capture(slotUrl), capture(slotOkHttpClient))
    } returns sorobanServer
    rpc.createHeaderAuthServer(config, secret)
    slotOkHttpClient.captured.interceptors[1].intercept(chain)

    // assertions
    verify { rpc.createSorobanServerWithHttpClient(testUrl, any()) }
    val proceededRequest = proceedSlot.captured
    assertEquals("test-token", proceededRequest.header("Authorization"))
  }

  private val rpcAuthHeader = "X-Rpc-Auth"
  private val rpcAuthSecret = "rpc-secret"
  private val rpcAccount = "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG"
  private val rpcAsset = "USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
  private val rpcOrigin = MockWebServer()
  private val rpcTarget = MockWebServer()

  @AfterEach
  fun shutdownRpcServers() {
    rpcOrigin.shutdown()
    rpcTarget.shutdown()
  }

  private fun headerAuthConfig(url: String): Pair<StellarNetworkConfig, SecretConfig> {
    val config = mockk<StellarNetworkConfig>()
    val secret = mockk<SecretConfig>()
    val rpcAuth = mockk<RpcAuthConfig>()
    every { config.rpcAuth } returns rpcAuth
    every { rpcAuth.type } returns RpcAuthConfig.RpcAuthType.HEADER
    every { rpcAuth.headerConfig } returns RpcAuthConfig.HeaderConfig(rpcAuthHeader)
    every { secret.rpcAuthSecret } returns rpcAuthSecret
    every { config.rpcUrl } returns url
    every { config.maxResponseBytes } returns StellarNetworkConfig.DEFAULT_MAX_RESPONSE_BYTES
    return config to secret
  }

  private fun headerAuthRpc(): StellarRpc {
    rpcOrigin.start()
    rpcTarget.start()
    val (config, secret) = headerAuthConfig(rpcOrigin.url("/").toString())
    return StellarRpc(config, secret)
  }

  @Test
  fun `header auth client refuses a cross-origin redirect and sends nothing to the target`() {
    val rpc = headerAuthRpc()
    rpcOrigin.enqueue(
      MockResponse().setResponseCode(307).setHeader("Location", rpcTarget.url("/").toString())
    )
    rpcTarget.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

    val exception =
      assertThrows<UnknownResponseException> { rpc.hasTrustline(rpcAccount, rpcAsset) }

    assertTrue(exception.message!!.startsWith("Unknown response from server: [307]"))

    assertEquals(1, rpcOrigin.requestCount)
    assertEquals(0, rpcTarget.requestCount)
  }

  @ParameterizedTest
  @CsvSource("302,origin", "301,target", "303,target")
  fun `header auth client refuses same-origin and get-converting redirects`(
    status: Int,
    location: String,
  ) {
    val rpc = headerAuthRpc()
    val locationUrl =
      if (location == "origin") rpcOrigin.url("/elsewhere") else rpcTarget.url("/elsewhere")
    rpcOrigin.enqueue(
      MockResponse().setResponseCode(status).setHeader("Location", locationUrl.toString())
    )
    rpcOrigin.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
    rpcTarget.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

    val exception =
      assertThrows<UnknownResponseException> { rpc.hasTrustline(rpcAccount, rpcAsset) }

    assertTrue(exception.message!!.startsWith("Unknown response from server: [$status]"))
    assertEquals(1, rpcOrigin.requestCount)
    assertEquals(0, rpcTarget.requestCount)
  }

  @Test
  fun `header auth client still sends the credential header to the endpoint`() {
    val rpc = headerAuthRpc()
    rpcOrigin.enqueue(
      MockResponse()
        .setResponseCode(200)
        .setBody("""{"jsonrpc":"2.0","id":"1","result":$trustlineTestResponse}""")
    )

    assertTrue(rpc.hasTrustline(rpcAccount, rpcAsset))

    assertEquals(rpcAuthSecret, rpcOrigin.takeRequest().getHeader(rpcAuthHeader))
  }

  private fun capturedHeaderAuthClient(): OkHttpClient {
    val slotOkHttpClient = slot<OkHttpClient>()
    val (config, secret) = headerAuthConfig("https://rpc-url")
    val rpc = spyk(StellarRpc(config, secret))
    every { rpc.createSorobanServerWithHttpClient(any(), capture(slotOkHttpClient)) } returns
      sorobanServer
    rpc.createHeaderAuthServer(config, secret)
    return slotOkHttpClient.captured
  }

  @Test
  fun `header auth client disables redirects`() {
    val client = capturedHeaderAuthClient()

    assertFalse(client.followRedirects)
    assertFalse(client.followSslRedirects)
  }

  @Test
  fun `header auth client keeps its timeouts and retry setting`() {
    val client = capturedHeaderAuthClient()

    assertEquals(10_000, client.connectTimeoutMillis)
    assertEquals(40_000, client.readTimeoutMillis)
    assertTrue(client.retryOnConnectionFailure)
  }
}

private val trustlineTestResponse =
  """
  {
    "entries": [
      {
        "key": "AAAAAQAAAADSsOMKYK7a1aALie83F4GQDoBdHrW86UX2SYVygRA+VQAAAAFVU0RDAAAAAODia2IsqMlWCuY6k734V/dcCafJwfI1Qq7+/0qEd68A",
        "xdr": "AAAAAQAAAADSsOMKYK7a1aALie83F4GQDoBdHrW86UX2SYVygRA+VQAAAAFVU0RDAAAAAODia2IsqMlWCuY6k734V/dcCafJwfI1Qq7+/0qEd68AAAAJEU2KQAB//////////wAAAAEAAAAA",
        "lastModifiedLedgerSeq": 1708119
      }
    ],
    "latestLedger": 1708377
  }
"""
    .trimIndent()

private val accountTestResponse =
  """
{
  "entries": [
    {
      "key": "AAAAAAAAAADSsOMKYK7a1aALie83F4GQDoBdHrW86UX2SYVygRA+VQ==",
      "xdr": "AAAAAAAAAADSsOMKYK7a1aALie83F4GQDoBdHrW86UX2SYVygRA+VQAAABhRPqm3AAAH3wAACwYAAAAEAAAAAAAAAAAAAAAAAQAAAAAAAAIAAAAAJkwJDE50X2Ob/CWD8uWHjrH3D+MCnJSvzUkBpdjkJiAAAAABAAAAAL19AaDTpbdokj0r6/ONP5PPEfojtJD/vt4+PDkXKo7DAAAAAQAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAgAAAAAAAAfPAAAAAgAAAAAAAAAAAAAAAwAAAAAAGhBQAAAAAGfa7WA=",
      "lastModifiedLedgerSeq": 1708112
    }
  ],
  "latestLedger": 1708548
}
"""
    .trimIndent()

private val txnNotFoundResponse =
  """
  {
    "status": "NOT_FOUND",
    "txHash": "4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5",
    "latestLedger": 1708637,
    "latestLedgerCloseTime": 1742403492,
    "oldestLedger": 1587678,
    "oldestLedgerCloseTime": 1741798132,
    "applicationOrder": 0,
    "feeBump": false,
    "ledger": 0,
    "createdAt": 0
  }
"""
    .trimIndent()

private val txnTestResponse =
  """
  {
    "status": "SUCCESS",
    "txHash": "4f7bd0fd0ec58b4d4ec31b4e37d21d4de4cbc2bd548d95d27fece550e98754c5",
    "latestLedger": 1708646,
    "latestLedgerCloseTime": 1742403537,
    "oldestLedger": 1587687,
    "oldestLedgerCloseTime": 1741798177,
    "applicationOrder": 5,
    "feeBump": false,
    "envelopeXdr": "AAAAAgAAAAACJQsPAYY4MkKbJBd8Wl742m73Fb648rWVhCuwCcbDzAAAAGQAAAfaAAAH2gAAAAEAAAAAAAAAAAAAAABn2vfCAAAAAQAAAA5IZWxsbyBTdGVsbGFyIQAAAAAAAQAAAAAAAAABAAAAANKw4wpgrtrVoAuJ7zcXgZAOgF0etbzpRfZJhXKBED5VAAAAAAAAAAAAAATOAAAAAAAAAAEJxsPMAAAAQLCaLM0qbpcumir7fw4DUT9JLwH23XaViBTDAAbb6nIQGSMqqZgR1gDHQzL6Ub+IG4JXbzOT8GJVwIvpKr37QAg=",
    "resultXdr": "AAAAAAAAAGQAAAAAAAAAAQAAAAAAAAABAAAAAAAAAAA=",
    "resultMetaXdr": "AAAAAwAAAAAAAAACAAAAAwAaEl4AAAAAAAAAAAIlCw8BhjgyQpskF3xaXvjabvcVvrjytZWEK7AJxsPMAAAAFlaBw40AAAfaAAAH2QAAAAIAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAgAAAAAAAAAAAAAAAAAAAAMAAAAAABoQVwAAAABn2u2DAAAAAAAAAAEAGhJeAAAAAAAAAAACJQsPAYY4MkKbJBd8Wl742m73Fb648rWVhCuwCcbDzAAAABZWgcONAAAH2gAAB9oAAAACAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAIAAAAAAAAAAAAAAAAAAAADAAAAAAAaEl4AAAAAZ9r3qQAAAAAAAAABAAAABAAAAAMAGhJeAAAAAAAAAAACJQsPAYY4MkKbJBd8Wl742m73Fb648rWVhCuwCcbDzAAAABZWgcONAAAH2gAAB9oAAAACAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAIAAAAAAAAAAAAAAAAAAAADAAAAAAAaEl4AAAAAZ9r3qQAAAAAAAAABABoSXgAAAAAAAAAAAiULDwGGODJCmyQXfFpe+Npu9xW+uPK1lYQrsAnGw8wAAAAWVoG+vwAAB9oAAAfaAAAAAgAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAAAAACAAAAAAAAAAAAAAAAAAAAAwAAAAAAGhJeAAAAAGfa96kAAAAAAAAAAwAaEFAAAAAAAAAAANKw4wpgrtrVoAuJ7zcXgZAOgF0etbzpRfZJhXKBED5VAAAAGFE+qbcAAAffAAALBgAAAAQAAAAAAAAAAAAAAAABAAAAAAAAAgAAAAAmTAkMTnRfY5v8JYPy5YeOsfcP4wKclK/NSQGl2OQmIAAAAAEAAAAAvX0BoNOlt2iSPSvr840/k88R+iO0kP++3j48ORcqjsMAAAABAAAAAQAAAAAAAAAAAAAAAAAAAAAAAAACAAAAAAAAB88AAAACAAAAAAAAAAAAAAADAAAAAAAaEFAAAAAAZ9rtYAAAAAAAAAABABoSXgAAAAAAAAAA0rDjCmCu2tWgC4nvNxeBkA6AXR61vOlF9kmFcoEQPlUAAAAYUT6uhQAAB98AAAsGAAAABAAAAAAAAAAAAAAAAAEAAAAAAAACAAAAACZMCQxOdF9jm/wlg/Llh46x9w/jApyUr81JAaXY5CYgAAAAAQAAAAC9fQGg06W3aJI9K+vzjT+TzxH6I7SQ/77ePjw5FyqOwwAAAAEAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAIAAAAAAAAHzwAAAAIAAAAAAAAAAAAAAAMAAAAAABoQUAAAAABn2u1gAAAAAAAAAAAAAAAA",
    "ledger": 1708638,
    "createdAt": 1742403497
  }
"""
    .trimIndent()
