package org.stellar.anchor.platform.component.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.unmockkStatic
import java.io.File
import java.security.KeyStore
import java.util.Calendar
import javax.net.ssl.SSLException
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.stellar.anchor.TestAccounts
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
import org.stellar.anchor.platform.config.PropertySecretConfig
import org.stellar.anchor.util.GsonUtils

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

  private fun privateCaTruststore(): File {
    val store = KeyStore.getInstance("PKCS12")
    store.load(null, null)
    store.setCertificateEntry("private-test-ca", privateCa.certificate)
    val file = File(tempDir, "truststore.p12")
    file.outputStream().use { store.store(it, "changeit".toCharArray()) }
    return file
  }

  private fun trustPrivateCaInJvmTrustStore() {
    val file = privateCaTruststore()
    System.setProperty("javax.net.ssl.trustStore", file.absolutePath)
    System.setProperty("javax.net.ssl.trustStorePassword", "changeit")
    System.setProperty("javax.net.ssl.trustStoreType", "PKCS12")
  }

  private fun client(
    checkCertificate: Boolean,
    baseUrl: String,
    truststoreLocation: String? = null,
    truststorePassword: String? = null,
  ): OkHttpClient {
    val secretConfig = mockk<PropertySecretConfig>()
    every { secretConfig.callbackApiSslTruststorePassword } returns truststorePassword
    return ApiClientBeans()
      .httpClient(
        CallbackApiConfig(secretConfig).apply {
          this.checkCertificate = checkCertificate
          this.baseUrl = baseUrl
          this.sslTruststoreLocation = truststoreLocation
        }
      )
  }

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
    truststoreLocation: String? = null,
    truststorePassword: String? = null,
  ) =
    RestCustomerIntegration(
      baseUrl,
      client(checkCertificate, baseUrl, truststoreLocation, truststorePassword),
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
        .buyAsset("stellar:USDC:${TestAccounts.USDC_ISSUER}")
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

  // CBTLS-10: check_certificate=false is refused by validation; if it ever reaches the bean, the
  // client still verifies.
  @Test
  fun `check_certificate false still refuses a self-signed certificate for another host`() {
    val baseUrl = httpsServer(selfSigned("other.example"))

    assertRefusedInHandshake {
      customerIntegration(baseUrl, checkCertificate = false).getCustomer(getCustomer)
    }
  }

  // CBTLS-11: callback_api.ssl_truststore_location trusts a private CA, for the right host only.
  @Test
  fun `configured truststore accepts a private CA certificate for the right host`() {
    val truststore = privateCaTruststore().absolutePath
    val baseUrl = httpsServer(issuedByPrivateCa("localhost"), privateCa)

    val response =
      customerIntegration(
          baseUrl,
          truststoreLocation = truststore,
          truststorePassword = "changeit",
        )
        .getCustomer(getCustomer)

    assertEquals("ACCEPTED", response.status)
    assertEquals(1, requestCount())
    assertEquals(apiKey, servers.single().takeRequest().getHeader("X-Api-Key"))
  }

  @Test
  fun `configured truststore refuses a private CA certificate for another host`() {
    val truststore = privateCaTruststore().absolutePath
    val baseUrl = httpsServer(issuedByPrivateCa("other.example"), privateCa)

    assertRefusedInHandshake {
      customerIntegration(
          baseUrl,
          truststoreLocation = truststore,
          truststorePassword = "changeit",
        )
        .getCustomer(getCustomer)
    }
  }

  @Test
  fun `configured truststore refuses a self-signed certificate it does not hold`() {
    val truststore = privateCaTruststore().absolutePath
    val baseUrl = httpsServer(selfSigned("localhost"))

    assertRefusedInHandshake {
      customerIntegration(
          baseUrl,
          truststoreLocation = truststore,
          truststorePassword = "changeit",
        )
        .getCustomer(getCustomer)
    }
  }
}
