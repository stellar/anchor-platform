@file:Suppress("unused")

package org.stellar.anchor.sep10

import com.google.gson.annotations.SerializedName
import io.jsonwebtoken.Jwts
import io.mockk.*
import io.mockk.impl.annotations.MockK
import java.io.IOException
import java.math.BigInteger
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.stream.Stream
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.Logger
import org.slf4j.helpers.MessageFormatter
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.TestConstants.Companion.TEST_ACCOUNT
import org.stellar.anchor.TestConstants.Companion.TEST_CLIENT_DOMAIN
import org.stellar.anchor.TestConstants.Companion.TEST_CLIENT_TOML
import org.stellar.anchor.TestConstants.Companion.TEST_HOME_DOMAIN
import org.stellar.anchor.TestConstants.Companion.TEST_HOME_DOMAIN_PATTERN
import org.stellar.anchor.TestConstants.Companion.TEST_MEMO
import org.stellar.anchor.TestConstants.Companion.TEST_SIGNING_SEED
import org.stellar.anchor.TestConstants.Companion.TEST_WEB_AUTH_DOMAIN
import org.stellar.anchor.api.exception.*
import org.stellar.anchor.api.sep.sep10.ChallengeRequest
import org.stellar.anchor.api.sep.sep10.ChallengeResponse
import org.stellar.anchor.api.sep.sep10.ValidationRequest
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.auth.NonceManager
import org.stellar.anchor.auth.Sep10Jwt
import org.stellar.anchor.client.ClientFinder
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.config.Sep10Config
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.anchor.ledger.LedgerClient
import org.stellar.anchor.setupMock
import org.stellar.anchor.util.ClientDomainHelper
import org.stellar.anchor.util.ClientDomainTomlFixtures
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log
import org.stellar.anchor.util.NetUtil
import org.stellar.sdk.*
import org.stellar.sdk.Network.*
import org.stellar.sdk.exception.InvalidSep10ChallengeException
import org.stellar.sdk.operations.ManageDataOperation
import org.stellar.walletsdk.auth.DefaultAuthHeaderSigner
import org.stellar.walletsdk.auth.createAuthSignToken
import org.stellar.walletsdk.horizon.AccountKeyPair
import org.stellar.walletsdk.horizon.SigningKeyPair
import org.stellar.walletsdk.util.toJava

@Suppress("unused")
internal class TestSigner(
  @SerializedName("key") val key: String,
  @SerializedName("type") val type: String,
  @SerializedName("weight") val weight: Int,
  @SerializedName("sponsor") val sponsor: String,
) {
  fun toSigner(): LedgerClient.Signer {
    val gson = GsonUtils.getInstance()
    val json = gson.toJson(this)
    return gson.fromJson(json, LedgerClient.Signer::class.java)
  }
}

@ExtendWith(LockAndMockTest::class)
internal class Sep10ServiceTest {
  companion object {
    @JvmStatic
    fun homeDomains(): Stream<String> {
      return Stream.of(null, TEST_HOME_DOMAIN)
    }

    @JvmStatic
    fun stellarNetworks(): Stream<Arguments> {
      return Stream.of(
        Arguments.of("https://horizon-testnet.stellar.org", TESTNET),
        Arguments.of("https://horizon-futurenet.stellar.org", FUTURENET),
      )
    }
  }

  @MockK(relaxed = true) lateinit var stellarNetworkConfig: StellarNetworkConfig
  @MockK(relaxed = true) lateinit var secretConfig: SecretConfig
  @MockK(relaxed = true) lateinit var sep10Config: Sep10Config
  @MockK(relaxed = true) lateinit var ledgerClient: LedgerClient
  @MockK(relaxed = true) lateinit var clientFinder: ClientFinder
  @MockK(relaxed = true) lateinit var nonceManager: NonceManager

  private lateinit var jwtService: JwtService
  private lateinit var sep10Service: Sep10Service
  private lateinit var httpClient: OkHttpClient
  private val clientKeyPair: KeyPair = KeyPair.random()
  private val clientDomainKeyPair: KeyPair = KeyPair.random()

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    every { sep10Config.webAuthDomain } returns TEST_WEB_AUTH_DOMAIN
    every { sep10Config.authTimeout } returns 900
    every { sep10Config.jwtTimeout } returns 900
    every { sep10Config.homeDomains } returns listOf(TEST_HOME_DOMAIN, TEST_HOME_DOMAIN_PATTERN)

    every { stellarNetworkConfig.stellarNetworkPassphrase } returns TESTNET.networkPassphrase

    secretConfig.setupMock()

    // Default to "not a replay" so existing tests that don't exercise replay protection keep
    // passing; tests that specifically test replay protection override this.
    every { nonceManager.claim(any(), any(), any()) } returns true

    this.jwtService = spyk(JwtService(secretConfig))
    this.sep10Service =
      Sep10Service(
        stellarNetworkConfig,
        secretConfig,
        sep10Config,
        ledgerClient,
        jwtService,
        clientFinder,
        nonceManager
      )
  }

  @Synchronized
  fun createTestChallenge(
    clientDomain: String,
    homeDomain: String,
    signWithClientDomain: Boolean,
  ): String {
    val now = System.currentTimeMillis() / 1000L
    val signer = KeyPair.fromSecretSeed(TEST_SIGNING_SEED)
    val memo = MemoId(TEST_MEMO.toLong())
    val txn =
      Sep10ChallengeWrapper.instance()
        .newChallenge(
          signer,
          Network(TESTNET.networkPassphrase),
          clientKeyPair.accountId,
          homeDomain,
          TEST_WEB_AUTH_DOMAIN,
          TimeBounds(now, now + 900),
          clientDomain,
          if (clientDomain.isEmpty()) "" else clientDomainKeyPair.accountId,
          memo,
        )
    txn.sign(clientKeyPair)
    if (clientDomain.isNotEmpty() && signWithClientDomain) {
      txn.sign(clientDomainKeyPair)
    }
    return txn.toEnvelopeXdrBase64()
  }

  /**
   * Builds a challenge signed by [clientKeyPair] twice, to test that a duplicate signature from the
   * same signer isn't counted as two independent signers' worth of weight.
   */
  @Synchronized
  fun createTestChallengeSignedTwiceByClient(homeDomain: String): String {
    val now = System.currentTimeMillis() / 1000L
    val signer = KeyPair.fromSecretSeed(TEST_SIGNING_SEED)
    val memo = MemoId(TEST_MEMO.toLong())
    val txn =
      Sep10ChallengeWrapper.instance()
        .newChallenge(
          signer,
          Network(TESTNET.networkPassphrase),
          clientKeyPair.accountId,
          homeDomain,
          TEST_WEB_AUTH_DOMAIN,
          TimeBounds(now, now + 900),
          "",
          "",
          memo,
        )
    txn.sign(clientKeyPair)
    txn.sign(clientKeyPair)
    return txn.toEnvelopeXdrBase64()
  }

  /**
   * Builds a challenge shaped correctly (source account = the real SIGNING_KEY's account) but
   * signed by an impostor key instead of the real SIGNING_KEY, to test that a forged/self-signed
   * challenge is rejected.
   */
  @Synchronized
  fun createTestChallengeSignedByWrongServerKey(homeDomain: String): String {
    val now = System.currentTimeMillis() / 1000L
    val realServerKeyPair = KeyPair.fromSecretSeed(TEST_SIGNING_SEED)
    val impostorKeyPair = KeyPair.random()

    val nonce = ByteArray(48)
    SecureRandom().nextBytes(nonce)
    val encodedNonce = Base64.getEncoder().encode(nonce)

    val sourceAccount = Account(realServerKeyPair.accountId, -1L)
    val homeDomainOp =
      ManageDataOperation.builder()
        .name("$homeDomain auth")
        .value(encodedNonce)
        .sourceAccount(clientKeyPair.accountId)
        .build()
    val webAuthDomainOp =
      ManageDataOperation.builder()
        .name("web_auth_domain")
        .value(TEST_WEB_AUTH_DOMAIN.toByteArray())
        .sourceAccount(realServerKeyPair.accountId)
        .build()

    val txn =
      TransactionBuilder(sourceAccount, Network(TESTNET.networkPassphrase))
        .addPreconditions(
          TransactionPreconditions.builder().timeBounds(TimeBounds(now, now + 900)).build()
        )
        .setBaseFee(100)
        .addOperation(homeDomainOp)
        .addOperation(webAuthDomainOp)
        .build()

    // Signed by an impostor key instead of the real SIGNING_KEY, even though the transaction's
    // source account is the real server account.
    txn.sign(impostorKeyPair)
    txn.sign(clientKeyPair)
    return txn.toEnvelopeXdrBase64()
  }

  @Test
  fun `test validate challenge rejects a challenge not signed by SIGNING_KEY`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedByWrongServerKey(TEST_HOME_DOMAIN)

    assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `test validate challenge rejects signature weight below medium threshold`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    val mockSigners =
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 10, "").toSigner())
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 15
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse

    // The client's only signer has weight 10, below the account's medium threshold of 15.
    assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `test validate challenge does not double-count a duplicate signature from the same signer`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedTwiceByClient(TEST_HOME_DOMAIN)

    val mockSigners =
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 10, "").toSigner())
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 15
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse

    // The single signer's weight (10) is below the threshold (15). If the duplicate signature
    // were double-counted as 20, this would incorrectly succeed -- it must still be rejected.
    assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }
  }

  /** Builds a challenge for [clientKeyPair]'s account, signed by the given [signers] instead. */
  @Synchronized
  fun createTestChallengeSignedBy(
    homeDomain: String,
    signers: List<KeyPair>,
    clientDomain: String = "",
  ): String {
    val now = System.currentTimeMillis() / 1000L
    val serverSigner = KeyPair.fromSecretSeed(TEST_SIGNING_SEED)
    val memo = MemoId(TEST_MEMO.toLong())
    val txn =
      Sep10ChallengeWrapper.instance()
        .newChallenge(
          serverSigner,
          Network(TESTNET.networkPassphrase),
          clientKeyPair.accountId,
          homeDomain,
          TEST_WEB_AUTH_DOMAIN,
          TimeBounds(now, now + 900),
          clientDomain,
          if (clientDomain.isEmpty()) "" else clientDomainKeyPair.accountId,
          memo,
        )
    signers.forEach { txn.sign(it) }
    return txn.toEnvelopeXdrBase64()
  }

  private fun mockAccount(signers: List<TestSigner>, mediumThreshold: Int) {
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { this@mockk.signers } returns signers.map { it.toSigner() }
        every { thresholds.medium } returns mediumThreshold
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse
  }

  private fun signer(key: KeyPair, weight: Int) =
    TestSigner(key.accountId, "SIGNER_KEY_TYPE_ED25519", weight, "")

  private fun validate(xdr: String): Sep10Jwt {
    val vr = ValidationRequest()
    vr.transaction = xdr
    return jwtService.decode(sep10Service.validateChallenge(vr).token, Sep10Jwt::class.java)
  }

  @ParameterizedTest
  @ValueSource(ints = [0, 1])
  fun `test validate challenge rejects a challenge signed only by the client_domain key`(
    mediumThreshold: Int
  ) {
    mockAccount(listOf(signer(clientKeyPair, 1)), mediumThreshold)
    val xdr =
      createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientDomainKeyPair), TEST_CLIENT_DOMAIN)

    assertThrows<InvalidSep10ChallengeException> { validate(xdr) }
    verify(exactly = 0) { nonceManager.claim(any(), any(), any()) }
  }

  @Test
  fun `test validate challenge rejects a challenge signed only by the server`() {
    mockAccount(listOf(signer(clientKeyPair, 1)), 0)

    assertThrows<InvalidSep10ChallengeException> {
      validate(createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf()))
    }
  }

  @Test
  fun `test validate challenge rejects a client_domain key that is a weight-0 account signer`() {
    mockAccount(listOf(signer(clientKeyPair, 1), signer(clientDomainKeyPair, 0)), 0)
    val xdr =
      createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientDomainKeyPair), TEST_CLIENT_DOMAIN)

    assertThrows<InvalidSep10ChallengeException> { validate(xdr) }
  }

  @Test
  fun `test validate challenge rejects a verified signer set whose total weight is zero`() {
    val ex =
      assertThrows<InvalidSep10ChallengeException> {
        sep10Service.validateVerifiedSignersWeight(
          setOf(clientKeyPair.accountId),
          setOf(Sep10Challenge.Signer(clientKeyPair.accountId, 0)),
          null,
          clientKeyPair.accountId,
        )
      }
    assertTrue(ex.message!!.contains(clientKeyPair.accountId))

    assertThrows<InvalidSep10ChallengeException> {
      sep10Service.validateVerifiedSignersWeight(
        setOf(),
        setOf(Sep10Challenge.Signer(clientKeyPair.accountId, 1)),
        null,
        clientKeyPair.accountId,
      )
    }
  }

  @Test
  fun `test validate challenge accepts a verified signer set with weight exactly 1`() {
    assertDoesNotThrow {
      sep10Service.validateVerifiedSignersWeight(
        setOf(clientKeyPair.accountId),
        setOf(
          Sep10Challenge.Signer(clientKeyPair.accountId, 1),
          Sep10Challenge.Signer(KeyPair.random().accountId, 0),
        ),
        null,
        clientKeyPair.accountId,
      )
    }
  }

  @Test
  fun `test validate challenge counts a duplicated key once at its highest weight and sums mixed weights`() {
    val other = KeyPair.random().accountId
    assertDoesNotThrow {
      sep10Service.validateVerifiedSignersWeight(
        setOf(clientKeyPair.accountId),
        setOf(
          Sep10Challenge.Signer(clientKeyPair.accountId, 0),
          Sep10Challenge.Signer(clientKeyPair.accountId, 1),
        ),
        null,
        clientKeyPair.accountId,
      )
      sep10Service.validateVerifiedSignersWeight(
        setOf(clientKeyPair.accountId, other),
        setOf(
          Sep10Challenge.Signer(clientKeyPair.accountId, 0),
          Sep10Challenge.Signer(other, 1),
        ),
        null,
        clientKeyPair.accountId,
      )
    }
  }

  @Test
  fun `test validate challenge succeeds with the master key at weight 1 and medium threshold 0`() {
    mockAccount(listOf(signer(clientKeyPair, 1)), 0)

    val token = validate(createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientKeyPair)))

    assertTrue(token.sub.startsWith(clientKeyPair.accountId))
  }

  @Test
  fun `test validate challenge succeeds with client_domain signed by a weight-1 signer and the client_domain key`() {
    mockAccount(listOf(signer(clientKeyPair, 1)), 0)
    val xdr =
      createTestChallengeSignedBy(
        TEST_HOME_DOMAIN,
        listOf(clientKeyPair, clientDomainKeyPair),
        TEST_CLIENT_DOMAIN,
      )

    assertEquals(TEST_CLIENT_DOMAIN, validate(xdr).clientDomain)
  }

  @Test
  fun `test validate challenge rejects nonexistent account signed by server and client_domain and a stranger`() {
    every { ledgerClient.getAccount(any()) } answers
      {
        throw AccountNotFoundException(clientKeyPair.accountId)
      }
    val xdr =
      createTestChallengeSignedBy(
        TEST_HOME_DOMAIN,
        listOf(clientDomainKeyPair, KeyPair.random()),
        TEST_CLIENT_DOMAIN,
      )

    assertThrows<InvalidSep10ChallengeException> { validate(xdr) }
  }

  @Test
  fun `test validate challenge succeeds with a non-master signer only`() {
    val nonMasterSigner = KeyPair.random()
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(nonMasterSigner))

    val mockSigners =
      listOf(TestSigner(nonMasterSigner.accountId, "SIGNER_KEY_TYPE_ED25519", 20, "").toSigner())
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 20
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse

    // clientKeyPair (the account's own/master key) never signs and isn't even a configured
    // signer; only a non-master signer with sufficient weight does.
    assertDoesNotThrow { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `test validate challenge succeeds with multiple non-master signers meeting threshold together`() {
    val signerA = KeyPair.random()
    val signerB = KeyPair.random()
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(signerA, signerB))

    val mockSigners =
      listOf(
        TestSigner(signerA.accountId, "SIGNER_KEY_TYPE_ED25519", 10, "").toSigner(),
        TestSigner(signerB.accountId, "SIGNER_KEY_TYPE_ED25519", 10, "").toSigner(),
      )
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 15
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse

    // Neither non-master signer alone (weight 10) meets the threshold (15), and the account's
    // own master key never signs -- combined (20), they must still be accepted.
    assertDoesNotThrow { sep10Service.validateChallenge(vr) }
  }

  private fun mockClientAccount(mockSigners: List<LedgerClient.Signer>, mediumThreshold: Int) {
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns mediumThreshold
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse
  }

  @Test
  fun `test validate challenge rejects a revoked weight-0 master key when the medium threshold is 0`() {
    val addedSigner = KeyPair.random()
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientKeyPair))
    mockClientAccount(
      listOf(
        TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 0, "").toSigner(),
        TestSigner(addedSigner.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner(),
      ),
      0,
    )

    val ex = assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }

    assertEquals(
      "Transaction not signed by any client signer.",
      ex.message,
    )
  }

  @Test
  fun `test validate challenge rejects an account whose signers all have weight 0`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientKeyPair))
    mockClientAccount(
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 0, "").toSigner()),
      0,
    )

    val ex = assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }

    assertEquals(
      "No verifiable signers provided, at least one G... address must be provided.",
      ex.message,
    )
  }

  @Test
  fun `test validate challenge rejects a challenge signed by both a weight-0 key and a weight-1 signer`() {
    val addedSigner = KeyPair.random()
    val vr = ValidationRequest()
    vr.transaction =
      createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientKeyPair, addedSigner))
    mockClientAccount(
      listOf(
        TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 0, "").toSigner(),
        TestSigner(addedSigner.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner(),
      ),
      0,
    )

    val ex = assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }

    assertEquals(
      "Transaction has unrecognized signatures.",
      ex.message,
    )
  }

  @Test
  fun `test validate challenge rejects a weight-0 key when the medium threshold is 1`() {
    val addedSigner = KeyPair.random()
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientKeyPair))
    mockClientAccount(
      listOf(
        TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 0, "").toSigner(),
        TestSigner(addedSigner.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner(),
      ),
      1,
    )

    val ex = assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }

    assertEquals(
      "Transaction not signed by any client signer.",
      ex.message,
    )
  }

  @Test
  fun `test fetchSigners keeps only ED25519 signers with weight greater than 0`() {
    val zeroWeight = KeyPair.random()
    val weightOne = KeyPair.random()
    val weightFive = KeyPair.random()
    val nonEd25519 = KeyPair.random()
    val account =
      mockk<LedgerClient.Account> {
        every { signers } returns
          listOf(
            TestSigner(zeroWeight.accountId, "SIGNER_KEY_TYPE_ED25519", 0, "").toSigner(),
            TestSigner(weightOne.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner(),
            TestSigner(weightFive.accountId, "SIGNER_KEY_TYPE_ED25519", 5, "").toSigner(),
            TestSigner(nonEd25519.accountId, "SIGNER_KEY_TYPE_HASH_X", 5, "").toSigner(),
          )
      }

    val result = sep10Service.fetchSigners(account)

    assertEquals(
      mapOf(weightOne.accountId to 1, weightFive.accountId to 5),
      result.associate { it.key to it.weight },
    )
  }

  @Test
  fun `test validate challenge succeeds for a default account with master weight 1 and medium threshold 0`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientKeyPair))
    mockClientAccount(
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner()),
      0,
    )

    val response = sep10Service.validateChallenge(vr)
    val jwt = jwtService.decode(response.token, Sep10Jwt::class.java)
    assertEquals("${clientKeyPair.accountId}:$TEST_MEMO", jwt.sub)
  }

  @Test
  fun `test validate challenge succeeds with a weight-1 signer when the master key has weight 0 and the medium threshold is 0`() {
    val addedSigner = KeyPair.random()
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(addedSigner))
    mockClientAccount(
      listOf(
        TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 0, "").toSigner(),
        TestSigner(addedSigner.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner(),
      ),
      0,
    )

    val response = sep10Service.validateChallenge(vr)
    val jwt = jwtService.decode(response.token, Sep10Jwt::class.java)
    assertEquals("${clientKeyPair.accountId}:$TEST_MEMO", jwt.sub)
  }

  /** Builds a normal challenge, then adds one extra, illegitimate signature. */
  @Synchronized
  fun createTestChallengeWithExtraSignature(homeDomain: String): String {
    val now = System.currentTimeMillis() / 1000L
    val signer = KeyPair.fromSecretSeed(TEST_SIGNING_SEED)
    val memo = MemoId(TEST_MEMO.toLong())
    val txn =
      Sep10ChallengeWrapper.instance()
        .newChallenge(
          signer,
          Network(TESTNET.networkPassphrase),
          clientKeyPair.accountId,
          homeDomain,
          TEST_WEB_AUTH_DOMAIN,
          TimeBounds(now, now + 900),
          "",
          "",
          memo,
        )
    txn.sign(clientKeyPair)
    txn.sign(KeyPair.random())
    return txn.toEnvelopeXdrBase64()
  }

  @Test
  fun `test validate challenge rejects nonexistent account with an extra client signature`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallengeWithExtraSignature(TEST_HOME_DOMAIN)

    every { ledgerClient.getAccount(ofType(String::class)) } answers
      {
        throw AccountNotFoundException(clientKeyPair.accountId)
      }

    // With no client_domain, exactly 2 signatures (server + client) are expected when the
    // account doesn't exist on the ledger; a 3rd signature must be rejected.
    assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `test createChallenge() returns response with correct network passphrase`() {
    every { sep10Config.knownCustodialAccountList } returns listOf(TEST_ACCOUNT)
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(null)
        .build()

    val response = sep10Service.createChallenge(cr)

    assertEquals(TESTNET.networkPassphrase, response.networkPassphrase)
  }

  @ParameterizedTest
  @CsvSource(value = ["true,test.client.stellar.org", "false,test.client.stellar.org", "false,"])
  @LockAndMockStatic([NetUtil::class, Sep10Challenge::class, ClientDomainHelper::class])
  fun `test create challenge ok`(clientAttributionRequired: Boolean, clientDomain: String?) {
    every { ClientDomainHelper.validateDomainNotPrivateNetwork(any()) } just Runs
    every { ClientDomainHelper.fetchSigningKeyFromClientDomain(any(), any()) } answers
      {
        callOriginal()
      }
    every { NetUtil.fetch(any()) } returns TEST_CLIENT_TOML
    every { NetUtil.fetch(any(), any(), any()) } returns TEST_CLIENT_TOML

    every { sep10Config.isClientAttributionRequired } returns clientAttributionRequired
    every { sep10Config.allowedClientDomains } returns listOf(TEST_CLIENT_DOMAIN)
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    cr.clientDomain = clientDomain

    val challengeResponse = sep10Service.createChallenge(cr)

    assertEquals(challengeResponse.networkPassphrase, TESTNET.networkPassphrase)
    // TODO: This should be at most once but there is a concurrency bug in the test.
    verify(atLeast = 1, atMost = 2) {
      Sep10Challenge.newChallenge(
        any(),
        Network(TESTNET.networkPassphrase),
        TEST_ACCOUNT,
        TEST_HOME_DOMAIN,
        TEST_WEB_AUTH_DOMAIN,
        any(),
        clientDomain ?: "",
        any(),
        any(),
      )
    }
  }

  @Test
  fun `test validate challenge when client account is on Stellar network`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    val mockSigners =
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner())
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 1
      }

    every { ledgerClient.getAccount(any()) } returns accountResponse

    val response = sep10Service.validateChallenge(vr)
    val jwt = jwtService.decode(response.token, Sep10Jwt::class.java)
    assertEquals("${clientKeyPair.accountId}:$TEST_MEMO", jwt.sub)
  }

  @Test
  fun `test validate challenge claims the nonce with both a fixed retention floor and a max_time floor`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    val mockSigners =
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner())
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 1
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse

    sep10Service.validateChallenge(vr)

    // Sep10Service must pass both floors to NonceManager.claim, which picks whichever is later:
    // a fixed, generous window (long enough to outlast any in-flight validation of a concurrent
    // submission), and the challenge's own signed max_time + 1s (so a long sep10.auth_timeout
    // can't leave the challenge validly within its time bounds after the fixed window alone would
    // have let cleanup remove the claim). Neither floor alone is sufficient -- see
    // Sep10Service.SEP10_NONCE_CLAIM_MIN_RETENTION_SECONDS and NonceManager.claim's own doc.
    val txn: Transaction = Transaction.fromEnvelopeXdr(vr.transaction, TESTNET) as Transaction
    val maxTime: Long = txn.timeBounds.maxTime.toLong()
    verify(exactly = 1) {
      nonceManager.claim(any(), 3600, Instant.ofEpochSecond(maxTime).plusSeconds(1))
    }
  }

  @Test
  fun `test validate challenge rejects a replayed challenge`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    val mockSigners =
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner())
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 1
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse

    // First validation of this challenge succeeds and claims its nonce.
    every { nonceManager.claim(any(), any(), any()) } returns true
    sep10Service.validateChallenge(vr)

    // Replaying the exact same challenge transaction must be rejected, even though its signature
    // and time bounds are still otherwise valid.
    every { nonceManager.claim(any(), any(), any()) } returns false
    assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `test validate challenge rejects a replayed challenge when the account does not exist on the ledger`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    every { ledgerClient.getAccount(ofType(String::class)) } answers
      {
        throw AccountNotFoundException(clientKeyPair.accountId)
      }

    // First validation of this challenge succeeds (via the account-not-found branch) and
    // claims its nonce.
    every { nonceManager.claim(any(), any(), any()) } returns true
    sep10Service.validateChallenge(vr)

    // Replaying the exact same challenge transaction must be rejected -- this branch shares
    // generateWebAuthJwt (and therefore the nonce check) with the account-exists branch.
    every { nonceManager.claim(any(), any(), any()) } returns false
    assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `test validate challenge does not consume the nonce when validation fails for an unrelated reason`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    // First attempt fails for a reason unrelated to replay protection (a transient ledger
    // error). The nonce must not be touched at all for this attempt to fail.
    every { ledgerClient.getAccount(ofType(String::class)) } answers
      {
        throw LedgerException("rpc unavailable")
      }
    assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }
    verify(exactly = 0) { nonceManager.claim(any(), any(), any()) }

    // Retrying the exact same challenge once the transient failure clears must succeed --
    // proving the earlier failed attempt didn't burn the nonce.
    val mockSigners =
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner())
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 1
      }
    every { ledgerClient.getAccount(any()) } returns accountResponse

    assertDoesNotThrow { sep10Service.validateChallenge(vr) }
    verify(exactly = 1) { nonceManager.claim(any(), any(), any()) }
  }

  @Test
  fun `test validate challenge stamps client_name resolved by ClientFinder onto the jwt`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    val mockSigners =
      listOf(TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner())
    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 1
      }

    every { ledgerClient.getAccount(any()) } returns accountResponse
    every { clientFinder.getClientName(null, clientKeyPair.accountId) } returns "vibrant"

    val response = sep10Service.validateChallenge(vr)
    val jwt = jwtService.decode(response.token, Sep10Jwt::class.java)
    assertEquals("vibrant", jwt.clientName)
  }

  @Test
  fun `test validate challenge propagates ClientFinder authorization failure instead of falling back to null`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    every { ledgerClient.getAccount(ofType(String::class)) } answers
      {
        throw AccountNotFoundException(clientKeyPair.accountId)
      }
    every { clientFinder.getClientName(any(), any()) } throws
      SepNotAuthorizedException("Client not found")

    assertThrows<SepNotAuthorizedException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `test validate challenge does not consume the nonce when client name resolution fails`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    every { ledgerClient.getAccount(ofType(String::class)) } answers
      {
        throw AccountNotFoundException(clientKeyPair.accountId)
      }

    // First attempt fails during client name resolution -- part of client authorization, and
    // the last thing that can fail before the nonce is consumed. The nonce must not be touched.
    every { clientFinder.getClientName(any(), any()) } throws
      SepNotAuthorizedException("Client not found")
    assertThrows<SepNotAuthorizedException> { sep10Service.validateChallenge(vr) }
    verify(exactly = 0) { nonceManager.claim(any(), any(), any()) }

    // Retrying the exact same challenge once client name resolution succeeds must succeed --
    // proving the earlier failure didn't burn the nonce.
    every { clientFinder.getClientName(any(), any()) } returns null
    assertDoesNotThrow { sep10Service.validateChallenge(vr) }
    verify(exactly = 1) { nonceManager.claim(any(), any(), any()) }
  }

  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge with client domain`() {
    val mockSigners =
      listOf(
        TestSigner(clientKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner(),
        TestSigner(clientDomainKeyPair.accountId, "SIGNER_KEY_TYPE_ED25519", 1, "").toSigner(),
      )

    val accountResponse =
      mockk<LedgerClient.Account> {
        every { accountId } returns clientKeyPair.accountId
        every { sequenceNumber } returns 1
        every { signers } returns mockSigners
        every { thresholds.medium } returns 1
      }

    every { ledgerClient.getAccount(any()) } returns accountResponse

    val vr = ValidationRequest()
    vr.transaction = createTestChallenge(TEST_CLIENT_DOMAIN, TEST_HOME_DOMAIN, true)

    val validationResponse = sep10Service.validateChallenge(vr)

    val token = jwtService.decode(validationResponse.token, Sep10Jwt::class.java)
    assertEquals(token.clientDomain, TEST_CLIENT_DOMAIN)
    assertEquals(token.homeDomain, TEST_HOME_DOMAIN)

    // Test when the transaction was not signed by the client domain and the client account exists
    vr.transaction = createTestChallenge(TEST_CLIENT_DOMAIN, TEST_HOME_DOMAIN, false)
    assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }

    // Test when the transaction was not signed by the client domain and the client account not
    // exists
    every { ledgerClient.getAccount(any()) } answers
      {
        throw AccountNotFoundException(clientKeyPair.accountId)
      }
    vr.transaction = createTestChallenge(TEST_CLIENT_DOMAIN, TEST_HOME_DOMAIN, false)

    assertThrows<InvalidSep10ChallengeException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `test validate challenge when client account is not on network`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    every { ledgerClient.getAccount(ofType(String::class)) } answers
      {
        throw AccountNotFoundException(clientKeyPair.accountId)
      }

    sep10Service.validateChallenge(vr)
  }

  @Test
  fun `test validate challenge fails closed on ledger lookup error`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", TEST_HOME_DOMAIN, false)

    every { ledgerClient.getAccount(ofType(String::class)) } answers
      {
        throw LedgerException("rpc unavailable")
      }

    assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }
  }

  @Suppress("CAST_NEVER_SUCCEEDS")
  @Test
  fun `Test validate challenge with bad request`() {
    assertThrows<SepValidationException> { sep10Service.validateChallenge(null) }

    val vr = ValidationRequest()
    vr.transaction = null
    assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `Test validate challenge rejects oversized transaction`() {
    val vr = ValidationRequest()
    vr.transaction = "A".repeat(50_001)
    val ex = assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }
    assertEquals("transaction exceeds maximum allowed size", ex.message)
  }

  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `Test validate challenge with bad home domain failure`() {
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", "abc.badPattern.stellar.org", false)
    assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }
  }

  @Test
  fun `Test request to create challenge with bad home domain failure`() {
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    cr.homeDomain = "bad.homedomain.com"

    assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }
  }

  @Test
  fun `Test request to create challenge with a wildcard home domain spanning a path failure`() {
    every { sep10Config.homeDomains } returns listOf("*.stellar.org")
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain("evil.example/x.stellar.org")
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()

    val ex = assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }

    assertEquals("home_domain is not supported.", ex.message)
  }

  @Test
  fun `Test createChallenge rejects a wildcard home domain spanning a path under the wildcard fixture`() {
    every { sep10Config.homeDomains } returns listOf(TEST_HOME_DOMAIN_PATTERN)
    every { sep10Config.knownCustodialAccountList } returns listOf(TEST_ACCOUNT)

    listOf("evil.com/x.wildcard.stellar.org", "a.wildcard.stellar.org/evil").forEach { homeDomain ->
      val cr =
        ChallengeRequest.builder()
          .account(TEST_ACCOUNT)
          .memo(TEST_MEMO)
          .homeDomain(homeDomain)
          .clientDomain(null)
          .build()

      val ex = assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }

      assertEquals("home_domain is not supported.", ex.message)
    }
  }

  @Test
  fun `Test createChallenge accepts multi-label wildcard home domains under the wildcard fixture`() {
    every { sep10Config.homeDomains } returns listOf(TEST_HOME_DOMAIN_PATTERN)
    every { sep10Config.knownCustodialAccountList } returns listOf(TEST_ACCOUNT)

    listOf("abc.def.wildcard.stellar.org", "a.wildcard.stellar.org").forEach { homeDomain ->
      val cr =
        ChallengeRequest.builder()
          .account(TEST_ACCOUNT)
          .memo(TEST_MEMO)
          .homeDomain(homeDomain)
          .clientDomain(null)
          .build()

      val response = sep10Service.createChallenge(cr)

      val txn = Transaction.fromEnvelopeXdr(response.transaction, TESTNET) as Transaction
      val keyName = (txn.operations[0] as ManageDataOperation).name
      assertTrue(
        keyName.startsWith(homeDomain),
        "key name [$keyName] should start with $homeDomain"
      )
    }
  }

  @Test
  fun `Test createChallenge rejects an over-long wildcard home domain`() {
    every { sep10Config.homeDomains } returns listOf("*.sdp.stellar.org")
    every { sep10Config.knownCustodialAccountList } returns listOf(TEST_ACCOUNT)
    val longLabel = "a".repeat(64) + ".sdp.stellar.org"
    val longHost = listOf(63, 63, 63, 46).joinToString(".") { "a".repeat(it) } + ".sdp.stellar.org"
    assertEquals(254, longHost.length)

    listOf(longLabel, longHost).forEach { homeDomain ->
      val cr =
        ChallengeRequest.builder()
          .account(TEST_ACCOUNT)
          .memo(TEST_MEMO)
          .homeDomain(homeDomain)
          .clientDomain(null)
          .build()

      val ex = assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }

      assertEquals("home_domain is not supported.", ex.message)
    }
  }

  @Test
  fun `Test validateChallenge rejects a wildcard home domain spanning a path`() {
    every { sep10Config.homeDomains } returns listOf(TEST_HOME_DOMAIN_PATTERN)
    val vr = ValidationRequest()
    vr.transaction = createTestChallenge("", "evil.com/x.wildcard.stellar.org", false)

    val ex = assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }

    assertEquals(
      "The transaction's operation key name does not include one of the expected home domains.",
      ex.message
    )
    verify(exactly = 0) { jwtService.encode(any<Sep10Jwt>()) }
  }

  @Test
  fun `Test validateChallengeTransactionHomeDomain rejects a wildcard home domain spanning a path`() {
    every { sep10Config.homeDomains } returns listOf(TEST_HOME_DOMAIN_PATTERN)
    val challenge =
      mockk<Sep10Challenge.ChallengeTransaction> {
        every { matchedHomeDomain } returns "evil.com/x.wildcard.stellar.org"
      }

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.validateChallengeTransactionHomeDomain(challenge)
      }

    assertEquals("Invalid home_domain. evil.com/x.wildcard.stellar.org", ex.message)
  }

  @Test
  fun `Test validateChallengeTransactionHomeDomain accepts a multi-label wildcard home domain`() {
    every { sep10Config.homeDomains } returns listOf(TEST_HOME_DOMAIN_PATTERN)
    val challenge =
      mockk<Sep10Challenge.ChallengeTransaction> {
        every { matchedHomeDomain } returns "abc.def.wildcard.stellar.org"
      }

    assertEquals(
      "abc.def.wildcard.stellar.org",
      sep10Service.validateChallengeTransactionHomeDomain(challenge)
    )
  }

  @Test
  @LockAndMockStatic([NetUtil::class, ClientDomainHelper::class])
  fun `Test create challenge with wildcard matched home domain success`() {
    every { ClientDomainHelper.validateDomainNotPrivateNetwork(any()) } just Runs
    every { ClientDomainHelper.fetchSigningKeyFromClientDomain(any(), any()) } answers
      {
        callOriginal()
      }
    every { NetUtil.fetch(any()) } returns TEST_CLIENT_TOML
    every { NetUtil.fetch(any(), any(), any()) } returns TEST_CLIENT_TOML
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(null)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    cr.homeDomain = "abc.def.wildcard.stellar.org"

    sep10Service.createChallenge(cr)
  }

  @Test
  @LockAndMockStatic([NetUtil::class, Sep10Challenge::class, ClientDomainHelper::class])
  fun `Test create challenge request with empty memo`() {
    every { ClientDomainHelper.validateDomainNotPrivateNetwork(any()) } just Runs
    every { ClientDomainHelper.fetchSigningKeyFromClientDomain(any(), any()) } answers
      {
        callOriginal()
      }
    every { NetUtil.fetch(any()) } returns TEST_CLIENT_TOML
    every { NetUtil.fetch(any(), any(), any()) } returns TEST_CLIENT_TOML
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(null)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()

    sep10Service.createChallenge(cr)
  }

  @Test
  fun `test when account is custodial, but the client domain is specified, exception should be thrown`() {
    every { sep10Config.knownCustodialAccountList } returns listOf(TEST_ACCOUNT)
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(null)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }
  }

  @ParameterizedTest
  @MethodSource("homeDomains")
  fun `test client domain failures`(homeDomain: String?) {
    every { sep10Config.isClientAttributionRequired } returns true
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    cr.homeDomain = homeDomain
    cr.clientDomain = null

    assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }

    // Test client domain rejection
    cr.clientDomain = TEST_CLIENT_DOMAIN
    assertThrows<SepNotAuthorizedException> { sep10Service.createChallenge(cr) }
  }

  @Test
  @LockAndMockStatic([ClientDomainHelper::class])
  fun `test validateChallengeRequestClient rejects client_domain outside an explicit allow list without fetching it`() {
    every { sep10Config.isClientAttributionRequired } returns false
    every { sep10Config.clientAllowList } returns listOf("known-wallet")
    every { sep10Config.allowedClientDomains } returns listOf("known-wallet.example.com")

    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain("attacker.example.com")
        .build()

    assertThrows<SepNotAuthorizedException> { sep10Service.validateChallengeRequestClient(cr) }

    verify(exactly = 0) { ClientDomainHelper.fetchSigningKeyFromClientDomain(any(), any()) }
  }

  @Test
  fun `test validateChallengeRequestClient allows any client_domain when no explicit allow list is configured`() {
    every { sep10Config.isClientAttributionRequired } returns false
    every { sep10Config.clientAllowList } returns null
    every { sep10Config.allowedClientDomains } returns emptyList()

    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain("anything.example.com")
        .build()

    assertDoesNotThrow { sep10Service.validateChallengeRequestClient(cr) }
  }

  @Test
  fun `test validateChallengeRequestClient allows an unlisted client_domain when clients exist only for unrelated config`() {
    every { sep10Config.isClientAttributionRequired } returns false
    every { sep10Config.clientAllowList } returns null
    every { sep10Config.allowedClientDomains } returns listOf("wallet-server:8092")

    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain("localhost:8092")
        .build()

    assertDoesNotThrow { sep10Service.validateChallengeRequestClient(cr) }
  }

  @Test
  fun `test createChallenge() with bad account`() {
    every { sep10Config.isClientAttributionRequired } returns false
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    cr.account = "GXXX"

    assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }
  }

  @Test
  fun `test createChallenge() with missing account`() {
    every { sep10Config.isClientAttributionRequired } returns false
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    cr.account = null

    assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }
  }

  @Test
  fun `test validate challenge rejects a malformed transaction value`() {
    val vr = ValidationRequest()
    vr.transaction = "this-is-not-a-valid-base64-xdr-transaction"

    val ex = assertThrows<SepValidationException> { sep10Service.validateChallenge(vr) }
    assertEquals("Invalid challenge transaction.", ex.message)
  }

  @ParameterizedTest
  @ValueSource(
    strings = ["ABC", "12AB", "-1", Integer.MIN_VALUE.toString(), "184467440737095516150"]
  )
  fun `test createChallenge() with bad memo`(badMemo: String) {
    every { sep10Config.isClientAttributionRequired } returns false
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    cr.account = TEST_ACCOUNT
    cr.memo = badMemo

    assertThrows<SepValidationException> { sep10Service.createChallenge(cr) }
  }

  @Test
  @LockAndMockStatic([NetUtil::class])
  fun `Test fetch signing key`() {
    // Given
    sep10Service = spyk(sep10Service)
    every { sep10Service.fetchSigningKeyFromClientDomainBounded(any()) } returns
      clientKeyPair.accountId
    // When
    var cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(null)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()

    sep10Service.createChallenge(cr)

    // Then
    verify(exactly = 1) { sep10Service.fetchSigningKeyFromClientDomainBounded(TEST_CLIENT_DOMAIN) }
    // Given
    every { sep10Service.fetchSigningKeyFromClientDomainBounded(any()) } throws
      IOException("mock error")
    // When
    cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(null)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()

    val ioex = assertThrows<IOException> { sep10Service.createChallenge(cr) }
    // Then
    assertEquals(ioex.message, "mock error")
  }

  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test createChallengeResponse()`() {
    // Given
    sep10Service = spyk(sep10Service)
    // Given
    every { sep10Service.newChallenge(any(), any(), any()) } throws
      InvalidSep10ChallengeException("mock error")
    // When
    val sepex =
      assertThrows<SepException> {
        sep10Service.createChallengeResponse(
          ChallengeRequest.builder()
            .account(TEST_ACCOUNT)
            .memo(TEST_MEMO)
            .homeDomain(TEST_HOME_DOMAIN)
            .clientDomain(TEST_CLIENT_DOMAIN)
            .build(),
          MemoId(1234567890),
          null,
        )
      }
    // Then
    assertTrue(sepex.message!!.startsWith("Failed to create the sep-10 challenge"))
  }

  @Test
  fun `test createChallengeResponse() does not touch the NonceManager`() {
    // The challenge's transaction hash is claimed as a nonce only at validation time (see
    // generateWebAuthJwt), not pre-registered at creation -- creating a challenge is an
    // unauthenticated request and must not write to the nonce store.
    sep10Service.createChallengeResponse(
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(null)
        .build(),
      MemoId(1234567890),
      null,
    )

    verify { nonceManager wasNot Called }
  }

  @Test
  @LockAndMockStatic([NetUtil::class, ClientDomainHelper::class])
  fun `test getClientAccountId failure`() {
    every { ClientDomainHelper.validateDomainNotPrivateNetwork(any()) } just Runs
    every { ClientDomainHelper.fetchSigningKeyFromClientDomain(any(), any()) } answers
      {
        callOriginal()
      }
    every { NetUtil.fetch(any()) } returns
      "       NETWORK_PASSPHRASE=\"Public Global Stellar Network ; September 2015\"\n"

    assertThrows<SepException> {
      ClientDomainHelper.fetchSigningKeyFromClientDomain(TEST_CLIENT_DOMAIN, false)
    }

    every { NetUtil.fetch(any()) } answers { throw IOException("Cannot connect") }
    assertThrows<SepException> {
      ClientDomainHelper.fetchSigningKeyFromClientDomain(TEST_CLIENT_DOMAIN, false)
    }

    every { NetUtil.fetch(any()) } returns
      """
      NETWORK_PASSPHRASE="Public Global Stellar Network ; September 2015"
      HORIZON_URL="https://horizon.stellar.org"
      FEDERATION_SERVER="https://preview.lobstr.co/federation/"
      SIGNING_KEY="BADKEY"
      """
    assertThrows<SepException> {
      ClientDomainHelper.fetchSigningKeyFromClientDomain(TEST_CLIENT_DOMAIN, false)
    }
  }

  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test createChallenge signing error`() {
    every { sep10Config.isClientAttributionRequired } returns false
    every {
      Sep10Challenge.newChallenge(any(), any(), any(), any(), any(), any(), any(), any(), any())
    } answers { throw InvalidSep10ChallengeException("mock exception") }

    assertThrows<SepException> {
      sep10Service.createChallenge(
        ChallengeRequest.builder()
          .account(TEST_ACCOUNT)
          .memo(TEST_MEMO)
          .homeDomain(TEST_HOME_DOMAIN)
          .clientDomain(TEST_CLIENT_DOMAIN)
          .build()
      )
    }
  }

  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test createChallenge() ok`() {
    every { sep10Config.knownCustodialAccountList } returns listOf(TEST_ACCOUNT)
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(null)
        .build()

    assertDoesNotThrow { sep10Service.createChallenge(cr) }
    verify(exactly = 2) { sep10Config.knownCustodialAccountList }
  }

  // ----------------------
  // Signature header tests
  //

  private val clientDomain = "test-wallet.stellar.org"
  private val domainKp = SigningKeyPair(KeyPair.random())
  // Signing with a domain signer
  private val domainSigner =
    object : DefaultAuthHeaderSigner() {
      override suspend fun createToken(
        claims: Map<String, String>,
        clientDomain: String?,
        issuer: AccountKeyPair?,
      ): String {
        val timeExp = Instant.ofEpochSecond(Clock.System.now().plus(expiration).epochSeconds)
        val builder = createBuilder(timeExp, claims)

        builder.signWith(domainKp.toJava().private, Jwts.SIG.EdDSA)

        return builder.compact()
      }
    }
  private val custodialSigner = DefaultAuthHeaderSigner()
  private val custodialKp = SigningKeyPair(KeyPair.random())
  private val custodialMemo = "1234567"
  private val authEndpoint = "https://$TEST_WEB_AUTH_DOMAIN/auth"

  @Test
  fun `test valid signature header for custodial`() = runBlocking {
    val params = mapOf("account" to custodialKp.address, "memo" to custodialMemo)
    val token =
      createAuthSignToken(custodialKp, authEndpoint, params, authHeaderSigner = custodialSigner)

    val req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()

    sep10Service.validateAuthorizationToken(req, token, null)
    verify(exactly = 1) { clientFinder.getClientName(null, custodialKp.address) }
  }

  @Test
  fun `test valid signature header for noncustodial`() = runBlocking {
    val account = SigningKeyPair(KeyPair.random())
    val params = mapOf("account" to account.address, "client_domain" to clientDomain)
    val token = createAuthSignToken(account, authEndpoint, params, authHeaderSigner = domainSigner)

    val req = ChallengeRequest.builder().account(account.address).clientDomain(clientDomain).build()

    sep10Service.validateAuthorizationToken(req, token, domainKp.address)
    verify(exactly = 1) { clientFinder.getClientName(clientDomain, any()) }
  }

  // Signs the header JWT with `key`, optionally compressing the payload with zip:DEF.
  private fun headerSigner(key: SigningKeyPair, compress: Boolean) =
    object : DefaultAuthHeaderSigner() {
      override suspend fun createToken(
        claims: Map<String, String>,
        clientDomain: String?,
        issuer: AccountKeyPair?,
      ): String {
        val timeExp = Instant.ofEpochSecond(Clock.System.now().plus(expiration).epochSeconds)
        val builder = createBuilder(timeExp, claims)
        if (compress) builder.compressWith(Jwts.ZIP.DEF)
        builder.signWith(key.toJava().private, Jwts.SIG.EdDSA)
        return builder.compact()
      }
    }

  @Test
  fun `test custodial header JWT self-signed by the account key is refused when compressed`() =
    runBlocking {
      val params = mapOf("account" to custodialKp.address, "memo" to custodialMemo)
      val req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()

      // Control: the same claims uncompressed pass validation.
      val plain =
        createAuthSignToken(
          custodialKp,
          authEndpoint,
          params,
          authHeaderSigner = headerSigner(custodialKp, false),
        )
      sep10Service.validateAuthorizationToken(req, plain, null)

      val zipped =
        createAuthSignToken(
          custodialKp,
          authEndpoint,
          params,
          authHeaderSigner = headerSigner(custodialKp, true),
        )
      val ex =
        assertThrows<SepValidationException> {
          sep10Service.validateAuthorizationToken(req, zipped, null)
        }
      assertEquals("Invalid header signature", ex.message)
    }

  @Test
  fun `test noncustodial header JWT signed by the client_domain key is refused when compressed`() =
    runBlocking {
      val account = SigningKeyPair(KeyPair.random())
      val params = mapOf("account" to account.address, "client_domain" to clientDomain)
      val req =
        ChallengeRequest.builder().account(account.address).clientDomain(clientDomain).build()

      // Control: the same claims uncompressed pass validation.
      val plain =
        createAuthSignToken(
          account,
          authEndpoint,
          params,
          authHeaderSigner = headerSigner(domainKp, false),
        )
      sep10Service.validateAuthorizationToken(req, plain, domainKp.address)

      val zipped =
        createAuthSignToken(
          account,
          authEndpoint,
          params,
          authHeaderSigner = headerSigner(domainKp, true),
        )
      val ex =
        assertThrows<SepValidationException> {
          sep10Service.validateAuthorizationToken(req, zipped, domainKp.address)
        }
      assertEquals("Invalid header signature", ex.message)
    }

  @Test
  fun `test http works for testnet`() = runBlocking {
    val params = mapOf("account" to custodialKp.address, "memo" to custodialMemo)
    val token =
      createAuthSignToken(
        custodialKp,
        authEndpoint.replace("https", "http"),
        params,
        authHeaderSigner = custodialSigner,
      )

    val req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()

    sep10Service.validateAuthorizationToken(req, token, null)
    verify(exactly = 1) { clientFinder.getClientName(null, custodialKp.address) }

    // http is not allowed for pubnet
    every { stellarNetworkConfig.stellarNetworkPassphrase } returns PUBLIC.networkPassphrase

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.validateAuthorizationToken(req, token, null)
      }
    assertEquals("Invalid web_auth_endpoint in the signed header", ex.message)
  }

  @Test
  fun `test invalid signature header for custodial`() = runBlocking {
    val params = mapOf("account" to custodialKp.address, "memo" to custodialMemo)
    // Sign with domain singer instead
    val token =
      createAuthSignToken(custodialKp, authEndpoint, params, authHeaderSigner = domainSigner)

    val req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.validateAuthorizationToken(req, token, null)
      }
    assertEquals("Invalid header signature", ex.message)
  }

  @Test
  fun `test invalid signature header for noncustodial`() = runBlocking {
    val params = mapOf("account" to custodialKp.address, "client_domain" to clientDomain)
    val token =
      createAuthSignToken(
        SigningKeyPair(KeyPair.random()),
        authEndpoint,
        params,
        authHeaderSigner = domainSigner,
      )

    val req =
      ChallengeRequest.builder().account(custodialKp.address).clientDomain(clientDomain).build()

    // Use random key as a domain public key
    val ex =
      assertThrows<SepValidationException> {
        sep10Service.validateAuthorizationToken(req, token, KeyPair.random().accountId)
      }
    assertEquals("Invalid header signature", ex.message)
  }

  @Test
  fun `test invalid url`() = runBlocking {
    val params = mapOf("account" to custodialKp.address, "memo" to custodialMemo)
    val token =
      createAuthSignToken(
        custodialKp,
        "https://wrongdomain.com/auth",
        params,
        authHeaderSigner = custodialSigner,
      )

    val req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.validateAuthorizationToken(req, token, null)
      }
    assertEquals("Invalid web_auth_endpoint in the signed header", ex.message)
  }

  @Test
  fun `test params validation`() = runBlocking {
    var params = mutableMapOf<String, String>()
    var token =
      createAuthSignToken(custodialKp, authEndpoint, params, authHeaderSigner = custodialSigner)
    var req = ChallengeRequest.builder().account(custodialKp.address).build()
    assertThrows<SepValidationException> {
      sep10Service.validateAuthorizationToken(req, token, null)
    }

    params = mutableMapOf("account" to custodialKp.address)
    token =
      createAuthSignToken(custodialKp, authEndpoint, params, authHeaderSigner = custodialSigner)
    req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()
    assertThrows<SepValidationException> {
      sep10Service.validateAuthorizationToken(req, token, null)
    }

    params = mutableMapOf("account" to custodialKp.address, "memo" to custodialMemo + "0")
    token =
      createAuthSignToken(custodialKp, authEndpoint, params, authHeaderSigner = custodialSigner)
    req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()
    assertThrows<SepValidationException> {
      sep10Service.validateAuthorizationToken(req, token, null)
    }

    params = mutableMapOf("account" to custodialKp.address, "memo" to custodialMemo)
    token =
      createAuthSignToken(custodialKp, authEndpoint, params, authHeaderSigner = custodialSigner)
    req =
      ChallengeRequest.builder()
        .account(custodialKp.address)
        .memo(custodialMemo)
        .homeDomain("testdomain.com")
        .build()
    assertThrows<SepValidationException> {
      sep10Service.validateAuthorizationToken(req, token, null)
    }

    params =
      mutableMapOf(
        "account" to custodialKp.address,
        "memo" to custodialMemo,
        "home_domain" to "testdomain.com",
      )
    token = createAuthSignToken(custodialKp, authEndpoint, params, authHeaderSigner = domainSigner)
    req =
      ChallengeRequest.builder()
        .account(custodialKp.address)
        .memo(custodialMemo)
        .homeDomain("testdomain.com")
        .clientDomain(clientDomain)
        .build()
    assertThrows<SepValidationException> {
      sep10Service.validateAuthorizationToken(req, token, domainKp.address)
    }

    params =
      mutableMapOf(
        "account" to custodialKp.address,
        "memo" to custodialMemo,
        "home_domain" to "testdomain.com",
        "client_domain" to clientDomain,
      )
    token = createAuthSignToken(custodialKp, authEndpoint, params, authHeaderSigner = domainSigner)
    req =
      ChallengeRequest.builder()
        .account(custodialKp.address)
        .memo(custodialMemo)
        .homeDomain("testdomain.com")
        .clientDomain(clientDomain)
        .build()

    sep10Service.validateAuthorizationToken(req, token, domainKp.address)
    verify(exactly = 1) { clientFinder.getClientName(clientDomain, any()) }
  }

  @Test
  fun `test no authorization header`() {
    val req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()

    every { sep10Config.isRequireAuthHeader }.returns(false)
    sep10Service.validateAuthorizationToken(req, null, null)

    every { sep10Config.isRequireAuthHeader }.returns(true)
    assertThrows<SepMissingAuthHeaderException> {
      sep10Service.validateAuthorizationToken(req, null, null)
    }
  }

  @Test
  fun `test invalid header`() {
    val req = ChallengeRequest.builder().account(custodialKp.address).memo(custodialMemo).build()

    assertThrows<SepValidationException> {
      sep10Service.validateAuthorizationToken(req, "Bearer", null)
    }

    assertThrows<SepValidationException> {
      sep10Service.validateAuthorizationToken(req, "Bearer 1234", null)
    }
  }

  // ---- Signature-hint collisions (HackerOne #4261803 / ANCHOR-1615) ----

  private val sharedHint = byteArrayOf(0x17, 0x52, 0xee.toByte(), 0x3a)

  private val hintRefusal =
    "Invalid SEP 10 challenge. Too many signatures share a hint with the account's signers."

  /** Valid Ed25519 public keys, with no private key, whose last 4 bytes are [hint]. */
  private fun publicKeysSharingHint(count: Int, hint: ByteArray): List<KeyPair> {
    val random = java.util.Random(11)
    val message = ByteArray(32)
    val signature = ByteArray(64)
    val keys = mutableListOf<KeyPair>()
    while (keys.size < count) {
      val raw = ByteArray(32).also { random.nextBytes(it) }
      System.arraycopy(hint, 0, raw, 28, 4)
      val key = KeyPair.fromPublicKey(raw)
      try {
        // The SDK skips a signer that is not a valid curve point, so only valid points cost work.
        key.verify(message, signature)
      } catch (e: IllegalStateException) {
        continue
      }
      keys.add(key)
    }
    return keys
  }

  /**
   * The challenge for [clientKeyPair]'s account, signed by the server, with one extra signature per
   * entry of [hints]: a real signature of the challenge hash made by an unrelated key, carrying
   * that hint.
   */
  private fun challengeWithSignatureHints(hints: List<ByteArray>): String {
    val network = Network(TESTNET.networkPassphrase)
    val xdr = createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf())
    val txn = Transaction.fromEnvelopeXdr(xdr, network) as Transaction
    hints.forEach { hint ->
      txn.addSignature(
        org.stellar.sdk.xdr.DecoratedSignature(
          org.stellar.sdk.xdr.SignatureHint(hint),
          org.stellar.sdk.xdr.Signature(KeyPair.random().sign(txn.hash())),
        )
      )
    }
    return txn.toEnvelopeXdrBase64()
  }

  private fun signatureCount(xdr: String): Int =
    (Transaction.fromEnvelopeXdr(xdr, Network(TESTNET.networkPassphrase)) as Transaction)
      .signatures
      .size

  private fun randomHints(count: Int): List<ByteArray> {
    val random = java.util.Random(5)
    return List(count) { ByteArray(4).also { random.nextBytes(it) } }
  }

  private fun verifyThresholdCalls(exactly: Int) {
    verify(exactly = exactly) {
      Sep10Challenge.verifyChallengeTransactionThreshold(
        any<String>(),
        any<String>(),
        any<Network>(),
        any<String>(),
        any<String>(),
        any<Int>(),
        any<Set<Sep10Challenge.Signer>>(),
      )
    }
  }

  // HackerOne #4209933: the real helper, no static mock. The document is one table header of a
  // single 68,000-character segment followed by thousands of inline tables; it has no SIGNING_KEY.
  @Test
  fun `Test the client_domain fetch refuses the one-long-header document as missing within 2500 ms`() {
    ClientDomainTomlFixtures.withTomlServer(
      ClientDomainTomlFixtures.reportDocument().toByteArray()
    ) { host ->
      val tasksBefore = ClientDomainTomlFixtures.clientDomainCompletedTasks()
      val start = System.nanoTime()
      val ex =
        assertThrows<SepException> { sep10Service.fetchSigningKeyFromClientDomainBounded(host) }
      val ms = (System.nanoTime() - start) / 1_000_000
      assertEquals("SIGNING_KEY not present in 'client_domain' TOML", ex.message)
      assertTrue(ms < 2_500, "took ${ms}ms")
      assertTrue(
        ClientDomainTomlFixtures.awaitClientDomainTaskCompleted(tasksBefore),
        "the fetch did not run on the bounded client_domain pool",
      )
    }
  }

  // SEP10H-01, SEP10H-02
  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge refuses the reporter's 19 signatures sharing the hint of 20 signers before verifying`() {
    mockAccount(publicKeysSharingHint(20, sharedHint).map { signer(it, 1) }, 1)
    val xdr = challengeWithSignatureHints(List(19) { sharedHint })
    assertEquals(20, signatureCount(xdr)) // 19 crafted + the server's

    val ex = assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    assertEquals("$hintRefusal account_id=${clientKeyPair.accountId}", ex.message)
    verifyThresholdCalls(exactly = 0)
  }

  // SEP10H-03: pairs (3) == signatures (2) + 1
  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge passes a challenge with hint pairs equal to signatures plus one to the SDK`() {
    mockAccount(publicKeysSharingHint(3, sharedHint).map { signer(it, 1) }, 1)
    val xdr = challengeWithSignatureHints(List(1) { sharedHint })
    assertEquals(2, signatureCount(xdr))

    val ex = assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    verifyThresholdCalls(exactly = 1)
    assertTrue(!ex.message!!.contains("Too many signatures share a hint"), ex.message)
  }

  // SEP10H-04: pairs (4) == signatures (2) + 1 + 1
  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge refuses a challenge with hint pairs one over signatures plus one`() {
    mockAccount(publicKeysSharingHint(4, sharedHint).map { signer(it, 1) }, 1)
    val xdr = challengeWithSignatureHints(List(1) { sharedHint })
    assertEquals(2, signatureCount(xdr))

    val ex = assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    assertEquals("$hintRefusal account_id=${clientKeyPair.accountId}", ex.message)
    verifyThresholdCalls(exactly = 0)
  }

  // SEP10H-18: the reporter's variant with a few shared-hint signatures padded with random ones:
  // 2 x 20 = 40 pairs against 20 signatures, which the earlier bound (signatures + signers = 41)
  // let through
  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge refuses 2 shared-hint signatures padded with 17 random ones against 20 shared-hint signers`() {
    val signers =
      publicKeysSharingHint(20, sharedHint).map { signer(it, 1) } + signer(clientKeyPair, 1)
    mockAccount(signers, 1)
    val xdr = challengeWithSignatureHints(List(2) { sharedHint } + randomHints(17))
    assertEquals(20, signatureCount(xdr)) // 2 + 17 crafted + the server's

    val ex = assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    assertEquals("$hintRefusal account_id=${clientKeyPair.accountId}", ex.message)
    verifyThresholdCalls(exactly = 0)
  }

  // SEP10H-19: the most work left for the SDK, one shared-hint signature against 20 signers
  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge passes one shared-hint signature padded with random ones to the SDK`() {
    mockAccount(publicKeysSharingHint(20, sharedHint).map { signer(it, 1) }, 1)
    val xdr = challengeWithSignatureHints(List(1) { sharedHint } + randomHints(18))
    assertEquals(20, signatureCount(xdr)) // 1 + 18 crafted + the server's

    val ex = assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    verifyThresholdCalls(exactly = 1)
    assertTrue(!ex.message!!.contains("Too many signatures share a hint"), ex.message)
  }

  // SEP10H-05: the reporter's control, same size, random hints
  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge passes the same 19 signatures with random hints to the SDK`() {
    mockAccount(publicKeysSharingHint(20, sharedHint).map { signer(it, 1) }, 1)
    val xdr = challengeWithSignatureHints(randomHints(19))
    assertEquals(20, signatureCount(xdr))

    val ex = assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    verifyThresholdCalls(exactly = 1)
    assertTrue(!ex.message!!.contains("Too many signatures share a hint"), ex.message)
  }

  // SEP10H-08: weights 1, 2, 3, medium threshold 3, signed by the weight-1 and weight-2 signers
  @Test
  fun `test validate challenge succeeds with two of three weighted signers meeting the threshold`() {
    val w1 = KeyPair.random()
    val w2 = KeyPair.random()
    val w3 = KeyPair.random()
    mockAccount(listOf(signer(w1, 1), signer(w2, 2), signer(w3, 3)), 3)

    val token = validate(createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(w1, w2)))

    assertTrue(token.sub.startsWith(clientKeyPair.accountId))
  }

  // SEP10H-09: two signers share a hint, one of them signs
  @Test
  fun `test validate challenge succeeds when one of two signers that share a hint signs`() {
    val signing = KeyPair.random()
    val sameHint = publicKeysSharingHint(1, signing.publicKey.copyOfRange(28, 32)).single()
    mockAccount(listOf(signer(signing, 1), signer(sameHint, 1)), 1)

    val token = validate(createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(signing)))

    assertTrue(token.sub.startsWith(clientKeyPair.accountId))
  }

  // SEP10H-11: the account is not on the ledger, signed by the server and the account key
  @Test
  fun `test validate challenge succeeds for an account missing from the ledger signed by its own key`() {
    every { ledgerClient.getAccount(any()) } answers
      {
        throw AccountNotFoundException(clientKeyPair.accountId)
      }

    val token = validate(createTestChallengeSignedBy(TEST_HOME_DOMAIN, listOf(clientKeyPair)))

    assertTrue(token.sub.startsWith(clientKeyPair.accountId))
  }

  // SEP10H-14, SEP10H-15: signers the SDK never receives are not counted
  @ParameterizedTest
  @ValueSource(strings = ["ED25519_WEIGHT_0", "PRE_AUTH_TX_WEIGHT_1"])
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge does not count weight-0 or non-ED25519 signers`(shape: String) {
    val keys = publicKeysSharingHint(20, sharedHint)
    val testSigners =
      keys.map {
        if (shape == "ED25519_WEIGHT_0") signer(it, 0)
        else TestSigner(it.accountId, "SIGNER_KEY_TYPE_PRE_AUTH_TX", 1, "")
      }
    mockAccount(testSigners, 1)
    val xdr = challengeWithSignatureHints(List(19) { sharedHint })

    val ex = assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    verifyThresholdCalls(exactly = 1)
    assertTrue(!ex.message!!.contains("Too many signatures share a hint"), ex.message)
  }

  // SEP10H-17: the server signature only, 20 signers sharing a hint
  @Test
  @LockAndMockStatic([Sep10Challenge::class])
  fun `test validate challenge counts no pairs for a challenge without client signatures`() {
    mockAccount(publicKeysSharingHint(20, sharedHint).map { signer(it, 1) }, 1)
    val xdr = challengeWithSignatureHints(listOf())
    assertEquals(1, signatureCount(xdr))

    val ex = assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    verifyThresholdCalls(exactly = 1)
    assertTrue(!ex.message!!.contains("Too many signatures share a hint"), ex.message)
  }

  // SEP10H-16
  @Test
  @LockAndMockStatic([Log::class])
  fun `test validate challenge logs the counts of a refused challenge and no signature or key bytes`() {
    val keys = publicKeysSharingHint(20, sharedHint)
    mockAccount(keys.map { signer(it, 1) }, 1)
    val xdr = challengeWithSignatureHints(List(19) { sharedHint })
    val logged = mutableListOf<String>()
    every { Log.infoF(any(), *anyVararg()) } answers
      {
        val format = firstArg<String>()
        val values = args.drop(1).flatMap { if (it is Array<*>) it.toList() else listOf(it) }
        logged.add("$format | ${values.joinToString(" | ")}")
      }

    assertThrows<InvalidSep10ChallengeException> { validate(xdr) }

    val refusals =
      logged.filter { it.startsWith("Refusing challenge with colliding signature hints") }
    assertEquals(1, refusals.size, logged.toString())
    assertEquals(
      "Refusing challenge with colliding signature hints. account={}, signatures={}, signers={}, hint_pairs={} | " +
        "${Log.shorter(clientKeyPair.accountId)} | 20 | 20 | 380",
      refusals.single(),
    )
    val everything = logged.joinToString("\n")
    assertTrue(keys.none { everything.contains(it.accountId) }, "a signer key was logged")
    assertTrue(!everything.contains("1752ee3a", ignoreCase = true), "the hint was logged")
  }

  private fun accountOf(id: String, accountSigners: List<TestSigner>, medium: Int) =
    mockk<LedgerClient.Account> {
      every { accountId } returns id
      every { sequenceNumber } returns 1
      every { signers } returns accountSigners.map { it.toSigner() }
      every { thresholds.medium } returns medium
    }

  // SEP10H-13: the reporter's flood, with the wrapper's lock in place
  @Test
  fun `test legitimate logins stay fast while the crafted hint envelope is replayed without pause`() {
    val network = Network(TESTNET.networkPassphrase)
    val server = KeyPair.fromSecretSeed(TEST_SIGNING_SEED)
    val accounts = java.util.concurrent.ConcurrentHashMap<String, LedgerClient.Account>()
    accounts[clientKeyPair.accountId] =
      accountOf(
        clientKeyPair.accountId,
        publicKeysSharingHint(20, sharedHint).map { signer(it, 1) },
        1,
      )
    val users = List(60) { KeyPair.random() }
    users.forEach { accounts[it.accountId] = accountOf(it.accountId, listOf(signer(it, 1)), 1) }
    every { ledgerClient.getAccount(any()) } answers { accounts.getValue(firstArg()) }

    val crafted = challengeWithSignatureHints(List(19) { sharedHint })
    fun login(user: KeyPair): Sep10Jwt {
      val now = System.currentTimeMillis() / 1000L
      val txn =
        Sep10ChallengeWrapper.instance()
          .newChallenge(
            server,
            network,
            user.accountId,
            TEST_HOME_DOMAIN,
            TEST_WEB_AUTH_DOMAIN,
            TimeBounds(now, now + 900),
            "",
            "",
            null,
          )
      txn.sign(user)
      return validate(txn.toEnvelopeXdrBase64())
    }
    login(
      KeyPair.random().also {
        accounts[it.accountId] = accountOf(it.accountId, listOf(signer(it, 1)), 1)
      }
    ) // warm-up

    val stop = java.util.concurrent.atomic.AtomicBoolean(false)
    val attacks = java.util.concurrent.atomic.AtomicLong()
    val refused = java.util.concurrent.atomic.AtomicLong()
    val attackers =
      List(8) {
        Thread {
          while (!stop.get()) {
            attacks.incrementAndGet()
            try {
              sep10Service.validateChallenge(ValidationRequest().also { it.transaction = crafted })
            } catch (e: InvalidSep10ChallengeException) {
              if (e.message!!.startsWith(hintRefusal)) refused.incrementAndGet()
            }
          }
        }
      }
    attackers.forEach { it.start() }

    val latenciesMs = mutableListOf<Long>()
    val failures = mutableListOf<String>()
    val deadline = System.nanoTime() + 5_000_000_000L
    var next = 0
    while (System.nanoTime() < deadline && next < users.size) {
      val user = users[next++]
      val started = System.nanoTime()
      try {
        val token = login(user)
        if (!token.sub.startsWith(user.accountId)) failures.add("wrong subject ${token.sub}")
      } catch (e: Exception) {
        failures.add(e.toString())
      }
      latenciesMs.add((System.nanoTime() - started) / 1_000_000)
      Thread.sleep(100)
    }
    stop.set(true)
    attackers.forEach { it.join() }

    assertTrue(attacks.get() > 0, "the attackers did not run")
    assertEquals(
      attacks.get(),
      refused.get(),
      "every attacker call must be the pre-check's refusal"
    )
    assertTrue(latenciesMs.size >= 30, "only ${latenciesMs.size} logins ran in 5 s")
    assertEquals(listOf<String>(), failures)
    assertTrue(latenciesMs.max() < 500, "slowest login ${latenciesMs.max()} ms; all: $latenciesMs")
  }

  // HackerOne #4210811: a dotted key inside an inline table, `x={a.a.a...a={}}`, 100,009 bytes.
  @Test
  fun `Test the client_domain fetch refuses the inline-table document as missing within 2500 ms`() {
    ClientDomainTomlFixtures.withTomlServer(
      ClientDomainTomlFixtures.inlineTableDocument().toByteArray()
    ) { host ->
      val tasksBefore = ClientDomainTomlFixtures.clientDomainCompletedTasks()
      val start = System.nanoTime()
      val ex =
        assertThrows<SepException> { sep10Service.fetchSigningKeyFromClientDomainBounded(host) }
      val ms = (System.nanoTime() - start) / 1_000_000
      assertEquals("SIGNING_KEY not present in 'client_domain' TOML", ex.message)
      assertTrue(ms < 2_500, "took ${ms}ms")
      assertTrue(
        ClientDomainTomlFixtures.awaitClientDomainTaskCompleted(tasksBefore),
        "the fetch did not run on the bounded client_domain pool",
      )
    }
  }

  // ANCHOR-1643 (HackerOne #4289018): GET /auth parameters longer than any valid value are refused
  // before they are validated, logged or copied into an exception message.

  /** Sends every INFO line to the returned list, formatted as the real logger would write it. */
  private fun captureInfoLines(): MutableList<String> {
    val logger = mockk<Logger>(relaxed = true)
    every { Log.getLogger() } returns logger
    val lines = mutableListOf<String>()
    every { logger.isInfoEnabled } returns true
    every { logger.info(any<String>()) } answers { lines.add(firstArg()) }
    every { logger.info(any<String>(), *anyVararg<Any>()) } answers
      {
        @Suppress("UNCHECKED_CAST")
        lines.add(MessageFormatter.arrayFormat(firstArg(), args[1] as Array<Any?>).message)
      }
    return lines
  }

  private fun requestWith(param: String, value: String?): ChallengeRequest {
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(TEST_CLIENT_DOMAIN)
        .build()
    when (param) {
      "memo" -> cr.memo = value
      "home_domain" -> cr.homeDomain = value
      "client_domain" -> cr.clientDomain = value
      "account" -> cr.account = value
      else -> throw IllegalArgumentException(param)
    }
    return cr
  }

  // S10LOG-01, S10LOG-02, S10LOG-03, S10LOG-04, S10LOG-06
  @ParameterizedTest
  @CsvSource(
    "memo, 21",
    "memo, 100000",
    "home_domain, 301",
    "home_domain, 100000",
    "client_domain, 301",
    "client_domain, 100000",
    "account, 70",
    "account, 100000",
  )
  @LockAndMockStatic([Log::class])
  fun `test createChallenge refuses an over-long parameter before any validation`(
    param: String,
    length: Int,
  ) {
    val lines = captureInfoLines()
    // digits for memo, so the refusal cannot come from the memo format check
    val value = (if (param == "memo") "1" else "a").repeat(length)
    assertEquals(length, value.length)
    val service = spyk(sep10Service)

    val ex =
      assertThrows<SepValidationException> { service.createChallenge(requestWith(param, value)) }

    assertEquals("$param is too long.", ex.message)
    verify(exactly = 0) { service.preChallengeRequestValidation(any()) }
    verify(exactly = 0) { service.validateChallengeRequestFormat(any()) }
    assertTrue(lines.isNotEmpty())
    assertTrue(lines.any { it.contains(param) && it.contains("length=$length") })
    assertFalse(lines.any { it.contains(value.take(20)) })
  }

  // S10LOG-05 (L-025), edge case: the largest memo id is accepted
  @Test
  fun `test createChallenge accepts a 20-digit memo at the bound`() {
    val memo = "18446744073709551615"
    assertEquals(20, memo.length)
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(memo)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(null)
        .build()

    val response = sep10Service.createChallenge(cr)

    val txn = Transaction.fromEnvelopeXdr(response.transaction, TESTNET) as Transaction
    assertEquals(MemoId(BigInteger(memo)), txn.memo)
  }

  // S10LOG-05 (L-025): a home_domain of exactly 300 characters reaches the home domain check
  @Test
  fun `test createChallenge passes a 300-character home_domain to the home domain check`() {
    val homeDomain = "a".repeat(296) + ".org"
    assertEquals(300, homeDomain.length)

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.createChallenge(requestWith("home_domain", homeDomain))
      }

    assertNotEquals("home_domain is too long.", ex.message)
    assertTrue(ex.message!!.contains("is not supported."))
  }

  // S10LOG-05 (L-025): a client_domain of exactly 300 characters reaches the allow list check
  @Test
  fun `test createChallenge passes a 300-character client_domain to the allow list check`() {
    every { sep10Config.isClientAttributionRequired } returns true
    every { sep10Config.allowedClientDomains } returns listOf(TEST_CLIENT_DOMAIN)
    val clientDomain = "a".repeat(296) + ".org"
    assertEquals(300, clientDomain.length)

    val ex =
      assertThrows<SepNotAuthorizedException> {
        sep10Service.createChallenge(requestWith("client_domain", clientDomain))
      }

    assertEquals("unable to process", ex.message)
  }

  // S10LOG-05 (L-025): an account of exactly 69 characters reaches the account check
  @Test
  fun `test createChallenge passes a 69-character account to the account check`() {
    val account = "G".repeat(69)
    assertEquals(69, account.length)

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.createChallenge(requestWith("account", account))
      }

    assertEquals("Invalid account.", ex.message)
  }

  // S10LOG-05, edge cases: absent optional parameters are not refused by the bound
  @Test
  fun `test createChallenge accepts absent memo, home_domain and client_domain`() {
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(null)
        .homeDomain(null)
        .clientDomain(null)
        .build()

    val response = sep10Service.createChallenge(cr)

    val txn = Transaction.fromEnvelopeXdr(response.transaction, TESTNET) as Transaction
    val op = txn.operations[0] as ManageDataOperation
    assertEquals("$TEST_HOME_DOMAIN auth", op.name)
    assertEquals(TEST_ACCOUNT, op.sourceAccount)
    assertEquals(null, txn.memo.let { if (it is MemoNone) null else it })
  }

  // Edge case: an absent account is answered by the existing account check
  @Test
  fun `test createChallenge answers an absent account with the account check`() {
    val ex =
      assertThrows<SepValidationException> {
        sep10Service.createChallenge(requestWith("account", null))
      }

    assertEquals("Invalid account.", ex.message)
  }

  // S10LOG-07: a rejected memo is answered with a fixed text and logged by its length
  @ParameterizedTest
  @ValueSource(strings = ["ABC", "12AB", "-4289018", "-2147483648", "18446744073709551616"])
  @LockAndMockStatic([Log::class])
  fun `test createChallenge rejects a bad memo with a fixed text and logs its length`(
    badMemo: String
  ) {
    val lines = captureInfoLines()

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.createChallenge(requestWith("memo", badMemo))
      }

    assertEquals("Invalid memo format. Only MEMO_ID is supported", ex.message)
    assertTrue(lines.isNotEmpty())
    assertTrue(
      lines.any { it.contains("invalid memo format") && it.contains("length=${badMemo.length}") }
    )
    assertFalse(lines.any { it.contains(badMemo) })
  }

  // S10LOG-08: an unsupported home_domain is answered with a fixed text and logged by its length
  @Test
  @LockAndMockStatic([Log::class])
  fun `test createChallenge rejects an unsupported home_domain with a fixed text and logs its length`() {
    val lines = captureInfoLines()
    val homeDomain = "evil-4289018.example.com"

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.createChallenge(requestWith("home_domain", homeDomain))
      }

    assertEquals("home_domain is not supported.", ex.message)
    assertTrue(lines.isNotEmpty())
    assertTrue(
      lines.any { it.contains("Bad home_domain") && it.contains("length=${homeDomain.length}") }
    )
    assertFalse(lines.any { it.contains(homeDomain) })
  }

  // S10LOG-09: an invalid account keeps its text and is logged by its length
  @Test
  @LockAndMockStatic([Log::class])
  fun `test createChallenge logs the length of an invalid account`() {
    val lines = captureInfoLines()
    val account = "x4289018".repeat(7) + "abcd"
    assertEquals(60, account.length)

    val ex =
      assertThrows<SepValidationException> {
        sep10Service.createChallenge(requestWith("account", account))
      }

    assertEquals("Invalid account.", ex.message)
    assertTrue(lines.isNotEmpty())
    assertTrue(
      lines.any { it.contains("client wallet account is invalid") && it.contains("length=60") }
    )
    assertFalse(lines.any { it.contains(account) })
  }

  // S10LOG-10: a client_domain outside the allow list is logged by its length (attribution
  // required)
  @Test
  @LockAndMockStatic([Log::class])
  fun `test createChallenge logs the length of a client_domain outside the allow list when attribution is required`() {
    val lines = captureInfoLines()
    every { sep10Config.isClientAttributionRequired } returns true
    every { sep10Config.allowedClientDomains } returns listOf(TEST_CLIENT_DOMAIN)
    val clientDomain = "attacker-4289018.example.com"

    val ex =
      assertThrows<SepNotAuthorizedException> {
        sep10Service.createChallenge(requestWith("client_domain", clientDomain))
      }

    assertEquals("unable to process", ex.message)
    assertTrue(lines.isNotEmpty())
    assertTrue(
      lines.any {
        it.contains("not in the configured allow list") &&
          it.contains("length=${clientDomain.length}")
      }
    )
    assertFalse(lines.any { it.contains(clientDomain) })
  }

  // S10LOG-10: a client_domain outside an explicit allow list is logged by its length
  @Test
  @LockAndMockStatic([Log::class])
  fun `test createChallenge logs the length of a client_domain outside an explicit allow list`() {
    val lines = captureInfoLines()
    every { sep10Config.isClientAttributionRequired } returns false
    every { sep10Config.clientAllowList } returns listOf("known-wallet")
    every { sep10Config.allowedClientDomains } returns listOf("known-wallet.example.com")
    val clientDomain = "attacker-4289018.example.com"

    val ex =
      assertThrows<SepNotAuthorizedException> {
        sep10Service.createChallenge(requestWith("client_domain", clientDomain))
      }

    assertEquals("unable to process", ex.message)
    assertTrue(lines.isNotEmpty())
    assertTrue(
      lines.any {
        it.contains("not in the configured allow list") &&
          it.contains("length=${clientDomain.length}")
      }
    )
    assertFalse(lines.any { it.contains(clientDomain) })
  }

  // HackerOne #4290990 (CDLEN-10): the reported client_domain of 18,400 combining marks, with the
  // real ClientDomainHelper, is refused by its length bound before it is parsed or pooled.
  @Test
  fun `test createChallenge refuses an over-long client_domain before it is fetched`() {
    every { sep10Config.isClientAttributionRequired } returns false
    every { sep10Config.clientAllowList } returns null
    every { sep10Config.allowedClientDomains } returns emptyList()
    val overLongClientDomain =
      ("\u0301".repeat(9_200) + "\u0316".repeat(9_200)).also { assertEquals(18_400, it.length) }
    val cr =
      ChallengeRequest.builder()
        .account(TEST_ACCOUNT)
        .memo(TEST_MEMO)
        .homeDomain(TEST_HOME_DOMAIN)
        .clientDomain(overLongClientDomain)
        .build()

    val ex = assertThrows<SepException> { sep10Service.createChallenge(cr) }

    assertEquals("client_domain is too long.", ex.message)
  }
}

fun Sep10Service.validateAuthorizationToken(
  request: ChallengeRequest,
  authorization: String?,
  clientSigningKey: String?,
) {
  this.validateAuthorization(
    request,
    authorization?.run { "Bearer $authorization" },
    clientSigningKey,
  )
}

fun Sep10Service.createChallenge(request: ChallengeRequest): ChallengeResponse {
  return this.createChallenge(request, null)
}
