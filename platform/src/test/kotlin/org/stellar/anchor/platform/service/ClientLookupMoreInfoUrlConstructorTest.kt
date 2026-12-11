package org.stellar.anchor.platform.service

import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.util.UriComponentsBuilder
import org.stellar.anchor.SepTransaction
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.auth.MoreInfoUrlJwt.Sep24MoreInfoUrlJwt
import org.stellar.anchor.auth.MoreInfoUrlJwt.Sep6MoreInfoUrlJwt
import org.stellar.anchor.client.ClientConfig
import org.stellar.anchor.client.ClientService
import org.stellar.anchor.client.NonCustodialClient
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.platform.config.MoreInfoUrlConfig
import org.stellar.anchor.platform.data.JdbcSep24Transaction
import org.stellar.anchor.platform.data.JdbcSep6Transaction
import org.stellar.anchor.platform.utils.setupMock

/**
 * ANCHOR-1669 (HackerOne #4294093), SEPLIST-11 and SEPLIST-14. A list request builds one
 * more_info_url per row; the client of a row is looked up once per request and client, not once per
 * row.
 */
@Execution(ExecutionMode.SAME_THREAD)
class ClientLookupMoreInfoUrlConstructorTest {
  companion object {
    private const val ACCOUNT = "GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO"
  }

  @MockK(relaxed = true) private lateinit var assetService: AssetService
  @MockK(relaxed = true) private lateinit var secretConfig: SecretConfig

  private lateinit var jwtService: JwtService
  private val clientService = mockk<ClientService>()
  private val config = MoreInfoUrlConfig("http://localhost:8080/more_info_url", 600, emptyList())

  private fun client(name: String): ClientConfig = NonCustodialClient.builder().name(name).build()

  /** The constructor under test, the transaction it builds a URL for and how it reads the token. */
  private inner class Case(
    val constructor: SimpleMoreInfoUrlConstructor,
    val txn: (domain: String?, account: String) -> SepTransaction,
    val clientNameOf: (url: String) -> String?,
  ) {
    fun construct(domain: String?, account: String = ACCOUNT) =
      constructor.construct(txn(domain, account), "en")
  }

  private fun tokenOf(url: String) =
    UriComponentsBuilder.fromUriString(url).build().queryParams["token"]!![0]

  private fun cases(): List<Case> =
    listOf(
      Case(
        Sep24MoreInfoUrlConstructor(assetService, clientService, config, jwtService),
        { domain, account ->
          JdbcSep24Transaction().apply {
            transactionId = "txn_24"
            webAuthAccount = account
            clientDomain = domain
          }
        },
        { url ->
          jwtService.decode(tokenOf(url), Sep24MoreInfoUrlJwt::class.java).claims["client_name"]
            as String?
        },
      ),
      Case(
        Sep6MoreInfoUrlConstructor(assetService, clientService, config, jwtService),
        { domain, account ->
          JdbcSep6Transaction().apply {
            transactionId = "txn_6"
            webAuthAccount = account
            clientDomain = domain
          }
        },
        { url ->
          jwtService.decode(tokenOf(url), Sep6MoreInfoUrlJwt::class.java).claims["client_name"]
            as String?
        },
      ),
    )

  private fun bindNewRequest() =
    RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    secretConfig.setupMock()
    jwtService = JwtService(secretConfig)
    RequestContextHolder.resetRequestAttributes()
  }

  @AfterEach
  fun tearDown() {
    RequestContextHolder.resetRequestAttributes()
  }

  @Test
  fun `within one request 100 rows of the same client ask the client service once`() {
    every { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) } returns
      client("lobstr")
    for (case in cases()) {
      bindNewRequest()
      val names = (1..100).map { case.clientNameOf(case.construct("lobstr.co")) }
      assertEquals(List(100) { "lobstr" }, names)
    }
    // once for each of the two constructors, which are two requests here
    verify(exactly = 2) { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) }
  }

  @Test
  fun `a null answer is reused too`() {
    every { clientService.getClientConfigByDomainAndAccount("unknown.com", ACCOUNT) } returns null
    for (case in cases()) {
      bindNewRequest()
      val names = (1..100).map { case.clientNameOf(case.construct("unknown.com")) }
      assertEquals(List<String?>(100) { null }, names)
    }
    verify(exactly = 2) { clientService.getClientConfigByDomainAndAccount("unknown.com", ACCOUNT) }
  }

  @Test
  fun `two different clients in one request ask the client service twice`() {
    every { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) } returns
      client("lobstr")
    every { clientService.getClientConfigByDomainAndAccount("circle.com", ACCOUNT) } returns
      client("circle")
    for (case in cases()) {
      bindNewRequest()
      val names =
        listOf("lobstr.co", "circle.com", "lobstr.co", "circle.com").map {
          case.clientNameOf(case.construct(it))
        }
      assertEquals(listOf("lobstr", "circle", "lobstr", "circle"), names)
    }
    verify(exactly = 2) { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) }
    verify(exactly = 2) { clientService.getClientConfigByDomainAndAccount("circle.com", ACCOUNT) }
  }

  @Test
  fun `without a current request every construction asks the client service`() {
    every { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) } returns
      client("lobstr")
    for (case in cases()) {
      repeat(3) { assertEquals("lobstr", case.clientNameOf(case.construct("lobstr.co"))) }
    }
    verify(exactly = 6) { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) }
  }

  @Test
  fun `a new request asks the client service again and sees the changed client`() {
    for (case in cases()) {
      every { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) } returns
        client("before")
      bindNewRequest()
      assertEquals("before", case.clientNameOf(case.construct("lobstr.co")))
      assertEquals("before", case.clientNameOf(case.construct("lobstr.co")))

      every { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) } returns
        client("after")
      assertEquals("before", case.clientNameOf(case.construct("lobstr.co")))
      bindNewRequest()
      assertEquals("after", case.clientNameOf(case.construct("lobstr.co")))
    }
  }

  @Test
  fun `two accounts of the same domain in one request each get their own client`() {
    val other = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    every { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) } returns
      client("first")
    every { clientService.getClientConfigByDomainAndAccount("lobstr.co", other) } returns
      client("second")
    for (case in cases()) {
      bindNewRequest()
      val names =
        listOf(ACCOUNT, other, ACCOUNT, other).map {
          case.clientNameOf(case.construct("lobstr.co", it))
        }
      assertEquals(listOf("first", "second", "first", "second"), names)
    }
    verify(exactly = 2) { clientService.getClientConfigByDomainAndAccount("lobstr.co", ACCOUNT) }
    verify(exactly = 2) { clientService.getClientConfigByDomainAndAccount("lobstr.co", other) }
  }
}
