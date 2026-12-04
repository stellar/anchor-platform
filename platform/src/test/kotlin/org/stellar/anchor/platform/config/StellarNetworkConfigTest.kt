package org.stellar.anchor.platform.config

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.validation.BindException
import org.springframework.validation.Errors
import org.stellar.anchor.config.RpcAuthConfig
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.anchor.config.StellarNetworkConfig.ProviderType.HORIZON
import org.stellar.anchor.config.StellarNetworkConfig.ProviderType.RPC

class StellarNetworkConfigTest {
  private lateinit var config: PropertyStellarNetworkConfig
  private lateinit var errors: Errors
  private val secretConfig: SecretConfig = mockk()

  @BeforeEach
  fun setUp() {
    config = PropertyStellarNetworkConfig(secretConfig)
    config.type = HORIZON
    config.network = "TESTNET"
    config.horizonUrl = "https://horizon-testnet.stellar.org"
    errors = BindException(config, "config")
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = [""])
  fun `test empty horizon_url`(url: String?) {
    config.horizonUrl = url
    config.validateConfig(config, errors)
    assertErrorCode(errors, "horizon-url-empty")
  }

  @Test
  fun `test empty header auth type`() {
    config.type = RPC
    config.rpcUrl = "https://soroban-testnet.stellar.org"
    config.rpcAuth =
      RpcAuthConfig().apply {
        type = RpcAuthConfig.RpcAuthType.HEADER
        headerConfig = RpcAuthConfig.HeaderConfig("")
      }
    every { secretConfig.rpcAuthSecret } returns "secret"

    config.validate(config, errors)
    assertErrorCode(errors, "rpc-auth-header-name-empty")
  }

  @ParameterizedTest
  @ValueSource(
    strings = ["https://horizon-testnet.stellar.org", "https://horizon-testnet.stellar.org:8080"]
  )
  fun `test valid horizon_url`(url: String) {
    config.horizonUrl = url
    config.validateConfig(config, errors)
    assertFalse(errors.hasErrors())
  }

  @ParameterizedTest
  @ValueSource(strings = ["https ://horizon-testnet.stellar. org", "stellar.org", "abc"])
  fun `test invalid horizon_url`(url: String) {
    config.horizonUrl = url
    config.validateConfig(config, errors)
    assertErrorCode(errors, "horizon-url-invalid")
  }

  @ParameterizedTest
  @ValueSource(strings = ["https ://soroban-testnet.stellar.org", "stellar.org", "abc"])
  fun `test invalid rpc_url`(url: String) {
    config.type = RPC
    config.rpcUrl = url
    config.validateConfig(config, errors)
    assertErrorCode(errors, "rpc-url-invalid")
  }

  @ParameterizedTest
  @ValueSource(strings = ["TESTNET", "testnet", "testNET", "PUBLIC", "public", "PUBlic"])
  fun `test valid stellar network configurations`(network: String) {
    config.network = network
    config.validateConfig(config, errors)
    assertFalse(errors.hasErrors())
  }

  @ParameterizedTest
  @ValueSource(strings = ["TESTNET1", "mainnet", ""])
  fun `test invalid stellar network configurations`(network: String) {
    config.network = network
    assertThrows<RuntimeException> { config.validateConfig(config, errors) }
  }

  // CFG-01
  @Test
  fun `max_response_bytes defaults to 16 MiB when it is not set`() {
    assertEquals(16_777_216L, config.maxResponseBytes)
  }

  // CFG-02
  @Test
  fun `max_response_bytes is bound from stellar_network_max_response_bytes`() {
    val source =
      MapConfigurationPropertySource(mapOf("stellar-network.max-response-bytes" to "1024"))
    Binder(source).bind("stellar-network", Bindable.ofInstance(config))
    assertEquals(1024L, config.maxResponseBytes)
  }

  // CFG-03
  @ParameterizedTest
  @ValueSource(longs = [0, -1, Long.MIN_VALUE])
  fun `a non-positive max_response_bytes is refused naming the key`(value: Long) {
    config.maxResponseBytes = value
    config.validateConfig(config, errors)
    assertErrorCode(errors, "max-response-bytes-invalid")
    assertTrue(
      errors.allErrors.any { it.defaultMessage!!.contains("stellar_network.max_response_bytes") }
    )
  }

  // CFG-03, boundary from above
  @Test
  fun `a max_response_bytes of one is accepted`() {
    config.maxResponseBytes = 1
    config.validateConfig(config, errors)
    assertFalse(errors.hasErrors())
  }

  // CFG-04
  @Test
  fun `an implementer that does not override the limit gets 16 MiB`() {
    val bare =
      object : StellarNetworkConfig {
        override fun getType() = HORIZON

        override fun getNetwork() = "TESTNET"

        override fun getStellarNetworkPassphrase() = ""

        override fun getHorizonUrl() = ""

        override fun getRpcUrl() = ""

        override fun getRpcAuth(): RpcAuthConfig? = null
      }
    assertEquals(16_777_216L, bare.maxResponseBytes)
  }

  @Test
  fun `test valid and empty secret config`() {
    config.type = RPC
    config.rpcUrl = "https://soroban-testnet.stellar.org"
    config.rpcAuth =
      RpcAuthConfig().apply {
        type = RpcAuthConfig.RpcAuthType.HEADER
        headerConfig = RpcAuthConfig.HeaderConfig("Authorization")
      }

    every { secretConfig.rpcAuthSecret } returns "secret"
    config.validate(config, errors)
    assertFalse(errors.hasErrors())

    errors = BindException(config, "config")
    every { secretConfig.rpcAuthSecret } returns ""
    config.validate(config, errors)
    assertErrorCode(errors, "rpc-auth-secret-empty")
  }
}
