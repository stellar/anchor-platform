package org.stellar.anchor.platform.component.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.unmockkStatic
import java.io.File
import java.security.KeyStore
import java.util.Calendar
import javax.net.ssl.SSLException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.stellar.anchor.api.callback.GetCustomerRequest
import org.stellar.anchor.api.callback.GetRateRequest
import org.stellar.anchor.api.callback.PutCustomerRequest
import org.stellar.anchor.api.exception.ServerErrorException
import org.stellar.anchor.auth.ApiAuthJwt
import org.stellar.anchor.auth.AuthHelper
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.platform.callback.RestCustomerIntegration
import org.stellar.anchor.platform.callback.RestRateIntegration
import org.stellar.anchor.platform.config.CallbackApiConfig
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log

/**
 * The callback client against a business server reached over HTTPS (HackerOne #4325434, #3895672
 * and its duplicates). A refused call must fail during the handshake, so the server records no
 * request: no credential, no customer data, and no forged answer read by the platform.
 */
class ApiClientBeansCertificateTest {
  private val apiKey = "business-server-secret-123"
  private val forgedAnswer = """{"id":"cust-1","status":"ACCEPTED"}"""
  private val trustStoreProperties =
    listOf(
      "javax.net.ssl.trustStore",
      "javax.net.ssl.trustStorePassword",
      "javax.net.ssl.trustStoreType"
    )
  private val savedProperties = trustStoreProperties.associateWith { System.getProperty(it) }

  @TempDir lateinit var tempDir: File

  private val servers = mutableListOf<MockWebServer>()

  @BeforeEach
  fun setup() {
    // See SepTomcatFormLimitsTest: another test leaves Calendar mocked, which breaks the
    // certificate builders and the TLS handshake.
    unmockkStatic(Calendar::class)
  }

  @AfterEach
  fun teardown() {
    servers.forEach { it.shutdown() }
    unmockkAll()
    savedProperties.forEach { (key, value) ->
      if (value == null) System.clearProperty(key) else System.setProperty(key, value)
    }
  }

  private val privateCa by lazy {
    HeldCertificate.Builder().certificateAuthority(0).commonName("Private Test CA").build()
  }

  private fun selfSigned(host: String) =
    HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).build()

  private fun issuedByPrivateCa(host: String) =
    HeldCertificate.Builder()
      .commonName(host)
      .addSubjectAlternativeName(host)
      .signedBy(privateCa)
      .build()

  /** An HTTPS server on localhost that answers every request with a forged `ACCEPTED`. */
  private fun httpsServer(certificate: HeldCertificate, vararg chain: HeldCertificate): String {
    val server = MockWebServer()
    servers.add(server)
    val handshake =
      HandshakeCertificates.Builder()
        .heldCertificate(certificate, *chain.map { it.certificate }.toTypedArray())
        .build()
    server.useHttps(handshake.sslSocketFactory(), false)
    repeat(3) { server.enqueue(MockResponse().setResponseCode(200).setBody(forgedAnswer)) }
    server.start()
    return "https://localhost:${server.port}"
  }

  private fun requestCount(): Int = servers.single().requestCount

  private fun trustPrivateCaInJvmTrustStore() {
    val store = KeyStore.getInstance("PKCS12")
    store.load(null, null)
    store.setCertificateEntry("private-test-ca", privateCa.certificate)
    val file = File(tempDir, "truststore.p12")
    file.outputStream().use { store.store(it, "changeit".toCharArray()) }
    System.setProperty("javax.net.ssl.trustStore", file.absolutePath)
    System.setProperty("javax.net.ssl.trustStorePassword", "changeit")
    System.setProperty("javax.net.ssl.trustStoreType", "PKCS12")
  }

  private fun client(checkCertificate: Boolean, baseUrl: String) =
    ApiClientBeans()
      .httpClient(
        CallbackApiConfig(null).apply {
          this.checkCertificate = checkCertificate
          this.baseUrl = baseUrl
        }
      )

  private fun jwtAuthHelper(): AuthHelper =
    AuthHelper.forJwtToken(
      "Authorization",
      JwtService.builder().callbackAuthSecret("callback-secret-0123456789abcdef0123456789").build(),
      60_000,
      ApiAuthJwt.CallbackAuthJwt::class.java,
    )

  private fun customerIntegration(
    baseUrl: String,
    checkCertificate: Boolean = true,
    authHelper: AuthHelper = AuthHelper.forApiKey(apiKey),
  ) =
    RestCustomerIntegration(
      baseUrl,
      client(checkCertificate, baseUrl),
      authHelper,
      GsonUtils.getInstance(),
    )

  private val getCustomer = GetCustomerRequest.builder().id("cust-1").build()

  private fun assertRefusedInHandshake(call: () -> Unit) {
    val exception = assertThrows<ServerErrorException> { call() }
    assertEquals("service not available", exception.message)
    assertTrue(exception.cause is SSLException, "cause: ${exception.cause}")
    assertEquals(0, requestCount())
  }

  // CBTLS-02: the reporter's GET /customer with X-Api-Key (#4325434, #4028045).
  @Test
  fun `default refuses a self-signed certificate for another host on GET customer with an api key`() {
    val baseUrl = httpsServer(selfSigned("other.example"))

    assertRefusedInHandshake { customerIntegration(baseUrl).getCustomer(getCustomer) }
  }

  // CBTLS-02: the Bearer JWT of #3895672 and #4122462.
  @Test
  fun `default refuses a self-signed certificate for another host on GET customer with a jwt`() {
    val baseUrl = httpsServer(selfSigned("other.example"))

    assertRefusedInHandshake {
      customerIntegration(baseUrl, authHelper = jwtAuthHelper()).getCustomer(getCustomer)
    }
  }

  // CBTLS-03: PUT /customer carries the KYC body and IBAN (#4122462).
  @Test
  fun `default refuses a self-signed certificate for another host on PUT customer`() {
    val baseUrl = httpsServer(selfSigned("other.example"))
    val putCustomer =
      PutCustomerRequest.builder()
        .account("GABC")
        .firstName("Jane")
        .bankAccountNumber("DE89370400440532013000")
        .build()

    assertRefusedInHandshake { customerIntegration(baseUrl).putCustomer(putCustomer) }
  }

  // CBTLS-03: GET /rate decides the settlement amounts (#4028045).
  @Test
  fun `default refuses a self-signed certificate for another host on GET rate`() {
    val baseUrl = httpsServer(selfSigned("other.example"))
    val rateIntegration =
      RestRateIntegration(
        baseUrl,
        client(true, baseUrl),
        AuthHelper.forApiKey(apiKey),
        GsonUtils.getInstance(),
        mockk(relaxed = true),
      )
    val getRate =
      GetRateRequest.builder()
        .type(GetRateRequest.Type.INDICATIVE)
        .sellAsset("iso4217:USD")
        .buyAsset("stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP")
        .sellAmount("100")
        .build()

    assertRefusedInHandshake { rateIntegration.getRate(getRate) }
  }

  // CBTLS-04: a certificate from a trusted CA issued for another host (#4122462).
  @Test
  fun `default refuses a trusted private CA certificate issued for another host`() {
    trustPrivateCaInJvmTrustStore()
    val baseUrl = httpsServer(issuedByPrivateCa("other.example"), privateCa)

    assertRefusedInHandshake { customerIntegration(baseUrl).getCustomer(getCustomer) }
  }

  // CBTLS-04: the supported way to trust a private CA without turning verification off.
  @Test
  fun `default accepts a private CA certificate for the right host when the JVM truststore trusts the CA`() {
    trustPrivateCaInJvmTrustStore()
    val baseUrl = httpsServer(issuedByPrivateCa("localhost"), privateCa)

    val response = customerIntegration(baseUrl).getCustomer(getCustomer)

    assertEquals("ACCEPTED", response.status)
    assertEquals(1, requestCount())
    assertEquals(apiKey, servers.single().takeRequest().getHeader("X-Api-Key"))
  }

  // CBTLS-08: the explicit opt-out keeps its meaning.
  @Test
  fun `opt-out still trusts a self-signed certificate for another host`() {
    val baseUrl = httpsServer(selfSigned("other.example"))

    val response = customerIntegration(baseUrl, checkCertificate = false).getCustomer(getCustomer)

    assertEquals("ACCEPTED", response.status)
    assertEquals(1, requestCount())
  }

  private fun warningsWhileBuilding(checkCertificate: Boolean, baseUrl: String?): List<String> {
    mockkStatic(Log::class)
    val warnings = mutableListOf<String>()
    every { Log.warn(any<String>()) } answers
      {
        warnings.add(firstArg())
        Unit
      }
    ApiClientBeans()
      .httpClient(
        CallbackApiConfig(null).apply {
          this.checkCertificate = checkCertificate
          this.baseUrl = baseUrl
        }
      )
    return warnings
  }

  // CBTLS-06: an explicit opt-out with an https base URL logs one warning that names the key and
  // does not echo the URL (it can carry userinfo).
  @ParameterizedTest
  @CsvSource(
    "https://user:pass@business.example:8443/callback",
    "HTTPS://user:pass@business.example:8443/callback",
  )
  fun `opt-out with an https base url logs one warning without the url`(baseUrl: String) {
    val warnings = warningsWhileBuilding(false, baseUrl)

    assertEquals(1, warnings.size, warnings.toString())
    assertTrue(warnings[0].contains("callback_api.check_certificate"), warnings[0])
    assertTrue(warnings[0].contains("not verified"), warnings[0])
    assertFalse(warnings[0].contains("business.example"), warnings[0])
    assertFalse(warnings[0].contains("pass"), warnings[0])
  }

  // CBTLS-07: no warning for http, a missing URL, or verification on.
  @ParameterizedTest
  @CsvSource(
    "false,http://business.example:8081",
    "false,",
    "true,https://business.example:8443",
    "true,http://business.example:8081",
  )
  fun `no warning for http, a missing base url, or verification on`(
    checkCertificate: Boolean,
    baseUrl: String?,
  ) {
    assertEquals(emptyList<String>(), warningsWhileBuilding(checkCertificate, baseUrl))
  }
}
