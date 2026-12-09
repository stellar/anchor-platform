package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.auth.NonceManager
import org.stellar.anchor.client.ClientFinder
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.config.Sep10Config
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.anchor.ledger.LedgerClient
import org.stellar.anchor.platform.utils.TEST_SIGNING_SEED
import org.stellar.anchor.platform.utils.setupMock
import org.stellar.anchor.sep10.Sep10Service
import org.stellar.anchor.util.GsonUtils
import org.stellar.sdk.KeyPair
import org.stellar.sdk.Network
import org.stellar.sdk.Sep10Challenge
import org.stellar.sdk.TimeBounds
import org.stellar.sdk.Transaction
import org.stellar.sdk.xdr.DecoratedSignature
import org.stellar.sdk.xdr.Signature
import org.stellar.sdk.xdr.SignatureHint

/**
 * The HTTP answer of SEP-10 `POST /auth` for a challenge the service refuses because its signatures
 * and the account's signers collide on hints (HackerOne #4261803 / ANCHOR-1615). The controller is
 * set up standalone with the Gson converter the servers use (see `Sep45ControllerTest`), over a
 * real `Sep10Service`; a body is sent as a raw form and as raw JSON, never through the DTO.
 */
class Sep10ControllerHintRefusalTest {
  private val homeDomain = "anchor.example.com"
  private val network = Network.TESTNET
  private val server = KeyPair.fromSecretSeed(TEST_SIGNING_SEED)
  private val client = KeyPair.random()
  private val sharedHint = byteArrayOf(0x17, 0x52, 0xee.toByte(), 0x3a)
  private val hintRefusal =
    "Invalid SEP 10 challenge. Too many signatures share a hint with the account's signers. " +
      "account_id=${client.accountId}"

  private fun mvc(accountSigners: List<KeyPair>): MockMvc {
    val secretConfig = mockk<SecretConfig>(relaxed = true)
    secretConfig.setupMock {
      every { secretConfig.sep45JwtSecretKey } returns "jwt_secret_sep_45_secret_key_jwt_secret"
    }
    val networkConfig = mockk<StellarNetworkConfig>()
    every { networkConfig.stellarNetworkPassphrase } returns network.networkPassphrase
    val sep10Config = mockk<Sep10Config>(relaxed = true)
    every { sep10Config.webAuthDomain } returns homeDomain
    every { sep10Config.homeDomains } returns listOf(homeDomain)
    every { sep10Config.authTimeout } returns 900
    every { sep10Config.jwtTimeout } returns 900
    val ledgerClient = mockk<LedgerClient>()
    every { ledgerClient.getAccount(client.accountId) } returns
      mockk<LedgerClient.Account> {
        every { accountId } returns client.accountId
        every { sequenceNumber } returns 1
        every { signers } returns
          accountSigners.map { LedgerClient.Signer(it.accountId, "SIGNER_KEY_TYPE_ED25519", 1L) }
        every { thresholds.medium } returns 1
      }
    val nonceManager = mockk<NonceManager>()
    every { nonceManager.claim(any(), any(), any()) } returns true
    val service =
      Sep10Service(
        networkConfig,
        secretConfig,
        sep10Config,
        ledgerClient,
        JwtService(secretConfig),
        mockk<ClientFinder>(relaxed = true),
        nonceManager,
      )
    return MockMvcBuilders.standaloneSetup(Sep10Controller(service))
      .setMessageConverters(GsonHttpMessageConverter(GsonUtils.getInstance()))
      .build()
  }

  /** Valid Ed25519 public keys, with no private key, whose last 4 bytes are [hint]. */
  private fun publicKeysSharingHint(count: Int): List<KeyPair> {
    val random = java.util.Random(11)
    val keys = mutableListOf<KeyPair>()
    while (keys.size < count) {
      val raw = ByteArray(32).also { random.nextBytes(it) }
      System.arraycopy(sharedHint, 0, raw, 28, 4)
      val key = KeyPair.fromPublicKey(raw)
      try {
        key.verify(ByteArray(32), ByteArray(64)) // the SDK skips signers that are not curve points
      } catch (e: IllegalStateException) {
        continue
      }
      keys.add(key)
    }
    return keys
  }

  private fun challenge(extraSignatureHints: List<ByteArray>, signWith: List<KeyPair>): String {
    val now = System.currentTimeMillis() / 1000L
    val txn =
      Sep10Challenge.newChallenge(
        server,
        network,
        client.accountId,
        homeDomain,
        homeDomain,
        TimeBounds(now, now + 900),
      )
    signWith.forEach { txn.sign(it) }
    extraSignatureHints.forEach { hint ->
      txn.addSignature(
        DecoratedSignature(SignatureHint(hint), Signature(KeyPair.random().sign(txn.hash())))
      )
    }
    return txn.toEnvelopeXdrBase64()
  }

  private fun crafted() = challenge(List(19) { sharedHint }, listOf())

  private fun signatureCount(xdr: String) =
    (Transaction.fromEnvelopeXdr(xdr, network) as Transaction).signatures.size

  // SEP10H-06
  @Test
  fun `test POST auth form with the crafted envelope answers 400 with the refusal and no token`() {
    val xdr = crafted()
    assertEquals(20, signatureCount(xdr)) // 19 crafted + the server's

    mvc(publicKeysSharingHint(20))
      .perform(
        post("/auth")
          .contentType(MediaType.APPLICATION_FORM_URLENCODED)
          .accept(MediaType.APPLICATION_JSON)
          .param("transaction", xdr)
      )
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.error").value(hintRefusal))
      .andExpect(jsonPath("$.token").doesNotExist())
  }

  // SEP10H-06
  @Test
  fun `test POST auth JSON with the crafted envelope answers 400 with the refusal and no token`() {
    val xdr = crafted()
    assertEquals(20, signatureCount(xdr))

    mvc(publicKeysSharingHint(20))
      .perform(
        post("/auth")
          .contentType(MediaType.APPLICATION_JSON)
          .accept(MediaType.APPLICATION_JSON)
          .content("""{"transaction":"$xdr"}""")
      )
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.error").value(hintRefusal))
      .andExpect(jsonPath("$.token").doesNotExist())
  }

  // SEP10H-06 control: the same stack answers 200 with a token for an ordinary login, so the 400
  // above is the refusal and not a broken setup
  @Test
  fun `test POST auth form with an ordinary single-signer login answers 200 with a token`() {
    val xdr = challenge(listOf(), listOf(client))
    assertEquals(2, signatureCount(xdr)) // the server's and the client's

    mvc(listOf(client))
      .perform(
        post("/auth")
          .contentType(MediaType.APPLICATION_FORM_URLENCODED)
          .accept(MediaType.APPLICATION_JSON)
          .param("transaction", xdr)
      )
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.token").isNotEmpty)
  }
}
