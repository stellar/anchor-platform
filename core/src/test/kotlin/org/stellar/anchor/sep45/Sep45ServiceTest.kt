package org.stellar.anchor.sep45

import com.google.gson.JsonObject
import io.mockk.*
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.exception.BadRequestException
import org.stellar.anchor.api.exception.InternalServerErrorException
import org.stellar.anchor.api.exception.SepException
import org.stellar.anchor.api.exception.SepNotAuthorizedException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.exception.rpc.InvalidRequestException
import org.stellar.anchor.api.sep.sep45.ChallengeRequest
import org.stellar.anchor.api.sep.sep45.ValidationRequest
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.auth.Nonce
import org.stellar.anchor.auth.NonceManager
import org.stellar.anchor.auth.Sep45Jwt
import org.stellar.anchor.client.ClientFinder
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.config.Sep45Config
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.anchor.ledger.ResponseSizeLimitInterceptor
import org.stellar.anchor.ledger.StellarRpc
import org.stellar.anchor.util.ClientDomainHelper
import org.stellar.anchor.util.ClientDomainTomlFixtures
import org.stellar.anchor.util.GsonUtils
import org.stellar.sdk.Address
import org.stellar.sdk.Asset
import org.stellar.sdk.Auth
import org.stellar.sdk.KeyPair
import org.stellar.sdk.Network
import org.stellar.sdk.SorobanServer
import org.stellar.sdk.Transaction
import org.stellar.sdk.operations.InvokeHostFunctionOperation
import org.stellar.sdk.responses.sorobanrpc.GetLatestLedgerResponse
import org.stellar.sdk.responses.sorobanrpc.GetNetworkResponse
import org.stellar.sdk.responses.sorobanrpc.SimulateTransactionResponse
import org.stellar.sdk.scval.Scv
import org.stellar.sdk.xdr.InvokeContractArgs
import org.stellar.sdk.xdr.SCAddressType
import org.stellar.sdk.xdr.SCMap
import org.stellar.sdk.xdr.SCMapEntry
import org.stellar.sdk.xdr.SCVal
import org.stellar.sdk.xdr.SCValType
import org.stellar.sdk.xdr.SorobanAuthorizationEntries
import org.stellar.sdk.xdr.SorobanAuthorizationEntry
import org.stellar.sdk.xdr.SorobanAuthorizedFunction
import org.stellar.sdk.xdr.SorobanAuthorizedFunctionType
import org.stellar.sdk.xdr.SorobanAuthorizedInvocation
import org.stellar.sdk.xdr.SorobanCredentials
import org.stellar.sdk.xdr.SorobanCredentialsType

@ExtendWith(LockAndMockTest::class)
class Sep45ServiceTest {
  private lateinit var stellarNetworkConfig: StellarNetworkConfig
  private lateinit var secretConfig: SecretConfig
  private lateinit var sep45Config: Sep45Config
  private lateinit var stellarRpc: StellarRpc
  private lateinit var nonceManager: NonceManager
  private lateinit var jwtService: JwtService
  private lateinit var clientFinder: ClientFinder
  private lateinit var sep45Service: Sep45Service

  private val TEST_CONTRACT_ID = "CAYXY6QGTPOCZ676MLGT5JFESVROJ6OJF7VW3LLXMTC2RQIZTP5JYNEL"

  // The server's signing key (the seed in setUp) and a client domain key that is not it.
  private val SERVER_SIGNING_KEY = "GCHLHDBOKG2JWMJQBTLSL5XG6NO7ESXI2TAQKZXCXWXB5WI2X6W233PR"
  private val OTHER_CLIENT_DOMAIN_KEY = "GBDYDBJKQBJK4GY4V7FAONSFF2IBJSKNTBYJ65F5KCGBY2BIGPGGLJOH"
  private val CLIENT_DOMAIN_IS_SERVER_KEY = "client_domain must not use the server signing key"

  @BeforeEach
  fun setUp() {
    stellarNetworkConfig = mockk()
    secretConfig = mockk()
    sep45Config = mockk()
    stellarRpc = mockk()
    nonceManager = mockk()
    jwtService = mockk()
    clientFinder = mockk(relaxed = true)
    sep45Service =
      Sep45Service(
        stellarNetworkConfig,
        secretConfig,
        sep45Config,
        stellarRpc,
        nonceManager,
        jwtService,
        clientFinder,
      )
    val signingKp =
      KeyPair.fromSecretSeed("SAX3AH622R2XT6DXWWSRIDCMMUCCMATBZ5U6XKJWDO7M2EJUBFC3AW5X")
    val signingSeed = String(signingKp.secretSeed)
    val passphrase = Network.TESTNET.networkPassphrase
    val resultMock = mockk<SimulateTransactionResponse.SimulateHostFunctionResult>()
    val sorobanServer = mockk<SorobanServer>()
    val nonce = mockk<Nonce>()

    every { secretConfig.sep10SigningSeed } returns signingSeed
    every { sep45Config.webAuthContractId } returns
      Asset.createNativeAsset().getContractId(Network.TESTNET)
    every { sep45Config.webAuthDomain } returns "localhost:8080"
    every { sep45Config.homeDomains } returns listOf("http://localhost:8080")
    every { sep45Config.authTimeout } returns 300
    every { sep45Config.jwtTimeout } returns 300
    every { sep45Config.webAuthContractId } returns TEST_CONTRACT_ID

    every { nonceManager.createWithId(any(), 300) } returns nonce
    every { nonceManager.verifyAndUse(any()) } returns true
    every { nonce.id } returns "nonce-id"
    every { stellarNetworkConfig.stellarNetworkPassphrase } returns passphrase
    every { stellarRpc.latestLedger } returns
      GetLatestLedgerResponse("id", 23, 123455, null, null, null)
    every { stellarRpc.simulateTransaction(any()) } returns
      GsonUtils.getInstance()
        .fromJson(jsonSimulateTransactionResponse, SimulateTransactionResponse::class.java)
    every { resultMock.getAuth() } returns emptyList()
    every { stellarRpc.sorobanServer } returns sorobanServer
    every { sorobanServer.network } returns GetNetworkResponse(null, passphrase, 23)
  }

  @Test
  fun `test getChallenge() returns correct response or throws exception`() {
    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain(null)
        .build()

    val response = sep45Service.getChallenge(challengeRequest)
    assertNotNull(response)
    assertEquals(Network.TESTNET.networkPassphrase, response.networkPassphrase)
  }

  @Test
  fun `test getChallenge() when simulate transaction throws exception`() {
    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain(null)
        .build()
    val badSimulateResponse = mockk<SimulateTransactionResponse>()
    every { stellarRpc.simulateTransaction(any()) } returns badSimulateResponse
    every { badSimulateResponse.error } returns "some error"

    assertThrows(InternalServerErrorException::class.java) {
      sep45Service.getChallenge(challengeRequest)
    }
  }

  @Test
  fun `test getChallenge throws BadRequestException when account missing`() {
    val challengeRequest =
      ChallengeRequest.builder()
        .account(null)
        .homeDomain("http://localhost:8080")
        .clientDomain(null)
        .build()

    val ex =
      assertThrows(BadRequestException::class.java) { sep45Service.getChallenge(challengeRequest) }
    assertEquals("account is required", ex.message)
  }

  @Test
  fun `test getChallenge throws BadRequestException when home domain missing`() {
    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain(null)
        .clientDomain(null)
        .build()

    val ex =
      assertThrows(BadRequestException::class.java) { sep45Service.getChallenge(challengeRequest) }
    assertEquals("home_domain is required", ex.message)
  }

  @Test
  fun `test getChallenge throws BadRequestException on invalid account`() {
    val challengeRequest =
      ChallengeRequest.builder()
        .account("CCXXX")
        .homeDomain("http://localhost:8080")
        .clientDomain(null)
        .build()

    val ex =
      assertThrows(BadRequestException::class.java) { sep45Service.getChallenge(challengeRequest) }
    assertEquals("account must be a contract address", ex.message)
  }

  @Test
  @LockAndMockStatic([ClientDomainHelper::class])
  fun `test getChallenge rejects client_domain outside an explicit allow list without fetching it`() {
    every { sep45Config.clientAllowList } returns listOf("known-wallet")
    every { sep45Config.allowedClientDomains } returns listOf("known-wallet.example.com")

    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain("attacker.example.com")
        .build()

    val ex =
      assertThrows(SepNotAuthorizedException::class.java) {
        sep45Service.getChallenge(challengeRequest)
      }
    assertEquals("client_domain is not allow-listed", ex.message)
    assertFalse(ex.message.orEmpty().contains("attacker.example.com"))

    verify(exactly = 0) { ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(any(), any()) }
  }

  @Test
  @LockAndMockStatic([ClientDomainHelper::class])
  fun `test getChallenge allows any client_domain when no explicit allow list is configured`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    every { ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(any(), any()) } returns
      OTHER_CLIENT_DOMAIN_KEY

    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain("anything.example.com")
        .build()

    assertDoesNotThrow { sep45Service.getChallenge(challengeRequest) }

    verify(exactly = 1) {
      ClientDomainHelper.fetchSigningKeyFromClientDomainBounded("anything.example.com", any())
    }
  }

  @Test
  @LockAndMockStatic([ClientDomainHelper::class])
  fun `test getChallenge allows an unlisted client_domain when clients exist only for unrelated config`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns listOf("wallet-server:8092")
    every { ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(any(), any()) } returns
      OTHER_CLIENT_DOMAIN_KEY

    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain("localhost:8092")
        .build()

    assertDoesNotThrow { sep45Service.getChallenge(challengeRequest) }
  }

  @Test
  fun `test validate function with valid auth entries`() {
    val authEntriesXdr =
      "AAAAAgAAAAEAAAABMXx6BpvcLPv+Ys0+pKSVYuT5yS/rba13ZMWowRmb+pxF2uWzaxsY/AAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAg0rDjCmCu2tWgC4nvNxeBkA6AXR61vOlF9kmFcoEQPlUAAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAo074x7qA8Iqyn/P1Ewffdh7zMeBtIHvcMhTaUyIBzPEyTx67xLr9pO2AToTSh/VHFki+g3lfEz8eZsh0w0b0BQAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAAAAAAAQAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0rVNLbc72XYAAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAgjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0AAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAw4WS+M2bdw9HoLBOiFT9DjqU02Z8gm13Mk0/sBS2AIdC7AbxmoWtS/o1A6feb/hNixTaSBArU0SZKx/l3p5TBAAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAA"
    val validationRequest = ValidationRequest.builder().authorizationEntries(authEntriesXdr).build()
    val jwtToken = "header.payload.signature"
    val sep45Jwt =
      Sep45Jwt(
        "http://localhost:8080",
        null,
        1625247600,
        1625247900,
        "unique-jti",
        null,
        "http://localhost:8080",
      )

    every { jwtService.decode(jwtToken, Sep45Jwt::class.java) } returns sep45Jwt
    every { jwtService.encode<Sep45Jwt>(any()) } returns jwtToken

    val response = sep45Service.validate(validationRequest)

    assertNotNull(response)
    assertEquals(jwtToken, response.token)
  }

  private val simulateRefusal =
    RuntimeException(
      "Failed to simulate",
      java.io.IOException(
        "wrapped",
        ResponseSizeLimitInterceptor.ResponseTooLargeException(
          "/",
          StellarRpc.SIMULATE_MAX_RESPONSE_BYTES
        ),
      ),
    )

  private fun validationRequest() =
    ValidationRequest.builder()
      .authorizationEntries(
        "AAAAAgAAAAEAAAABMXx6BpvcLPv+Ys0+pKSVYuT5yS/rba13ZMWowRmb+pxF2uWzaxsY/AAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAg0rDjCmCu2tWgC4nvNxeBkA6AXR61vOlF9kmFcoEQPlUAAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAo074x7qA8Iqyn/P1Ewffdh7zMeBtIHvcMhTaUyIBzPEyTx67xLr9pO2AToTSh/VHFki+g3lfEz8eZsh0w0b0BQAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAAAAAAAQAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0rVNLbc72XYAAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAgjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0AAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAw4WS+M2bdw9HoLBOiFT9DjqU02Z8gm13Mk0/sBS2AIdC7AbxmoWtS/o1A6feb/hNixTaSBArU0SZKx/l3p5TBAAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAA"
      )
      .build()

  // S45SIM-05, and the edge case that the nonce stays unused (develop consumes it after the
  // simulation)
  @Test
  fun `test validate fails like a simulation error when the simulate answer is refused for its size`() {
    every { stellarRpc.simulateTransaction(any()) } throws simulateRefusal

    val ex =
      assertThrows(InvalidRequestException::class.java) {
        sep45Service.validate(validationRequest())
      }

    assertEquals("Failed to simulate transaction", ex.message)
    verify(exactly = 0) { jwtService.encode(any<Sep45Jwt>()) }
    verify(exactly = 0) { nonceManager.verifyAndUse(any()) }
  }

  // S45SIM-06
  @Test
  fun `test getChallenge fails like a simulation error when the simulate answer is refused for its size`() {
    every { stellarRpc.simulateTransaction(any()) } throws simulateRefusal
    val request =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain(null)
        .build()

    val ex =
      assertThrows(InternalServerErrorException::class.java) { sep45Service.getChallenge(request) }

    assertEquals("Failed to simulate transaction", ex.message)
  }

  // S45SIM-07
  @Test
  fun `test a simulate failure that is not a size refusal is propagated unchanged`() {
    val failure = RuntimeException("rpc is down", java.io.IOException("connection reset"))
    every { stellarRpc.simulateTransaction(any()) } throws failure
    val request =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain(null)
        .build()

    assertSame(
      failure,
      assertThrows(RuntimeException::class.java) { sep45Service.validate(validationRequest()) }
    )
    assertSame(
      failure,
      assertThrows(RuntimeException::class.java) { sep45Service.getChallenge(request) }
    )
  }

  // Edge case: a normal answer that carries an error keeps its exception in validate
  @Test
  fun `test validate throws InvalidRequestException when the simulation answer carries an error`() {
    val badSimulateResponse = mockk<SimulateTransactionResponse>()
    every { stellarRpc.simulateTransaction(any()) } returns badSimulateResponse
    every { badSimulateResponse.error } returns "some error"

    val ex =
      assertThrows(InvalidRequestException::class.java) {
        sep45Service.validate(validationRequest())
      }

    assertEquals("Failed to simulate transaction", ex.message)
  }

  @Test
  fun `test validate rejects over-nested auth entries instead of over-allocating`() {
    val fn =
      SorobanAuthorizedFunction.builder()
        .discriminant(SorobanAuthorizedFunctionType.SOROBAN_AUTHORIZED_FUNCTION_TYPE_CONTRACT_FN)
        .contractFn(
          InvokeContractArgs.builder()
            .contractAddress(
              Address("CAYXY6QGTPOCZ676MLGT5JFESVROJ6OJF7VW3LLXMTC2RQIZTP5JYNEL").toSCAddress()
            )
            .functionName(Scv.toSymbol("x").sym)
            .args(arrayOf<SCVal>())
            .build()
        )
        .build()
    val creds =
      SorobanCredentials.builder()
        .discriminant(SorobanCredentialsType.SOROBAN_CREDENTIALS_SOURCE_ACCOUNT)
        .build()
    var invocation =
      SorobanAuthorizedInvocation.builder()
        .function(fn)
        .subInvocations(arrayOf<SorobanAuthorizedInvocation>())
        .build()
    repeat(40) {
      invocation =
        SorobanAuthorizedInvocation.builder()
          .function(fn)
          .subInvocations(arrayOf(invocation))
          .build()
    }
    val entry =
      SorobanAuthorizationEntry.builder().credentials(creds).rootInvocation(invocation).build()
    val nestedXdr = SorobanAuthorizationEntries(arrayOf(entry)).toXdrBase64()

    val request = ValidationRequest.builder().authorizationEntries(nestedXdr).build()
    val ex = assertThrows(BadRequestException::class.java) { sep45Service.validate(request) }
    assertEquals("Failed to decode auth entries", ex.message)
  }

  @Test
  fun `test validate stamps client_name resolved by ClientFinder onto the jwt before encoding`() {
    val authEntriesXdr =
      "AAAAAgAAAAEAAAABMXx6BpvcLPv+Ys0+pKSVYuT5yS/rba13ZMWowRmb+pxF2uWzaxsY/AAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAg0rDjCmCu2tWgC4nvNxeBkA6AXR61vOlF9kmFcoEQPlUAAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAo074x7qA8Iqyn/P1Ewffdh7zMeBtIHvcMhTaUyIBzPEyTx67xLr9pO2AToTSh/VHFki+g3lfEz8eZsh0w0b0BQAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAAAAAAAQAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0rVNLbc72XYAAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAgjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0AAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAw4WS+M2bdw9HoLBOiFT9DjqU02Z8gm13Mk0/sBS2AIdC7AbxmoWtS/o1A6feb/hNixTaSBArU0SZKx/l3p5TBAAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAA"
    val validationRequest = ValidationRequest.builder().authorizationEntries(authEntriesXdr).build()
    val jwtToken = "header.payload.signature"
    val jwtSlot = slot<Sep45Jwt>()

    every { jwtService.encode(capture(jwtSlot)) } returns jwtToken
    every { clientFinder.getClientName(any(), any()) } returns "vibrant"

    val response = sep45Service.validate(validationRequest)

    assertEquals(jwtToken, response.token)
    assertEquals("vibrant", jwtSlot.captured.clientName)
    verify(exactly = 1) {
      clientFinder.getClientName(null, "CAYXY6QGTPOCZ676MLGT5JFESVROJ6OJF7VW3LLXMTC2RQIZTP5JYNEL")
    }
  }

  @Test
  fun `test validate propagates ClientFinder authorization failure instead of issuing a jwt`() {
    val authEntriesXdr =
      "AAAAAgAAAAEAAAABMXx6BpvcLPv+Ys0+pKSVYuT5yS/rba13ZMWowRmb+pxF2uWzaxsY/AAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAg0rDjCmCu2tWgC4nvNxeBkA6AXR61vOlF9kmFcoEQPlUAAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAo074x7qA8Iqyn/P1Ewffdh7zMeBtIHvcMhTaUyIBzPEyTx67xLr9pO2AToTSh/VHFki+g3lfEz8eZsh0w0b0BQAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAAAAAAAQAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0rVNLbc72XYAAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAgjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0AAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAw4WS+M2bdw9HoLBOiFT9DjqU02Z8gm13Mk0/sBS2AIdC7AbxmoWtS/o1A6feb/hNixTaSBArU0SZKx/l3p5TBAAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAA"
    val validationRequest = ValidationRequest.builder().authorizationEntries(authEntriesXdr).build()

    every { clientFinder.getClientName(any(), any()) } throws
      SepNotAuthorizedException("Client not found")

    assertThrows(SepNotAuthorizedException::class.java) { sep45Service.validate(validationRequest) }
    verify(exactly = 0) { jwtService.encode(any<Sep45Jwt>()) }
  }

  @Test
  fun `test validate throws BadRequestException when auth entries missing`() {
    val validationRequest = ValidationRequest.builder().authorizationEntries(null).build()

    val ex =
      assertThrows(BadRequestException::class.java) { sep45Service.validate(validationRequest) }
    assertEquals("authorization_entries is required", ex.message)
  }

  @Test
  fun `test validate throws BadRequestException when auth entries exceed max size`() {
    val validationRequest =
      ValidationRequest.builder().authorizationEntries("A".repeat(50_001)).build()

    val ex =
      assertThrows(BadRequestException::class.java) { sep45Service.validate(validationRequest) }
    assertEquals("authorization_entries exceeds maximum allowed size", ex.message)
  }

  @Test
  fun `test validate throws BadRequestException when auth entries list empty`() {
    val emptyAuth = SorobanAuthorizationEntries(arrayOf())
    val validationRequest =
      ValidationRequest.builder().authorizationEntries(emptyAuth.toXdrBase64()).build()

    val ex =
      assertThrows(BadRequestException::class.java) { sep45Service.validate(validationRequest) }
    assertEquals("authorization_entries must contain at least one entry", ex.message)
  }

  private fun challengeRequestFor(homeDomain: String) =
    ChallengeRequest.builder()
      .account(TEST_CONTRACT_ID)
      .homeDomain(homeDomain)
      .clientDomain(null)
      .build()

  @Test
  fun `test getChallenge rejects a home_domain that is not the configured domain`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080")

    rejectedHomeDomains.forEach {
      val ex =
        assertThrows(BadRequestException::class.java) {
          sep45Service.getChallenge(challengeRequestFor(it))
        }
      assertEquals("Invalid home domain", ex.message, "message for: $it")
    }
  }

  @Test
  fun `test getChallenge rejecting a home_domain creates no nonce and runs no simulation`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080")

    rejectedHomeDomains.forEach {
      assertThrows(BadRequestException::class.java) {
        sep45Service.getChallenge(challengeRequestFor(it))
      }
    }

    verify(exactly = 0) { nonceManager.createWithId(any(), any()) }
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
  }

  @Test
  fun `test getChallenge accepts a wildcard subdomain`() {
    every { sep45Config.homeDomains } returns listOf("*.sdp.stellar.org")

    val response = sep45Service.getChallenge(challengeRequestFor("foo.sdp.stellar.org"))

    assertNotNull(response.authorizationEntries)
  }

  @Test
  fun `test getChallenge accepts a scheme prefix and mixed case`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080")

    listOf(
        "http://localhost:8080",
        "https://localhost:8080",
        "LOCALHOST:8080",
        "HTTP://Localhost:8080",
      )
      .forEach {
        val response = sep45Service.getChallenge(challengeRequestFor(it))
        assertNotNull(response.authorizationEntries, "challenge for: $it")
      }
  }

  @Test
  fun `test getChallenge builds the challenge with the supplied home_domain unchanged`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080")
    val simulated = slot<org.stellar.sdk.Transaction>()
    every { stellarRpc.simulateTransaction(capture(simulated)) } returns
      GsonUtils.getInstance()
        .fromJson(jsonSimulateTransactionResponse, SimulateTransactionResponse::class.java)

    listOf("LOCALHOST:8080", "http://localhost:8080").forEach {
      sep45Service.getChallenge(challengeRequestFor(it))

      val operation = simulated.captured.operations[0] as InvokeHostFunctionOperation
      val homeDomain =
        operation.hostFunction.invokeContract.args[0]
          .map
          .scMap
          .first { entry -> entry.key.sym.scSymbol.toString() == "home_domain" }
          .`val`
          .str
          .scString
          .toString()
      assertEquals(it, homeDomain, "home_domain argument for: $it")
    }
  }

  private val rejectedWildcardHomeDomains =
    listOf(
      "evil.example/x.sdp.stellar.org",
      "evil.example?.sdp.stellar.org",
      "evil.example#.sdp.stellar.org",
      "u@evil.example.sdp.stellar.org",
      "evil.example\\x.sdp.stellar.org",
      "evil.example:80.sdp.stellar.org",
      "a b.sdp.stellar.org",
      ".sdp.stellar.org",
      "..sdp.stellar.org",
      "-.sdp.stellar.org",
      "-a.sdp.stellar.org",
      "a-.sdp.stellar.org",
    )

  @Test
  fun `test getChallenge rejects structural and host-syntax values under a wildcard configuration`() {
    every { sep45Config.homeDomains } returns listOf("*.sdp.stellar.org")

    rejectedWildcardHomeDomains.forEach {
      val ex =
        assertThrows(BadRequestException::class.java) {
          sep45Service.getChallenge(challengeRequestFor(it))
        }
      assertEquals("Invalid home domain", ex.message, "message for: $it")
    }

    verify(exactly = 0) { nonceManager.createWithId(any(), any()) }
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
  }

  @Test
  fun `test validate rejects structural and host-syntax values under a wildcard configuration`() {
    every { sep45Config.homeDomains } returns listOf("*.sdp.stellar.org")
    every { jwtService.encode<Sep45Jwt>(any()) } returns "header.payload.signature"

    rejectedWildcardHomeDomains.forEach {
      val ex =
        assertThrows(BadRequestException::class.java) {
          sep45Service.validate(authEntriesWithHomeDomain(it))
        }
      assertEquals("Invalid home domain", ex.message, "message for: $it")
    }

    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }

  @Test
  fun `test getChallenge and validate reject an over-long wildcard home domain`() {
    every { sep45Config.homeDomains } returns listOf("*.sdp.stellar.org")
    every { jwtService.encode<Sep45Jwt>(any()) } returns "header.payload.signature"
    val longLabel = "a".repeat(64) + ".sdp.stellar.org"
    val longHost = listOf(63, 63, 63, 46).joinToString(".") { "a".repeat(it) } + ".sdp.stellar.org"
    assertEquals(254, longHost.length)

    listOf(longLabel, longHost).forEach {
      val challengeEx =
        assertThrows(BadRequestException::class.java) {
          sep45Service.getChallenge(challengeRequestFor(it))
        }
      assertEquals("Invalid home domain", challengeEx.message, "getChallenge message for: $it")

      val validateEx =
        assertThrows(BadRequestException::class.java) {
          sep45Service.validate(authEntriesWithHomeDomain(it))
        }
      assertEquals("Invalid home domain", validateEx.message, "validate message for: $it")
    }

    verify(exactly = 0) { nonceManager.createWithId(any(), any()) }
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }

  private val threadMx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  /** A `validate` request with one entry only, so the whole 50,000-character cap is the value. */
  private fun singleEntryRequestWithHomeDomain(homeDomain: String): ValidationRequest {
    val entries =
      SorobanAuthorizationEntries.fromXdrBase64(
          authEntriesWithHomeDomain(homeDomain).authorizationEntries
        )
        .sorobanAuthorizationEntries
    return ValidationRequest.builder()
      .authorizationEntries(SorobanAuthorizationEntries(arrayOf(entries[0])).toXdrBase64())
      .build()
  }

  @Test
  fun `test getChallenge refuses a long home_domain of sigmas without spending CPU`() {
    assumeTrue(threadMx.isCurrentThreadCpuTimeSupported)
    val value = "\u03A3".repeat(40_000)
    assertEquals(40_000, value.length)
    // warm-up: class loading and the first call of every path
    assertThrows(BadRequestException::class.java) {
      sep45Service.getChallenge(challengeRequestFor("evil.example"))
    }

    val before = threadMx.currentThreadCpuTime
    val ex =
      assertThrows(BadRequestException::class.java) {
        sep45Service.getChallenge(challengeRequestFor(value))
      }
    val cpuMs = (threadMx.currentThreadCpuTime - before) / 1_000_000

    assertEquals("Invalid home domain", ex.message)
    assertTrue(cpuMs < 1_000, "40,000 sigmas cost $cpuMs ms of CPU (12,000 ms before the fix)")
    verify(exactly = 0) { nonceManager.create(any()) }
  }

  @Test
  fun `test getChallenge does not allocate for a long home_domain of dotted capital i`() {
    assumeTrue(threadMx.isThreadAllocatedMemorySupported && threadMx.isThreadAllocatedMemoryEnabled)
    val value = "\u0130".repeat(100_000)
    assertEquals(100_000, value.length)
    assertThrows(BadRequestException::class.java) {
      sep45Service.getChallenge(challengeRequestFor("evil.example"))
    }

    val threadId = Thread.currentThread().id
    val before = threadMx.getThreadAllocatedBytes(threadId)
    val ex =
      assertThrows(BadRequestException::class.java) {
        sep45Service.getChallenge(challengeRequestFor(value))
      }
    val allocated = threadMx.getThreadAllocatedBytes(threadId) - before

    assertEquals("Invalid home domain", ex.message)
    assertTrue(
      allocated < 1024 * 1024,
      "100,000 dotted capital I allocated ${allocated / (1024 * 1024)} MiB (28,616 MiB before the fix)",
    )
  }

  @Test
  fun `test validate refuses a home_domain of sigmas at the authorization_entries cap without spending CPU`() {
    assumeTrue(threadMx.isCurrentThreadCpuTimeSupported)
    val request = singleEntryRequestWithHomeDomain("\u03A3".repeat(18_300))
    val size = request.authorizationEntries.length
    assertTrue(size in 49_000..50_000, "request size $size is not just below the 50,000 cap")
    // warm-up: class loading and the first call of every path
    assertThrows(BadRequestException::class.java) {
      sep45Service.validate(singleEntryRequestWithHomeDomain("evil.example"))
    }

    val before = threadMx.currentThreadCpuTime
    val ex = assertThrows(BadRequestException::class.java) { sep45Service.validate(request) }
    val cpuMs = (threadMx.currentThreadCpuTime - before) / 1_000_000

    assertEquals("Invalid home domain", ex.message)
    assertTrue(
      cpuMs < 500,
      "18,300 sigmas in validate cost $cpuMs ms of CPU (about 2,800 ms before the fix)"
    )
    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }

  @Test
  fun `test getChallenge and validate refuse a wildcard match of 301 characters and accept 300`() {
    // The old code accepted both values: the matcher measures only the host before the last colon.
    every { sep45Config.homeDomains } returns listOf("*:*")
    val host = listOf(60, 60, 60, 60).joinToString(".") { "a".repeat(it) }
    val atLimit = "$host:" + "9".repeat(56)
    val overLimit = "$host:" + "9".repeat(57)
    assertEquals(300, atLimit.length)
    assertEquals(301, overLimit.length)
    val jwt = captureEncodedJwt()

    assertNotNull(sep45Service.getChallenge(challengeRequestFor(atLimit)).authorizationEntries)
    sep45Service.validate(authEntriesWithHomeDomain(atLimit))
    assertEquals(atLimit, jwt.captured.homeDomain)

    clearMocks(nonceManager, stellarRpc, jwtService, answers = false, recordedCalls = true)
    val challengeEx =
      assertThrows(BadRequestException::class.java) {
        sep45Service.getChallenge(challengeRequestFor(overLimit))
      }
    assertEquals("Invalid home domain", challengeEx.message)
    val validateEx =
      assertThrows(BadRequestException::class.java) {
        sep45Service.validate(authEntriesWithHomeDomain(overLimit))
      }
    assertEquals("Invalid home domain", validateEx.message)

    verify(exactly = 0) { nonceManager.create(any()) }
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }

  @Test
  fun `test a configured home domain of exactly 300 characters is matched and one of 301 is not`() {
    val atLimit = "a".repeat(300)
    val overLimit = "a".repeat(301)
    assertEquals(300, atLimit.length)
    assertEquals(301, overLimit.length)
    val jwt = captureEncodedJwt()

    every { sep45Config.homeDomains } returns listOf(atLimit)
    assertNotNull(sep45Service.getChallenge(challengeRequestFor(atLimit)).authorizationEntries)
    sep45Service.validate(authEntriesWithHomeDomain(atLimit))
    assertEquals(atLimit, jwt.captured.homeDomain)

    every { sep45Config.homeDomains } returns listOf(overLimit)
    val challengeEx =
      assertThrows(BadRequestException::class.java) {
        sep45Service.getChallenge(challengeRequestFor(overLimit))
      }
    assertEquals("Invalid home domain", challengeEx.message)
    val validateEx =
      assertThrows(BadRequestException::class.java) {
        sep45Service.validate(authEntriesWithHomeDomain(overLimit))
      }
    assertEquals("Invalid home domain", validateEx.message)
  }

  private val rejectedHomeDomains =
    listOf(
      "localhost:8080/evil",
      "localhost:8080?x=1",
      "localhost:8080#f",
      "localhost:8080\\evil",
      "localhost:8080@evil.example",
      "localhost:8081",
      "http://http://localhost:8080",
      "ftp://localhost:8080",
    )

  /**
   * Re-writes the `home_domain` argument of the valid fixture entries (all entries carry the same
   * arguments) and re-signs the server entry, so the service sees a well-formed, server-signed
   * response for any `home_domain`. A null [homeDomain] drops the argument.
   */
  private fun authEntriesWithHomeDomain(homeDomain: String?): ValidationRequest {
    val signingKp =
      KeyPair.fromSecretSeed("SAX3AH622R2XT6DXWWSRIDCMMUCCMATBZ5U6XKJWDO7M2EJUBFC3AW5X")
    val network = Network(Network.TESTNET.networkPassphrase)
    val entries =
      SorobanAuthorizationEntries.fromXdrBase64(VALID_AUTH_ENTRIES_XDR).sorobanAuthorizationEntries
    val rewritten =
      entries.map { entry ->
        val args = entry.rootInvocation.function.contractFn.args
        val kept =
          args[0]
            .map
            .scMap
            .filter { it.key.sym.scSymbol.toString() != "home_domain" }
            .toMutableList()
        if (homeDomain != null) {
          kept.add(
            SCMapEntry.builder()
              .key(Scv.toSymbol("home_domain"))
              .`val`(Scv.toString(homeDomain))
              .build()
          )
        }
        args[0].map = SCMap(kept.sortedBy { it.key.sym.scSymbol.toString() }.toTypedArray())
        val isServerEntry =
          entry.credentials.address.address.discriminant == SCAddressType.SC_ADDRESS_TYPE_ACCOUNT &&
            KeyPair.fromXdrPublicKey(entry.credentials.address.address.accountId.accountID)
              .accountId == signingKp.accountId
        if (isServerEntry) Auth.authorizeEntry(entry, signingKp, 123465L, network) else entry
      }
    return ValidationRequest.builder()
      .authorizationEntries(SorobanAuthorizationEntries(rewritten.toTypedArray()).toXdrBase64())
      .build()
  }

  private fun captureEncodedJwt(): CapturingSlot<Sep45Jwt> {
    val jwt = slot<Sep45Jwt>()
    every { jwtService.encode(capture(jwt)) } returns "header.payload.signature"
    return jwt
  }

  @Test
  fun `test validate rejects a home_domain that is not the configured domain`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080")
    every { jwtService.encode<Sep45Jwt>(any()) } returns "header.payload.signature"

    rejectedHomeDomains.forEach {
      val ex =
        assertThrows(BadRequestException::class.java) {
          sep45Service.validate(authEntriesWithHomeDomain(it))
        }
      assertEquals("Invalid home domain", ex.message, "message for: $it")
    }
    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }

  @Test
  fun `test validate rejects entries without home_domain`() {
    listOf(listOf("localhost:8080"), listOf("*.sdp.stellar.org")).forEach { configured ->
      every { sep45Config.homeDomains } returns configured

      val ex =
        assertThrows(BadRequestException::class.java) {
          sep45Service.validate(authEntriesWithHomeDomain(null))
        }
      assertEquals("Invalid home domain", ex.message, "message for config: $configured")
    }
  }

  @Test
  fun `test validate rejects an empty or scheme-only home_domain even with a bare wildcard`() {
    every { sep45Config.homeDomains } returns listOf("*")
    every { jwtService.encode<Sep45Jwt>(any()) } returns "header.payload.signature"

    listOf("", "http://", "HTTPS://").forEach {
      val ex =
        assertThrows(BadRequestException::class.java) {
          sep45Service.validate(authEntriesWithHomeDomain(it))
        }
      assertEquals("Invalid home domain", ex.message, "message for: '$it'")
    }
    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }

  @Test
  fun `test validate signs a wildcard subdomain`() {
    every { sep45Config.homeDomains } returns listOf("*.sdp.stellar.org")
    val jwt = captureEncodedJwt()

    sep45Service.validate(authEntriesWithHomeDomain("foo.sdp.stellar.org"))

    assertEquals("foo.sdp.stellar.org", jwt.captured.iss)
    assertEquals("foo.sdp.stellar.org", jwt.captured.homeDomain)
  }

  @Test
  fun `test validate accepts a scheme prefix and mixed case`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080")
    captureEncodedJwt()

    listOf(
        "http://localhost:8080",
        "https://localhost:8080",
        "LOCALHOST:8080",
        "HTTP://Localhost:8080"
      )
      .forEach {
        val response = sep45Service.validate(authEntriesWithHomeDomain(it))
        assertEquals("header.payload.signature", response.token, "token for: $it")
      }
  }

  @Test
  fun `test validate signs the normalized home_domain as iss and home_domain`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080")
    val jwt = captureEncodedJwt()

    listOf("https://localhost:8080", "HTTP://Localhost:8080", "LOCALHOST:8080").forEach {
      sep45Service.validate(authEntriesWithHomeDomain(it))

      assertEquals("localhost:8080", jwt.captured.iss, "iss for: $it")
      assertEquals("localhost:8080", jwt.captured.homeDomain, "home_domain for: $it")
    }
  }

  @Test
  fun `test validate accepts a value matching either of several configured domains`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080", "*.sdp.stellar.org")
    val jwt = captureEncodedJwt()

    listOf("localhost:8080", "foo.sdp.stellar.org").forEach {
      sep45Service.validate(authEntriesWithHomeDomain(it))

      assertEquals(it, jwt.captured.homeDomain, "home_domain for: $it")
    }
  }

  @Test
  fun `test validate with the exact configured domain signs it`() {
    every { sep45Config.homeDomains } returns listOf("localhost:8080")
    val jwt = captureEncodedJwt()

    sep45Service.validate(authEntriesWithHomeDomain("localhost:8080"))

    assertEquals("localhost:8080", jwt.captured.iss)
    assertEquals("localhost:8080", jwt.captured.homeDomain)
  }

  private val VALID_AUTH_ENTRIES_XDR =
    "AAAAAgAAAAEAAAABMXx6BpvcLPv+Ys0+pKSVYuT5yS/rba13ZMWowRmb+pxF2uWzaxsY/AAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAg0rDjCmCu2tWgC4nvNxeBkA6AXR61vOlF9kmFcoEQPlUAAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAo074x7qA8Iqyn/P1Ewffdh7zMeBtIHvcMhTaUyIBzPEyTx67xLr9pO2AToTSh/VHFki+g3lfEz8eZsh0w0b0BQAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAAAAAAAQAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0rVNLbc72XYAAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAgjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0AAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAw4WS+M2bdw9HoLBOiFT9DjqU02Z8gm13Mk0/sBS2AIdC7AbxmoWtS/o1A6feb/hNixTaSBArU0SZKx/l3p5TBAAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAA"

  val jsonSimulateTransactionResponse =
    """
      {
        "transactionData": "AAAAAQAAAAIAAAACAAAAAwAAAAMAAAAAAAAAAI6zjC5RtJsxMAzXJfbm813ySujUwQVm4r2uHtkav62tAAAABgAAAAExfHoGm9ws+/5izT6kpJVi5PnJL+ttrXdkxajBGZv6nAAAABQAAAABAAAABz0KW1j1O1KUk0124aaO3EwFuHLo0cqpMrxoHqaC+HNBAAAABAAAAAYAAAAAAAAAAI6zjC5RtJsxMAzXJfbm813ySujUwQVm4r2uHtkav62tAAAAFQ5/3Z/oSEypAAAAAAAAAAYAAAABMXx6BpvcLPv+Ys0+pKSVYuT5yS/rba13ZMWowRmb+pwAAAAVMkYHQGZZEocAAAAAAAAABgAAAAH2sHoqL0eit1HS+/Za6wxkS1iNJ/mAkLmUjNTFJkCKaAAAABQAAAABAAAAB95DfxwvuD9AyIbUwUhpSk5WDiCcTcEeOYJCwzUDQXb8ABj9igAACCgAAAgsAAAAAAAl0sI=",
        "events": [
          "AAAAAQAAAAAAAAAAAAAAAgAAAAAAAAADAAAADwAAAAdmbl9jYWxsAAAAAA0AAAAg9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPAAAAD3dlYl9hdXRoX3ZlcmlmeQAAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACQ3YmVhMTBhZi03ZTFjLTRmMGYtYTAxYy1jMzVjZjlhMDA2YjYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFI=",
          "AAAAAQAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAACAAAAAAAAAAIAAAAPAAAACWZuX3JldHVybgAAAAAAAA8AAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAE="
        ],
        "minResourceFee": 2478786,
        "results": [
          {
            "auth": [
              "AAAAAQAAAAExfHoGm9ws+/5izT6kpJVi5PnJL+ttrXdkxajBGZv6nDJGB0BmWRKHAAAAAAAAAAEAAAAAAAAAAfaweiovR6K3UdL79lrrDGRLWI0n+YCQuZSM1MUmQIpoAAAAD3dlYl9hdXRoX3ZlcmlmeQAAAAABAAAAEQAAAAEAAAAFAAAADwAAAAdhY2NvdW50AAAAAA4AAAA4Q0FZWFk2UUdUUE9DWjY3Nk1MR1Q1SkZFU1ZST0o2T0pGN1ZXM0xMWE1UQzJSUUlaVFA1SllORUwAAAAPAAAAC2hvbWVfZG9tYWluAAAAAA4AAAAVaHR0cDovL2xvY2FsaG9zdDo4MDgwAAAAAAAADwAAAAVub25jZQAAAAAAAA4AAAAkN2JlYTEwYWYtN2UxYy00ZjBmLWEwMWMtYzM1Y2Y5YTAwNmI2AAAADwAAAA93ZWJfYXV0aF9kb21haW4AAAAADgAAAA5sb2NhbGhvc3Q6ODA4MAAAAAAADwAAABd3ZWJfYXV0aF9kb21haW5fYWNjb3VudAAAAAAOAAAAOEdDSExIREJPS0cySldNSlFCVExTTDVYRzZOTzdFU1hJMlRBUUtaWENYV1hCNVdJMlg2VzIzM1BSAAAAAA==",
              "AAAAAQAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0Of92f6EhMqQAAAAAAAAABAAAAAAAAAAH2sHoqL0eit1HS+/Za6wxkS1iNJ/mAkLmUjNTFJkCKaAAAAA93ZWJfYXV0aF92ZXJpZnkAAAAAAQAAABEAAAABAAAABQAAAA8AAAAHYWNjb3VudAAAAAAOAAAAOENBWVhZNlFHVFBPQ1o2NzZNTEdUNUpGRVNWUk9KNk9KRjdWVzNMTFhNVEMyUlFJWlRQNUpZTkVMAAAADwAAAAtob21lX2RvbWFpbgAAAAAOAAAAFWh0dHA6Ly9sb2NhbGhvc3Q6ODA4MAAAAAAAAA8AAAAFbm9uY2UAAAAAAAAOAAAAJDdiZWExMGFmLTdlMWMtNGYwZi1hMDFjLWMzNWNmOWEwMDZiNgAAAA8AAAAPd2ViX2F1dGhfZG9tYWluAAAAAA4AAAAObG9jYWxob3N0OjgwODAAAAAAAA8AAAAXd2ViX2F1dGhfZG9tYWluX2FjY291bnQAAAAADgAAADhHQ0hMSERCT0tHMkpXTUpRQlRMU0w1WEc2Tk83RVNYSTJUQVFLWlhDWFdYQjVXSTJYNlcyMzNQUgAAAAA="
            ],
            "xdr": "AAAAAQ=="
          }
        ],
        "stateChanges": [
          {
            "type": "created",
            "key": "AAAABgAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0AAAAVDn/dn+hITKkAAAAA",
            "after": "AAAAAAAAAAYAAAAAAAAAAAAAAACOs4wuUbSbMTAM1yX25vNd8kro1MEFZuK9rh7ZGr+trQAAABUOf92f6EhMqQAAAAAAAAABAAAAAA=="
          },
          {
            "type": "created",
            "key": "AAAABgAAAAExfHoGm9ws+/5izT6kpJVi5PnJL+ttrXdkxajBGZv6nAAAABUyRgdAZlkShwAAAAA=",
            "after": "AAAAAAAAAAYAAAAAAAAAATF8egab3Cz7/mLNPqSklWLk+ckv622td2TFqMEZm/qcAAAAFTJGB0BmWRKHAAAAAAAAAAEAAAAA"
          },
          {
            "type": "created",
            "key": "AAAABgAAAAH2sHoqL0eit1HS+/Za6wxkS1iNJ/mAkLmUjNTFJkCKaAAAABQAAAAB",
            "after": "AAWKpAAAAAYAAAAAAAAAAfaweiovR6K3UdL79lrrDGRLWI0n+YCQuZSM1MUmQIpoAAAAFAAAAAEAAAATAAAAAN5DfxwvuD9AyIbUwUhpSk5WDiCcTcEeOYJCwzUDQXb8AAAAAQAAAAEAAAAQAAAAAQAAAAEAAAAPAAAABUFkbWluAAAAAAAAEgAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0AAAAA"
          },
          {
            "type": "created",
            "key": "AAAAB95DfxwvuD9AyIbUwUhpSk5WDiCcTcEeOYJCwzUDQXb8",
            "after": "AANvOAAAAAcAAAABAAAAAAAAAAAAAAFPAAAACgAAAAMAAAAAAAAABwAAAAEAAAAAAAAACwAAAAcAAAA43kN/HC+4P0DIhtTBSGlKTlYOIJxNwR45gkLDNQNBdvwAAAaAAGFzbQEAAAABJgdgAn5+AX5gAX4BfmADfn5+AX5gAAF+YAN/f38AYAAAYAJ/fwF+AkMLAXYBZwAAAWIBOAABAWwBMAAAAWwBMQAAAWEBMAABAWwBNgABAWwBXwACAW0BNAAAAW0BMQAAAWEBMQABAWIBagAAAwsKAwQBBQEBBgUFBQUDAQARBhkDfwFBgIDAAAt/AEG4gMAAC38AQcCAwAALB1UHBm1lbW9yeQIAB3VwZ3JhZGUADQ1fX2NvbnN0cnVjdG9yAA8Pd2ViX2F1dGhfdmVyaWZ5ABABXwAUCl9fZGF0YV9lbmQDAQtfX2hlYXBfYmFzZQMCCrEGCmMCAX8BfiOAgICAAEEQayIAJICAgIAAIABBgIDAgABBBRCMgICAAAJAIAAoAgBBAUcNAAALIAAgACkDCDcDACAArUIghkIEhEKEgICAEBCAgICAACEBIABBEGokgICAgAAgAQvbAQIBfgR/AkACQCACQQlLDQBCACEDIAIhBCABIQUDQAJAIAQNACADQgiGQg6EIQMMAwtBASEGAkAgBS0AACIHQd8ARg0AAkAgB0FQakH/AXFBCkkNAAJAIAdBv39qQf8BcUEaSQ0AIAdBn39qQf8BcUEZSw0EIAdBRWohBgwCCyAHQUtqIQYMAQsgB0FSaiEGCyADQgaGIAatQv8Bg4QhAyAEQX9qIQQgBUEBaiEFDAALCyABrUIghkIEhCACrUIghkIEhBCKgICAACEDCyAAQgA3AwAgACADNwMIC3kBAX4CQAJAAkAgAEL/AYNCyABSDQAgABCBgICAAEKAgICAcINCgICAgIAEUg0AEIuAgIAAIgFCAhCCgICAAEIBUg0BIAFCAhCDgICAACIBQv8Bg0LNAFENAgsACxCOgICAAAALIAEQhICAgAAaIAAQhYCAgAAaQgILCQAQk4CAgAAACyUAAkAgAEL/AYNCzQBRDQAACxCLgICAACAAQgIQhoCAgAAaQgIL7AEBAn4CQCAAQv8Bg0LMAFINAEKDgICAECEBAkAgAEGFgMCAAEEHEJGAgIAAIgIQh4CAgABCAVINACAAIAIQiICAgAAiAkL/AYNCyQBSDQEgAhCJgICAABCEgICAABogAEGMgMCAAEEXEJGAgIAAIgIQh4CAgABCAVINACAAIAIQiICAgAAiAUL/AYNCyQBSDQEgARCJgICAABCEgICAABpCAiEBIABBo4DAgABBFRCRgICAACICEIeAgIAAQgFSDQAgACACEIiAgIAAIgBC/wGDQskAUg0BIAAQiYCAgAAQhICAgAAaCyABDwsAC0UCAX8BfiOAgICAAEEQayICJICAgIAAIAIgACABEIyAgIAAAkAgAigCAEEBRw0AAAsgAikDCCEDIAJBEGokgICAgAAgAwsDAAALCQAQkoCAgAAACwIACwtBAQBBgIDAAAs4QWRtaW5hY2NvdW50d2ViX2F1dGhfZG9tYWluX2FjY291bnRjbGllbnRfZG9tYWluX2FjY291bnQAnwEOY29udHJhY3RtZXRhdjAAAAAAAAAAA3NlcAAAAAACNDUAAAAAAAAAAAAHdmVyc2lvbgAAAAAFMC4xLjAAAAAAAAAAAAAABXJzdmVyAAAAAAAABjEuODcuMAAAAAAAAAAAAAhyc3Nka3ZlcgAAAC8yMi4wLjUjMjVkYWFmMzk3OTcxZjJjMTVmZDJhNWZkMGE5OTY3MDIwYTE5Y2ZjYgAAywIOY29udHJhY3RzcGVjdjAAAAACAAAAAAAAAAAAAAAHRGF0YUtleQAAAAABAAAAAAAAAAAAAAAFQWRtaW4AAAAAAAAAAAAAAAAAAAd1cGdyYWRlAAAAAAEAAAAAAAAADW5ld193YXNtX2hhc2gAAAAAAAPuAAAAIAAAAAAAAAAEAAAAAAAAAAAAAAAMV2ViQXV0aEVycm9yAAAAAQAAAAAAAAAPTWlzc2luZ0FyZ3VtZW50AAAAAAEAAAAAAAAAAAAAAA1fX2NvbnN0cnVjdG9yAAAAAAAAAQAAAAAAAAAFYWRtaW4AAAAAAAATAAAAAAAAAAAAAAAAAAAAD3dlYl9hdXRoX3ZlcmlmeQAAAAABAAAAAAAAAARhcmdzAAAD7AAAABEAAAAQAAAAAQAAA+kAAAPtAAAAAAAAB9AAAAAMV2ViQXV0aEVycm9yAB4RY29udHJhY3RlbnZtZXRhdjAAAAAAAAAAFgAAAAAAAAAA"
          }
        ],
        "latestLedger": 552592
      }    
        """
      .trimIndent()

  private val validAuthEntries =
    ValidationRequest.builder()
      .authorizationEntries(
        "AAAAAgAAAAEAAAABMXx6BpvcLPv+Ys0+pKSVYuT5yS/rba13ZMWowRmb+pxF2uWzaxsY/AAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAg0rDjCmCu2tWgC4nvNxeBkA6AXR61vOlF9kmFcoEQPlUAAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAo074x7qA8Iqyn/P1Ewffdh7zMeBtIHvcMhTaUyIBzPEyTx67xLr9pO2AToTSh/VHFki+g3lfEz8eZsh0w0b0BQAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAAAAAAAQAAAAAAAAAAjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0rVNLbc72XYAAIcHUAAAAQAAAAAQAAAAEAAAARAAAAAQAAAAIAAAAPAAAACnB1YmxpY19rZXkAAAAAAA0AAAAgjrOMLlG0mzEwDNcl9ubzXfJK6NTBBWbiva4e2Rq/ra0AAAAPAAAACXNpZ25hdHVyZQAAAAAAAA0AAABAw4WS+M2bdw9HoLBOiFT9DjqU02Z8gm13Mk0/sBS2AIdC7AbxmoWtS/o1A6feb/hNixTaSBArU0SZKx/l3p5TBAAAAAAAAAAB9rB6Ki9HordR0vv2WusMZEtYjSf5gJC5lIzUxSZAimgAAAAPd2ViX2F1dGhfdmVyaWZ5AAAAAAEAAAARAAAAAQAAAAUAAAAPAAAAB2FjY291bnQAAAAADgAAADhDQVlYWTZRR1RQT0NaNjc2TUxHVDVKRkVTVlJPSjZPSkY3VlczTExYTVRDMlJRSVpUUDVKWU5FTAAAAA8AAAALaG9tZV9kb21haW4AAAAADgAAABVodHRwOi8vbG9jYWxob3N0OjgwODAAAAAAAAAPAAAABW5vbmNlAAAAAAAADgAAACRkOTQ2YTFiOS01MzExLTQxMDgtYmQ1MC1hM2YxZjQ4YWY4ZDYAAAAPAAAAD3dlYl9hdXRoX2RvbWFpbgAAAAAOAAAADmxvY2FsaG9zdDo4MDgwAAAAAAAPAAAAF3dlYl9hdXRoX2RvbWFpbl9hY2NvdW50AAAAAA4AAAA4R0NITEhEQk9LRzJKV01KUUJUTFNMNVhHNk5PN0VTWEkyVEFRS1pYQ1hXWEI1V0kyWDZXMjMzUFIAAAAA"
      )
      .build()

  private fun nonceArg(transaction: Transaction): String =
    (transaction.operations[0] as InvokeHostFunctionOperation)
      .hostFunction
      .invokeContract
      .args[0]
      .map
      .scMap
      .first { it.key.sym.scSymbol.toString() == "nonce" }
      .`val`
      .str
      .scString
      .toString()

  @Test
  fun `test getChallenge writes the nonce only after the rpc calls`() {
    val transaction = slot<Transaction>()
    val nonceId = slot<String>()
    every { stellarRpc.simulateTransaction(capture(transaction)) } returns
      GsonUtils.getInstance()
        .fromJson(jsonSimulateTransactionResponse, SimulateTransactionResponse::class.java)
    every { nonceManager.createWithId(capture(nonceId), 300) } returns mockk()

    sep45Service.getChallenge(challengeRequestFor("http://localhost:8080"))

    verifyOrder {
      stellarRpc.simulateTransaction(any())
      stellarRpc.sorobanServer
      nonceManager.createWithId(any(), 300)
    }
    assertEquals(nonceArg(transaction.captured), nonceId.captured)
  }

  @Test
  fun `test getChallenge writes no nonce when the simulation fails`() {
    val badSimulateResponse = mockk<SimulateTransactionResponse>()
    every { stellarRpc.simulateTransaction(any()) } returns badSimulateResponse
    every { badSimulateResponse.error } returns "some error"

    assertThrows(InternalServerErrorException::class.java) {
      sep45Service.getChallenge(challengeRequestFor("http://localhost:8080"))
    }
    verify(exactly = 0) { nonceManager.createWithId(any(), any()) }
  }

  @Test
  fun `test getChallenge writes no nonce when the rpc call throws`() {
    every { stellarRpc.simulateTransaction(any()) } throws RuntimeException("rpc down")

    assertThrows(RuntimeException::class.java) {
      sep45Service.getChallenge(challengeRequestFor("http://localhost:8080"))
    }
    verify(exactly = 0) { nonceManager.createWithId(any(), any()) }
  }

  @Test
  fun `test validate consumes the nonce only after the simulation`() {
    every { jwtService.encode<Sep45Jwt>(any()) } returns "header.payload.signature"

    sep45Service.validate(validAuthEntries)

    verifyOrder {
      stellarRpc.simulateTransaction(any())
      nonceManager.verifyAndUse("d946a1b9-5311-4108-bd50-a3f1f48af8d6")
    }
  }

  @Test
  fun `test validate leaves the nonce unused when the simulation fails`() {
    val badSimulateResponse = mockk<SimulateTransactionResponse>()
    every { stellarRpc.simulateTransaction(any()) } returns badSimulateResponse
    every { badSimulateResponse.error } returns "some error"

    assertThrows(InvalidRequestException::class.java) { sep45Service.validate(validAuthEntries) }
    verify(exactly = 0) { nonceManager.verifyAndUse(any()) }
    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }

  @Test
  fun `test validate rejects an unknown or used nonce after the simulation`() {
    every { nonceManager.verifyAndUse(any()) } returns false

    assertThrows(SepValidationException::class.java) { sep45Service.validate(validAuthEntries) }
    verify(exactly = 1) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }

  // HackerOne #4209933: the real ClientDomainHelper (no static mock) against the report's document,
  // one table header of a single 68,000-character segment followed by thousands of inline tables,
  // with no SIGNING_KEY.
  private val clientDomainNotPresent = "SIGNING_KEY not present in 'client_domain' TOML"

  private fun authEntriesWithClientDomain(
    clientDomain: String,
    clientDomainAccount: String,
  ): ValidationRequest =
    authEntriesWithExtraArgs(
      "client_domain" to clientDomain,
      "client_domain_account" to clientDomainAccount,
    )

  private fun authEntriesWithExtraArgs(vararg extraArgs: Pair<String, String>): ValidationRequest {
    val signingKp =
      KeyPair.fromSecretSeed("SAX3AH622R2XT6DXWWSRIDCMMUCCMATBZ5U6XKJWDO7M2EJUBFC3AW5X")
    val network = Network(Network.TESTNET.networkPassphrase)
    val entries =
      SorobanAuthorizationEntries.fromXdrBase64(VALID_AUTH_ENTRIES_XDR).sorobanAuthorizationEntries
    val rewritten =
      entries.map { entry ->
        val args = entry.rootInvocation.function.contractFn.args
        val kept = args[0].map.scMap.toMutableList()
        extraArgs.forEach { (key, value) ->
          kept.add(SCMapEntry.builder().key(Scv.toSymbol(key)).`val`(Scv.toString(value)).build())
        }
        args[0].map = SCMap(kept.sortedBy { it.key.sym.scSymbol.toString() }.toTypedArray())
        val isServerEntry =
          entry.credentials.address.address.discriminant == SCAddressType.SC_ADDRESS_TYPE_ACCOUNT &&
            KeyPair.fromXdrPublicKey(entry.credentials.address.address.accountId.accountID)
              .accountId == signingKp.accountId
        if (isServerEntry) Auth.authorizeEntry(entry, signingKp, 123465L, network) else entry
      }
    return ValidationRequest.builder()
      .authorizationEntries(SorobanAuthorizationEntries(rewritten.toTypedArray()).toXdrBase64())
      .build()
  }

  @Test
  fun `test getChallenge refuses the one-long-header client_domain document as missing and creates no nonce`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    ClientDomainTomlFixtures.withTomlServer(
      ClientDomainTomlFixtures.reportDocument().toByteArray()
    ) { host ->
      val challengeRequest =
        ChallengeRequest.builder()
          .account(TEST_CONTRACT_ID)
          .homeDomain("http://localhost:8080")
          .clientDomain(host)
          .build()

      val tasksBefore = ClientDomainTomlFixtures.clientDomainCompletedTasks()
      val start = System.nanoTime()
      val ex =
        assertThrows(SepException::class.java) { sep45Service.getChallenge(challengeRequest) }
      val ms = (System.nanoTime() - start) / 1_000_000

      assertEquals(clientDomainNotPresent, ex.message)
      assertTrue(ms < 2_500, "took ${ms}ms")
      assertTrue(
        ClientDomainTomlFixtures.awaitClientDomainTaskCompleted(tasksBefore),
        "the fetch did not run on the bounded client_domain pool",
      )
      verify(exactly = 0) { nonceManager.create(any()) }
    }
  }

  @Test
  fun `test validate refuses the one-long-header client_domain document as missing and consumes no nonce`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    ClientDomainTomlFixtures.withTomlServer(
      ClientDomainTomlFixtures.reportDocument().toByteArray()
    ) { host ->
      val request = authEntriesWithClientDomain(host, OTHER_CLIENT_DOMAIN_KEY)

      val tasksBefore = ClientDomainTomlFixtures.clientDomainCompletedTasks()
      val start = System.nanoTime()
      val ex = assertThrows(SepException::class.java) { sep45Service.validate(request) }
      val ms = (System.nanoTime() - start) / 1_000_000

      assertEquals(clientDomainNotPresent, ex.message)
      assertTrue(ms < 2_500, "took ${ms}ms")
      assertTrue(
        ClientDomainTomlFixtures.awaitClientDomainTaskCompleted(tasksBefore),
        "the fetch did not run on the bounded client_domain pool",
      )
      verify(exactly = 0) { nonceManager.verifyAndUse(any()) }
    }
  }

  @Test
  fun `test validate rejects client_domain outside an explicit allow list without fetching it`() {
    every { sep45Config.clientAllowList } returns listOf("known-wallet")
    every { sep45Config.allowedClientDomains } returns listOf("known-wallet.example.com")
    val requests = AtomicInteger()
    ClientDomainTomlFixtures.withTomlServer(
      ClientDomainTomlFixtures.reportDocument().toByteArray(),
      requests,
    ) { host ->
      val request = authEntriesWithClientDomain(host, OTHER_CLIENT_DOMAIN_KEY)

      val ex =
        assertThrows(SepNotAuthorizedException::class.java) { sep45Service.validate(request) }

      assertEquals("client_domain is not allow-listed", ex.message)
      assertEquals(0, requests.get())
    }
  }

  // HackerOne #4210811: the real ClientDomainHelper against the inline-table document,
  // `x={a.a.a...a={}}` (100,009 bytes), with no SIGNING_KEY.
  @Test
  fun `test getChallenge refuses the inline-table client_domain document as missing and creates no nonce`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    ClientDomainTomlFixtures.withTomlServer(
      ClientDomainTomlFixtures.inlineTableDocument().toByteArray()
    ) { host ->
      val challengeRequest =
        ChallengeRequest.builder()
          .account(TEST_CONTRACT_ID)
          .homeDomain("http://localhost:8080")
          .clientDomain(host)
          .build()

      val tasksBefore = ClientDomainTomlFixtures.clientDomainCompletedTasks()
      val start = System.nanoTime()
      val ex =
        assertThrows(SepException::class.java) { sep45Service.getChallenge(challengeRequest) }
      val ms = (System.nanoTime() - start) / 1_000_000

      assertEquals(clientDomainNotPresent, ex.message)
      assertTrue(ms < 2_500, "took ${ms}ms")
      assertTrue(
        ClientDomainTomlFixtures.awaitClientDomainTaskCompleted(tasksBefore),
        "the fetch did not run on the bounded client_domain pool",
      )
      verify(exactly = 0) { nonceManager.create(any()) }
    }
  }

  @Test
  fun `test validate refuses the inline-table client_domain document as missing and consumes no nonce`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    ClientDomainTomlFixtures.withTomlServer(
      ClientDomainTomlFixtures.inlineTableDocument().toByteArray()
    ) { host ->
      val request = authEntriesWithClientDomain(host, OTHER_CLIENT_DOMAIN_KEY)

      val tasksBefore = ClientDomainTomlFixtures.clientDomainCompletedTasks()
      val start = System.nanoTime()
      val ex = assertThrows(SepException::class.java) { sep45Service.validate(request) }
      val ms = (System.nanoTime() - start) / 1_000_000

      assertEquals(clientDomainNotPresent, ex.message)
      assertTrue(ms < 2_500, "took ${ms}ms")
      assertTrue(
        ClientDomainTomlFixtures.awaitClientDomainTaskCompleted(tasksBefore),
        "the fetch did not run on the bounded client_domain pool",
      )
      verify(exactly = 0) { nonceManager.verifyAndUse(any()) }
    }
  }

  // HackerOne #4289832: a client domain that publishes the server's own SIGNING_KEY would have
  // its contract entry signed by the server.
  @Test
  @LockAndMockStatic([ClientDomainHelper::class])
  fun `test getChallenge refuses a client_domain whose signing key is the server key`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    every { ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(any(), any()) } returns
      SERVER_SIGNING_KEY

    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain("localhost:8080")
        .build()

    val ex =
      assertThrows(BadRequestException::class.java) { sep45Service.getChallenge(challengeRequest) }

    assertEquals(CLIENT_DOMAIN_IS_SERVER_KEY, ex.message)
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { nonceManager.createWithId(any(), any()) }
  }

  @Test
  @LockAndMockStatic([ClientDomainHelper::class])
  fun `test validate refuses a client_domain_account equal to the server key without fetching`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    every { ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(any(), any()) } returns
      SERVER_SIGNING_KEY

    val request = authEntriesWithClientDomain("house.example.com", SERVER_SIGNING_KEY)

    val ex = assertThrows(BadRequestException::class.java) { sep45Service.validate(request) }

    assertEquals(CLIENT_DOMAIN_IS_SERVER_KEY, ex.message)
    verify(exactly = 0) { ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(any(), any()) }
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { nonceManager.verifyAndUse(any()) }
  }

  @Test
  fun `test validate refuses a client_domain_account equal to the server key without client_domain`() {
    val request = authEntriesWithExtraArgs("client_domain_account" to SERVER_SIGNING_KEY)

    val ex = assertThrows(BadRequestException::class.java) { sep45Service.validate(request) }

    assertEquals(CLIENT_DOMAIN_IS_SERVER_KEY, ex.message)
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { nonceManager.verifyAndUse(any()) }
  }

  private fun isServerEntry(entry: SorobanAuthorizationEntry): Boolean =
    entry.credentials.discriminant == SorobanCredentialsType.SOROBAN_CREDENTIALS_ADDRESS &&
      entry.credentials.address.address.discriminant == SCAddressType.SC_ADDRESS_TYPE_ACCOUNT &&
      KeyPair.fromXdrPublicKey(entry.credentials.address.address.accountId.accountID).accountId ==
        SERVER_SIGNING_KEY

  private fun isSigned(entry: SorobanAuthorizationEntry): Boolean =
    entry.credentials.discriminant == SorobanCredentialsType.SOROBAN_CREDENTIALS_ADDRESS &&
      entry.credentials.address.signature.discriminant != SCValType.SCV_VOID

  private fun simulatedAuth(): List<String> =
    GsonUtils.getInstance()
      .fromJson(jsonSimulateTransactionResponse, SimulateTransactionResponse::class.java)
      .results[0]
      .auth

  @Test
  fun `test getChallenge refuses a simulation answer with two entries for the server key`() {
    val json =
      GsonUtils.getInstance().fromJson(jsonSimulateTransactionResponse, JsonObject::class.java)
    val auth = json.getAsJsonArray("results")[0].asJsonObject.getAsJsonArray("auth")
    val serverXdr =
      auth.map { it.asString }.single { isServerEntry(SorobanAuthorizationEntry.fromXdrBase64(it)) }
    auth.add(serverXdr)
    every { stellarRpc.simulateTransaction(any()) } returns
      GsonUtils.getInstance().fromJson(json, SimulateTransactionResponse::class.java)

    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain(null)
        .build()

    val ex =
      assertThrows(InternalServerErrorException::class.java) {
        sep45Service.getChallenge(challengeRequest)
      }

    assertEquals("Failed to build the challenge", ex.message)
    verify(exactly = 0) { nonceManager.createWithId(any(), any()) }
  }

  @Test
  fun `test getChallenge signs only the server entry and leaves the others as simulated`() {
    val simulated = simulatedAuth()
    assertEquals(1, simulated.count { isServerEntry(SorobanAuthorizationEntry.fromXdrBase64(it)) })
    assertTrue(simulated.size > 1)

    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain(null)
        .build()

    val response = sep45Service.getChallenge(challengeRequest)
    val entries =
      SorobanAuthorizationEntries.fromXdrBase64(response.authorizationEntries)
        .sorobanAuthorizationEntries

    assertEquals(simulated.size, entries.size)
    val signed = entries.filter { isSigned(it) }
    assertEquals(1, signed.size)
    assertTrue(isServerEntry(signed[0]))
    entries.forEachIndexed { i, entry ->
      if (!isServerEntry(entry)) assertEquals(simulated[i], entry.toXdrBase64())
    }
  }

  @Test
  fun `test validate refuses entries with two signed entries for the server key`() {
    val entries =
      SorobanAuthorizationEntries.fromXdrBase64(validationRequest().authorizationEntries)
        .sorobanAuthorizationEntries
    val serverEntry = entries.single { isServerEntry(it) }
    assertTrue(isSigned(serverEntry))
    val request =
      ValidationRequest.builder()
        .authorizationEntries(
          SorobanAuthorizationEntries((entries.toList() + serverEntry).toTypedArray()).toXdrBase64()
        )
        .build()

    val ex = assertThrows(BadRequestException::class.java) { sep45Service.validate(request) }

    assertEquals("Invalid number of server authorization entries", ex.message)
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { nonceManager.verifyAndUse(any()) }
  }

  /** A copy of the server's entry, addressed to [account] instead. */
  private fun entryFor(serverEntry: SorobanAuthorizationEntry, account: String) =
    SorobanAuthorizationEntry.fromXdrBase64(serverEntry.toXdrBase64()).also {
      it.credentials.address.address = Address(account).toSCAddress()
    }

  private fun argsOf(entry: SorobanAuthorizationEntry): Map<String, String> =
    entry.rootInvocation.function.contractFn.args[0].map.scMap.associate {
      it.key.sym.scSymbol.toString() to it.`val`.str.scString.toString()
    }

  @Test
  @LockAndMockStatic([ClientDomainHelper::class])
  fun `test getChallenge with a client_domain of its own key signs only the server entry`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    every { ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(any(), any()) } returns
      OTHER_CLIENT_DOMAIN_KEY
    val json =
      GsonUtils.getInstance().fromJson(jsonSimulateTransactionResponse, JsonObject::class.java)
    val auth = json.getAsJsonArray("results")[0].asJsonObject.getAsJsonArray("auth")
    val serverEntry =
      auth.map { SorobanAuthorizationEntry.fromXdrBase64(it.asString) }.single { isServerEntry(it) }
    val clientDomainXdr = entryFor(serverEntry, OTHER_CLIENT_DOMAIN_KEY).toXdrBase64()
    auth.add(clientDomainXdr)
    val simulated = slot<Transaction>()
    every { stellarRpc.simulateTransaction(capture(simulated)) } returns
      GsonUtils.getInstance().fromJson(json, SimulateTransactionResponse::class.java)

    val response =
      sep45Service.getChallenge(
        ChallengeRequest.builder()
          .account(TEST_CONTRACT_ID)
          .homeDomain("http://localhost:8080")
          .clientDomain("wallet.example.com")
          .build()
      )

    val sentArgs =
      (simulated.captured.operations[0] as InvokeHostFunctionOperation)
        .hostFunction
        .invokeContract
        .args[0]
        .map
        .scMap
        .associate { it.key.sym.scSymbol.toString() to it.`val`.str.scString.toString() }
    assertEquals("wallet.example.com", sentArgs["client_domain"])
    assertEquals(OTHER_CLIENT_DOMAIN_KEY, sentArgs["client_domain_account"])
    assertEquals(SERVER_SIGNING_KEY, sentArgs["web_auth_domain_account"])

    val entries =
      SorobanAuthorizationEntries.fromXdrBase64(response.authorizationEntries)
        .sorobanAuthorizationEntries
    assertEquals(3, entries.size)
    val signed = entries.filter { isSigned(it) }
    assertEquals(1, signed.size)
    assertTrue(isServerEntry(signed[0]))
    assertEquals(clientDomainXdr, entries[2].toXdrBase64())
  }

  @Test
  @LockAndMockStatic([ClientDomainHelper::class])
  fun `test validate with a client_domain of its own key issues a token naming the client domain`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    every { ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(any(), any()) } returns
      OTHER_CLIENT_DOMAIN_KEY
    val entries =
      SorobanAuthorizationEntries.fromXdrBase64(
          authEntriesWithClientDomain("wallet.example.com", OTHER_CLIENT_DOMAIN_KEY)
            .authorizationEntries
        )
        .sorobanAuthorizationEntries
    val clientDomainEntry = entryFor(entries.single { isServerEntry(it) }, OTHER_CLIENT_DOMAIN_KEY)
    assertEquals(OTHER_CLIENT_DOMAIN_KEY, argsOf(clientDomainEntry)["client_domain_account"])
    val request =
      ValidationRequest.builder()
        .authorizationEntries(
          SorobanAuthorizationEntries((entries.toList() + clientDomainEntry).toTypedArray())
            .toXdrBase64()
        )
        .build()
    val encoded = slot<Sep45Jwt>()
    every { jwtService.encode(capture(encoded)) } returns "header.payload.signature"

    val response = sep45Service.validate(request)

    assertEquals("header.payload.signature", response.token)
    assertEquals("wallet.example.com", encoded.captured.clientDomain)
    assertEquals(TEST_CONTRACT_ID, encoded.captured.sub)
    verify(exactly = 1) { nonceManager.verifyAndUse(any()) }
  }

  // HackerOne #4290990: the reported client_domain of 18,400 combining marks, with the real
  // ClientDomainHelper, is refused by its length bound before it is parsed or pooled.
  private val overLongClientDomain: String =
    ("\u0301".repeat(9_200) + "\u0316".repeat(9_200)).also { assertEquals(18_400, it.length) }

  // CDLEN-08
  @Test
  fun `test getChallenge refuses an over-long client_domain before it is fetched`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    val challengeRequest =
      ChallengeRequest.builder()
        .account(TEST_CONTRACT_ID)
        .homeDomain("http://localhost:8080")
        .clientDomain(overLongClientDomain)
        .build()

    val ex = assertThrows(SepException::class.java) { sep45Service.getChallenge(challengeRequest) }

    assertEquals("client_domain is too long.", ex.message)
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { nonceManager.createWithId(any(), any()) }
  }

  // The fixture carries two entries and the client_domain is added to both, so 18,400 marks (the
  // reporter used one entry) exceed the 50,000-character body cap; 8,000 marks still fit and are
  // far over the 259-character bound.
  private val overLongClientDomainInXdr: String =
    ("\u0301".repeat(4_000) + "\u0316".repeat(4_000)).also { assertEquals(8_000, it.length) }

  // CDLEN-09
  @Test
  fun `test validate refuses an over-long client_domain before signature, simulation and nonce`() {
    every { sep45Config.clientAllowList } returns null
    every { sep45Config.allowedClientDomains } returns emptyList()
    val request =
      authEntriesWithClientDomain(
        overLongClientDomainInXdr,
        // any account other than the server key, which ANCHOR-1650 refuses before the fetch
        KeyPair.random().accountId,
      )

    assertTrue(request.authorizationEntries.length <= 50_000)
    val ex = assertThrows(SepException::class.java) { sep45Service.validate(request) }

    assertEquals("client_domain is too long.", ex.message)
    verify(exactly = 0) { stellarRpc.simulateTransaction(any()) }
    verify(exactly = 0) { nonceManager.verifyAndUse(any()) }
    verify(exactly = 0) { jwtService.encode<Sep45Jwt>(any()) }
  }
}
