package org.stellar.anchor.platform

import org.stellar.anchor.asset.DefaultAssetService
import org.stellar.anchor.client.DefaultClientService
import org.stellar.sdk.KeyPair

/**
 * The accounts the end-to-end tests use on testnet. Each one comes from the configuration the
 * servers under test run with: the secrets in the environment or `.env`, `config/assets.yaml`,
 * `config/clients.yaml` and the test profile. No address is written in the tests.
 */
object TestnetAccounts {
  private val assets by lazy { DefaultAssetService.fromYamlResource("config/assets.yaml") }

  /** The wallet user. The account has the two extra signers below. */
  val CLIENT_WALLET: String by lazy { accountOf(TestSecrets.CLIENT_WALLET_SECRET) }
  val CLIENT_WALLET_EXTRA_SIGNER_1: String by lazy {
    accountOf(TestSecrets.CLIENT_WALLET_EXTRA_SIGNER_1_SECRET)
  }
  val CLIENT_WALLET_EXTRA_SIGNER_2: String by lazy {
    accountOf(TestSecrets.CLIENT_WALLET_EXTRA_SIGNER_2_SECRET)
  }

  /** The issuer of the first USDC asset in `assets.yaml`, which also issues JPYC. */
  val USDC_ISSUER: String by lazy { issuersOf("USDC").first() }

  /** Circle's testnet USDC: the other USDC asset in `assets.yaml`. */
  val CIRCLE_USDC_ISSUER: String by lazy { issuersOf("USDC").single { it != USDC_ISSUER } }
  val SRT_ISSUER: String by lazy { issuersOf("SRT").single() }

  /** The account that receives the withdrawals. */
  val DISTRIBUTION_ACCOUNT: String by lazy {
    assets.stellarAssets.first { it.code == "USDC" }.distributionAccount
  }

  /** The destination account of the custodial client in `clients.yaml`. */
  val CUSTODIAL_CLIENT_DESTINATION: String by lazy {
    DefaultClientService.fromYamlResourceFile("config/clients.yaml")
      .custodialClients
      .flatMap { it.destinationAccounts.orEmpty() }
      .single()
  }

  /** The account that receives the test payment. It has a trustline to Circle's USDC. */
  val PAYMENT_DESTINATION: String by lazy { TestConfig().get("test.payment.dest.account")!! }

  private fun issuersOf(code: String): List<String> =
    assets.stellarAssets.filter { it.code == code }.map { it.issuer }

  private fun accountOf(secret: String): String = KeyPair.fromSecretSeed(secret).accountId
}
