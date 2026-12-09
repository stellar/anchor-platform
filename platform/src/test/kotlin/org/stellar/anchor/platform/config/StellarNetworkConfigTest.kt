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

  private fun useRpc(url: String?) {
    config.type = RPC
    config.rpcUrl = url
    config.rpcAuth = RpcAuthConfig().apply { type = RpcAuthConfig.RpcAuthType.NONE }
  }

  private val insecureUrls =
    listOf(
      "http://horizon-testnet.stellar.org",
      "http://192.168.100.1:8000",
      "ftp://horizon.example",
      "file:///etc/passwd",
      "http://localhost@evil.example",
      "http://localhost.evil.example",
      "http://127.0.0.1.evil.example",
      "http://https.evil.example/",
    )

  private val secureUrls =
    listOf(
      "https://horizon-testnet.stellar.org",
      "HTTPS://Horizon.Stellar.Org",
      "http://localhost:8000",
      "http://LOCALHOST",
      "http://127.0.0.1:8000/path",
      "http://[::1]:8000",
    )

  @Test
  fun `test insecure horizon_url is rejected with horizon-url-insecure`() {
    insecureUrls.forEach { url ->
      errors = BindException(config, "config")
      config.horizonUrl = url
      config.validateConfig(config, errors)
      assertEquals(1, errors.errorCount, url)
      assertEquals("horizon-url-insecure", errors.allErrors[0].code, url)
      assertTrue(errors.fieldErrors.isEmpty(), "a field error would carry the rejected URL: $url")
    }
  }

  @Test
  fun `test https and loopback http horizon_url are accepted`() {
    secureUrls.forEach { url ->
      errors = BindException(config, "config")
      config.horizonUrl = url
      config.validateConfig(config, errors)
      assertFalse(errors.hasErrors(), url)
    }
  }

  @Test
  fun `test insecure rpc_url is rejected with rpc-url-insecure when type is RPC`() {
    insecureUrls.forEach { url ->
      errors = BindException(config, "config")
      useRpc(url)
      config.validateConfig(config, errors)
      assertEquals(1, errors.errorCount, url)
      assertEquals("rpc-url-insecure", errors.allErrors[0].code, url)
      assertTrue(errors.fieldErrors.isEmpty(), "a field error would carry the rejected URL: $url")
    }
  }

  @Test
  fun `test insecure rpc_url is rejected when type is HORIZON`() {
    insecureUrls.forEach { url ->
      errors = BindException(config, "config")
      config.type = HORIZON
      config.rpcUrl = url
      config.validateConfig(config, errors)
      assertEquals(1, errors.errorCount, url)
      assertEquals("rpc-url-insecure", errors.allErrors[0].code, url)
      assertTrue(errors.fieldErrors.isEmpty(), "a field error would carry the rejected URL: $url")
    }
  }

  @Test
  fun `test rpc_url that the HTTP client parses but java net URL rejects is still checked`() {
    // OkHttp sends this request; java.net.URL rejects the '|'. The rule must follow OkHttp.
    config.type = HORIZON
    config.rpcUrl = "http://rpc.example.test/rpc?k=a|b"
    config.validateConfig(config, errors)
    assertEquals(1, errors.errorCount)
    assertEquals("rpc-url-insecure", errors.allErrors[0].code)

    errors = BindException(config, "config")
    config.rpcUrl = "https://rpc.example.test/rpc?k=a|b"
    config.validateConfig(config, errors)
    assertFalse(errors.hasErrors())
  }

  @Test
  fun `test https url with an underscore host is accepted`() {
    config.horizonUrl = "https://stellar_horizon.internal"
    config.validateConfig(config, errors)
    assertFalse(errors.hasErrors())

    errors = BindException(config, "config")
    config.type = HORIZON
    config.rpcUrl = "https://stellar_rpc.internal/rpc"
    config.validateConfig(config, errors)
    assertFalse(errors.hasErrors())
  }

  @Test
  fun `test https and loopback http rpc_url are accepted`() {
    secureUrls.forEach { url ->
      errors = BindException(config, "config")
      useRpc(url)
      config.validateConfig(config, errors)
      assertFalse(errors.hasErrors(), url)
    }
  }

  @Test
  fun `test horizon_url is not checked when type is RPC`() {
    config.horizonUrl = "http://horizon-testnet.stellar.org"
    useRpc("https://soroban-testnet.stellar.org")
    config.validateConfig(config, errors)
    assertFalse(errors.hasErrors())
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = [""])
  fun `test empty rpc_url adds no error when type is HORIZON`(url: String?) {
    config.rpcUrl = url
    config.validateConfig(config, errors)
    assertFalse(errors.hasErrors())
  }

  @Test
  fun `test empty and malformed urls keep their existing error and no insecure error`() {
    config.horizonUrl = "abc"
    config.validateConfig(config, errors)
    assertEquals(1, errors.errorCount)
    assertErrorCode(errors, "horizon-url-invalid")

    errors = BindException(config, "config")
    config.horizonUrl = ""
    config.validateConfig(config, errors)
    assertEquals(1, errors.errorCount)
    assertErrorCode(errors, "horizon-url-empty")

    errors = BindException(config, "config")
    useRpc("stellar.org")
    config.validateConfig(config, errors)
    assertEquals(1, errors.errorCount)
    assertErrorCode(errors, "rpc-url-invalid")

    errors = BindException(config, "config")
    useRpc("")
    config.validateConfig(config, errors)
    assertEquals(1, errors.errorCount)
    assertErrorCode(errors, "rpc-url-empty")
  }

  @Test
  fun `test a scheme java net URL does not know is invalid, not insecure`() {
    config.horizonUrl = "ws://localhost:8000"
    config.validateConfig(config, errors)
    assertEquals(1, errors.errorCount)
    assertEquals("horizon-url-invalid", errors.getFieldError("horizonUrl")?.code)

    errors = BindException(config, "config")
    useRpc("ws://soroban-testnet.stellar.org")
    config.validateConfig(config, errors)
    assertEquals(1, errors.errorCount)
    assertEquals("rpc-url-invalid", errors.getFieldError("rpcUrl")?.code)
  }

  @Test
  fun `test insecure error names the key and https but never echoes the url`() {
    val secretUrl = "http://user:SECRET@host.example/path?key=abc123"

    config.horizonUrl = secretUrl
    config.validateConfig(config, errors)
    val horizonMessage = errors.globalError!!.defaultMessage!!
    assertTrue(horizonMessage.contains("stellar_network.horizon_url"), horizonMessage)
    assertTrue(horizonMessage.contains("https"), horizonMessage)
    assertNothingEchoesTheUrl(errors)

    errors = BindException(config, "config")
    useRpc(secretUrl)
    config.validateConfig(config, errors)
    val rpcMessage = errors.globalError!!.defaultMessage!!
    assertTrue(rpcMessage.contains("stellar_network.rpc_url"), rpcMessage)
    assertTrue(rpcMessage.contains("https"), rpcMessage)
    assertNothingEchoesTheUrl(errors)
  }

  /**
   * Spring Boot's startup report prints the rejected value of a field error, so the whole `Errors`
   * object is checked, not only the message: no field error, and no error text with the URL.
   */
  private fun assertNothingEchoesTheUrl(errors: Errors) {
    assertTrue(errors.fieldErrors.isEmpty(), "a field error carries the rejected URL")
    errors.allErrors.forEach { error ->
      listOf("SECRET", "abc123", "host.example", "user:").forEach { fragment ->
        assertFalse(error.toString().contains(fragment), "$fragment found in $error")
      }
    }
  }

  @Test
  fun `test validate records the insecure error so startup fails`() {
    config.horizonUrl = "http://horizon-testnet.stellar.org"
    config.rpcAuth = RpcAuthConfig().apply { type = RpcAuthConfig.RpcAuthType.NONE }
    config.validate(config, errors)
    assertTrue(errors.hasErrors())
    assertErrorCode(errors, "horizon-url-insecure")

    errors = BindException(config, "config")
    useRpc("http://soroban-testnet.stellar.org")
    config.validate(config, errors)
    assertTrue(errors.hasErrors())
    assertErrorCode(errors, "rpc-url-insecure")
  }
}
