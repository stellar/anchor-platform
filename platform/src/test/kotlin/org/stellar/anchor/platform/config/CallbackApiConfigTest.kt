package org.stellar.anchor.platform.config

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.validation.BindException
import org.springframework.validation.Errors
import org.stellar.anchor.auth.AuthConfig
import org.stellar.anchor.auth.AuthType.JWT
import org.stellar.anchor.platform.utils.setupMock

class CallbackApiConfigTest {
  lateinit var config: CallbackApiConfig
  private lateinit var errors: Errors
  private lateinit var secretConfig: PropertySecretConfig

  @BeforeEach
  fun setUp() {
    secretConfig = mockk()
    config = CallbackApiConfig(secretConfig)
    errors = BindException(config, "config")
  }

  @Test
  fun `test base_url`() {
    config.baseUrl = "http://localhost:8080"
    config.validateBaseUrl(errors)
    assertEquals(0, errors.errorCount)

    config.baseUrl = "https://www.stellar.org"
    config.validateBaseUrl(errors)
    assertEquals(0, errors.errorCount)
  }

  @Test
  fun `test mal-formatted url`() {
    // mal-formatted base_url
    config.baseUrl = "http://localhost; 8080"
    config.validateBaseUrl(errors)
    assertEquals(1, errors.errorCount)
    assertEquals("mal-formatted-callback-api-base-url", errors.allErrors[0].code)
  }

  @Test
  fun `test empty url`() {
    // empty base_url
    config.baseUrl = ""
    config.validateBaseUrl(errors)
    assertEquals(2, errors.errorCount)
    assertEquals("empty-callback-api-base-url", errors.allErrors[0].code)
  }

  @Test
  fun `test JWT_TOKEN callback api secret`() {
    secretConfig.setupMock()
    config.setAuth(
      AuthConfig(
        JWT,
        null,
        AuthConfig.JwtConfig("30000", "Authorization"),
        AuthConfig.ApiKeyConfig("X-Api-Key")
      )
    )
    config.validateAuth(errors)
    assertEquals(0, errors.errorCount)
  }

  @ParameterizedTest
  @ValueSource(strings = [""])
  @NullSource
  fun `test empty secret`(secretValue: String?) {
    every { secretConfig.callbackAuthSecret } returns secretValue
    config.setAuth(
      AuthConfig(
        JWT,
        null,
        AuthConfig.JwtConfig("30000", "Authorization"),
        AuthConfig.ApiKeyConfig("X-Api-Key")
      )
    )
    config.validateAuth(errors)
    assertEquals(1, errors.errorCount)
    assertEquals("empty-secret-callback-api-secret", errors.allErrors[0].code)
  }

  @Test
  fun `validate JWT`() {
    every { secretConfig.callbackAuthSecret }.returns("tooshort")
    config.setAuth(
      AuthConfig(
        JWT,
        null,
        AuthConfig.JwtConfig("30000", "Authorization"),
        AuthConfig.ApiKeyConfig("X-Api-Key")
      )
    )
    config.validateAuth(errors)
    Assertions.assertTrue(errors.hasErrors())
    assertErrorCode(errors, "hmac-weak-secret")
  }

  // CBTLS-09: the opt-out is refused.
  @Test
  fun `check_certificate false is refused and names the truststore key`() {
    config.checkCertificate = false
    config.validateCertificateChecking(errors)

    assertEquals(1, errors.errorCount)
    assertEquals("callback-check-certificate-false", errors.allErrors[0].code)
    val message = errors.allErrors[0].defaultMessage!!
    Assertions.assertTrue(message.contains("callback_api.check_certificate"), message)
    Assertions.assertTrue(message.contains("callback_api.ssl_truststore_location"), message)
  }

  @Test
  fun `check_certificate true with no truststore is accepted`() {
    config.checkCertificate = true
    config.validateCertificateChecking(errors)
    assertEquals(0, errors.errorCount)

    config.sslTruststoreLocation = ""
    config.validateCertificateChecking(errors)
    assertEquals(0, errors.errorCount)
  }

  // CBTLS-12: a truststore that cannot be found is refused, a found one is accepted.
  @Test
  fun `a missing ssl_truststore_location is refused`() {
    config.checkCertificate = true
    config.sslTruststoreLocation = "/no/such/dir/callback-truststore.p12"
    config.validateCertificateChecking(errors)

    assertEquals(1, errors.errorCount)
    assertEquals("callback-ssl-truststore-location-not-found", errors.allErrors[0].code)
  }

  @Test
  fun `a found ssl_truststore_location is accepted`(
    @org.junit.jupiter.api.io.TempDir dir: java.io.File
  ) {
    val truststore =
      java.io.File(dir, "callback-truststore.p12").apply { writeBytes(byteArrayOf(1)) }
    config.checkCertificate = true
    config.sslTruststoreLocation = truststore.absolutePath
    config.validateCertificateChecking(errors)

    assertEquals(0, errors.errorCount)
  }

  @Test
  fun `validate runs the certificate checks`() {
    secretConfig.setupMock()
    config.baseUrl = "https://business.example"
    config.checkCertificate = false
    config.setAuth(AuthConfig(org.stellar.anchor.auth.AuthType.NONE, null, null, null))
    config.validate(config, errors)

    Assertions.assertTrue(errors.allErrors.any { it.code == "callback-check-certificate-false" })
  }
}
