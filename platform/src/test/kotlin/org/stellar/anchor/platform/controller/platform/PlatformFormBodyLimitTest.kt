package org.stellar.anchor.platform.controller.platform

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.web.servlet.filter.OrderedFormContentFilter
import org.springframework.core.Ordered
import org.springframework.http.MediaType
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.web.filter.FormContentFilter
import org.stellar.anchor.api.platform.PatchTransactionsResponse
import org.stellar.anchor.auth.AuthType
import org.stellar.anchor.platform.component.platform.PlatformServerBeans
import org.stellar.anchor.platform.config.PlatformApiConfig
import org.stellar.anchor.platform.config.PlatformServerConfig
import org.stellar.anchor.platform.config.PropertySecretConfig
import org.stellar.anchor.platform.service.TransactionService
import org.stellar.anchor.util.GsonUtils

/**
 * HackerOne #4250452 (ANCHOR-1602): Spring's [FormContentFilter] parses the whole body of a
 * form-encoded PUT/PATCH/DELETE, about 30 times its size in memory, before the Platform server's
 * token filter runs, and the 1 MiB general cap lets a body just under it through. The filters in
 * every chain below are the ones [PlatformServerBeans] registers, ordered by their registration
 * order, plus the real [FormContentFilter] at the order Spring Boot registers it.
 */
class PlatformFormBodyLimitTest {
  private val limit = 1024L
  private val generalCap = 1048576L
  private val form = "application/x-www-form-urlencoded"
  private val secret = "platform-auth-secret-for-the-test-chain"

  /** Counts the requests that got past every filter, and what the route would read. */
  private class StubRoute : HttpServlet() {
    val reached = AtomicInteger()
    var parameterCount = -1

    override fun service(req: HttpServletRequest, res: HttpServletResponse) {
      reached.incrementAndGet()
      parameterCount = req.parameterMap.size
      res.status = HttpServletResponse.SC_OK
    }
  }

  /** The real Spring form filter, counting how many requests it was asked to parse. */
  private class CountingFormFilter : FormContentFilter() {
    val runs = AtomicInteger()

    override fun doFilterInternal(
      request: HttpServletRequest,
      response: HttpServletResponse,
      filterChain: FilterChain,
    ) {
      runs.incrementAndGet()
      super.doFilterInternal(request, response, filterChain)
    }
  }

  /** A request with no Content-Length that records how many body bytes the container handed out. */
  private class ChunkedRequest(method: String, uri: String) : MockHttpServletRequest(method, uri) {
    val consumed = AtomicLong()

    override fun getContentLength() = -1

    override fun getContentLengthLong() = -1L

    override fun getInputStream(): ServletInputStream {
      val delegate = super.getInputStream()
      return object : ServletInputStream() {
        override fun read(): Int = delegate.read().also { if (it != -1) consumed.incrementAndGet() }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
          delegate.read(b, off, len).also { if (it > 0) consumed.addAndGet(it.toLong()) }

        override fun isFinished() = delegate.isFinished

        override fun isReady() = delegate.isReady

        override fun setReadListener(readListener: ReadListener?) =
          delegate.setReadListener(readListener)
      }
    }
  }

  private lateinit var route: StubRoute
  private lateinit var formFilter: CountingFormFilter

  @BeforeEach
  fun setup() {
    route = StubRoute()
    formFilter = CountingFormFilter()
  }

  private fun serverConfig(formLimit: Long) =
    PlatformServerConfig(mockk()).apply {
      maxFormBodySize = formLimit
      maxRequestBodySize = generalCap
      maxPatchRecords = 1000
    }

  private fun tokenFilter(type: AuthType): Filter {
    val secretConfig = mockk<PropertySecretConfig>()
    every { secretConfig.platformAuthSecret } returns secret
    val apiConfig = mockk<PlatformApiConfig>()
    every { apiConfig.auth.type } returns type
    every { apiConfig.auth.apiKey.httpHeader } returns "Authorization"
    every { apiConfig.auth.jwt.httpHeader } returns "Authorization"
    return PlatformServerBeans()
      .platformTokenFilter(PlatformServerConfig(secretConfig), apiConfig)
      .filter
  }

  /** The Platform server's filters in the order the servlet container runs them. */
  private fun filters(
    formLimit: Long = limit,
    auth: AuthType = AuthType.NONE,
    withFormLimit: Boolean = true,
    formLimitFirst: Boolean = true,
  ): List<Filter> {
    val config = serverConfig(formLimit)
    val beans = PlatformServerBeans()
    val formLimitRegistration = beans.formBodySizeLimitFilter(config)
    val bodyLimitRegistration = beans.requestBodySizeLimitFilter(config)
    val bodyFilter = bodyLimitRegistration.order to bodyLimitRegistration.filter as Filter
    val guard = formLimitRegistration.order to formLimitRegistration.filter as Filter
    val limits =
      when {
        !withFormLimit -> listOf(bodyFilter)
        formLimitFirst -> listOf(guard, bodyFilter)
        else -> listOf(bodyFilter, guard)
      }
    return (limits +
        listOf(OrderedFormContentFilter.DEFAULT_ORDER to (formFilter as Filter)) +
        listOf(Ordered.LOWEST_PRECEDENCE to tokenFilter(auth)))
      .sortedBy { it.first }
      .map { it.second }
  }

  private fun request(
    method: String,
    body: ByteArray,
    contentType: String? = form,
    uri: String = "/clients/x",
    chunked: Boolean = false,
  ): MockHttpServletRequest {
    val request = if (chunked) ChunkedRequest(method, uri) else MockHttpServletRequest(method, uri)
    request.setContent(body)
    if (contentType != null) request.contentType = contentType
    return request
  }

  private fun run(request: MockHttpServletRequest, chain: List<Filter>): MockHttpServletResponse {
    val response = MockHttpServletResponse()
    MockFilterChain(route, *chain.toTypedArray()).doFilter(request, response)
    return response
  }

  private fun assertRefusedWithError(response: MockHttpServletResponse) {
    assertEquals(413, response.status)
    assertTrue(response.contentType!!.startsWith("application/json"))
    assertEquals("{\"error\":\"The request body is too large.\"}", response.contentAsString)
    assertEquals(0, route.reached.get(), "the route must not be reached")
  }

  private fun assertRefused(response: MockHttpServletResponse) {
    assertRefusedWithError(response)
    assertEquals(0, formFilter.runs.get(), "the form must not be parsed")
  }

  private fun assertPassed(response: MockHttpServletResponse) {
    assertEquals(200, response.status)
    assertEquals(1, route.reached.get())
  }

  private fun bytes(size: Long, prefix: String = "a=") =
    (prefix + "b".repeat((size - prefix.length).toInt())).toByteArray()

  // PFORM-01
  @Test
  fun `PUT of a client with a form body above the limit is refused before the form is parsed`() {
    assertRefused(run(request("PUT", bytes(limit + 1), uri = "/clients/x"), filters()))
  }

  // PFORM-02
  @Test
  fun `PATCH of transactions with a form body above the limit is refused`() {
    assertRefused(run(request("PATCH", bytes(limit + 1), uri = "/transactions"), filters()))
  }

  // PFORM-03
  @Test
  fun `DELETE of a client with a form body above the limit is refused`() {
    assertRefused(run(request("DELETE", bytes(limit + 1), uri = "/clients/x"), filters()))
  }

  // PFORM-04
  @Test
  fun `a form body just under the general 1 MiB cap is refused by the default form limit`() {
    val body = bytes(1048000)
    assertTrue(body.size < generalCap)

    assertRefused(run(request("PUT", body), filters(formLimit = 16384)))
  }

  // PFORM-04 (the report's gap: without the form limit this body gets through the general cap)
  @Test
  fun `the same body is parsed when only the general cap is in place`() {
    val response = run(request("PUT", bytes(1048000)), filters(withFormLimit = false))

    assertPassed(response)
    assertEquals(1, formFilter.runs.get())
  }

  // PFORM-05
  @Test
  fun `a chunked PUT without Content-Length is cut off at the limit and refused`() {
    // Without Content-Length the form filter starts reading; the limit must cut it off.
    val body = bytes(limit * 256)
    val request = request("PUT", body, chunked = true) as ChunkedRequest

    assertRefusedWithError(run(request, filters()))
    assertTrue(
      request.consumed.get() < body.size / 4,
      "read ${request.consumed.get()} of ${body.size} bytes",
    )
  }

  // PFORM-06
  @Test
  fun `a body of about 150000 short names under the general cap is refused and never parsed`() {
    val body = (0 until 150000).joinToString("&").toByteArray()
    assertTrue(body.size < generalCap)

    assertRefused(run(request("PUT", body), filters(formLimit = 16384)))
  }

  // PFORM-06 (the multiplication this limit prevents: one entry per name in the parsed map)
  @Test
  fun `the same names become one parameter each when no form limit is in place`() {
    val body = (0 until 150000).joinToString("&").toByteArray()

    assertPassed(run(request("PUT", body), filters(formLimit = 16384, withFormLimit = false)))
    assertEquals(150000, route.parameterCount)
  }

  // PFORM-07
  @ParameterizedTest
  @EnumSource(AuthType::class, names = ["API_KEY", "JWT"])
  fun `an oversized form is refused with 413 whatever the credentials, with auth on`(
    auth: AuthType
  ) {
    assertRefused(run(request("PUT", bytes(limit + 1)), filters(auth = auth)))
  }

  // PFORM-07
  @ParameterizedTest
  @EnumSource(AuthType::class, names = ["API_KEY", "JWT"])
  fun `an oversized form with wrong credentials is refused with 413, not 403`(auth: AuthType) {
    val request = request("PUT", bytes(limit + 1)).apply { addHeader("Authorization", "wrong") }
    assertRefused(run(request, filters(auth = auth)))
  }

  // PFORM-07 (control: the token filter is in this chain and refuses a small form)
  @ParameterizedTest
  @EnumSource(AuthType::class, names = ["API_KEY", "JWT"])
  fun `a small form without credentials is refused by the token filter`(auth: AuthType) {
    val response = run(request("PUT", bytes(10)), filters(auth = auth))

    assertEquals(403, response.status)
    assertEquals(0, route.reached.get())
  }

  // PFORM-08
  @Test
  fun `a JSON PUT of a client above the form limit reaches the route`() {
    val response =
      run(
        request("PUT", bytes(limit * 4, "{\"a\":\""), contentType = "application/json"),
        filters()
      )

    assertPassed(response)
  }

  // PFORM-08
  @Test
  fun `a JSON PATCH of transactions above the form limit reaches the controller`() {
    val transactionService = mockk<TransactionService>()
    every { transactionService.patchTransactions(any()) } returns
      PatchTransactionsResponse(emptyList())
    val body =
      GsonUtils.getInstance()
        .toJson(
          mapOf(
            "records" to
              listOf(mapOf("transaction" to mapOf("id" to "id-1", "message" to "A".repeat(4096))))
          )
        )
    assertTrue(body.length > limit)

    MockMvcBuilders.standaloneSetup(PlatformController(transactionService, serverConfig(limit)))
      .addFilters<StandaloneMockMvcBuilder>(*filters().toTypedArray())
      .setControllerAdvice(PlatformControllerExceptionHandler())
      .setMessageConverters(GsonHttpMessageConverter(GsonUtils.getInstance()))
      .build()
      .perform(patch("/transactions").contentType(MediaType.APPLICATION_JSON).content(body))
      .andExpect(status().isOk)

    verify(exactly = 1) { transactionService.patchTransactions(any()) }
  }

  // PFORM-09
  @Test
  fun `a DELETE without a body, a GET and a JSON POST of an RPC call are not refused`() {
    assertPassed(run(request("DELETE", ByteArray(0), contentType = null), filters()))

    route = StubRoute()
    assertPassed(
      run(request("GET", ByteArray(0), contentType = null, uri = "/transactions/1"), filters())
    )

    route = StubRoute()
    assertPassed(
      run(
        request("POST", bytes(limit * 4), contentType = "application/json", uri = "/rpc"),
        filters()
      )
    )
  }

  // PFORM-10
  @Test
  fun `a form PUT of exactly the limit is passed through`() {
    assertPassed(run(request("PUT", bytes(limit)), filters()))
  }

  // PFORM-11
  @ParameterizedTest
  @ValueSource(strings = ["PATCH", "DELETE"])
  fun `a form PATCH or DELETE of exactly the limit is passed through`(method: String) {
    assertPassed(run(request(method, bytes(limit)), filters()))
  }

  // PFORM-12
  @ParameterizedTest
  @ValueSource(
    strings =
      [
        "application/x-www-form-urlencoded; charset=UTF-8",
        "APPLICATION/X-WWW-FORM-URLENCODED",
      ]
  )
  fun `an oversized form is refused whatever the spelling of the content type`(
    contentType: String
  ) {
    assertRefused(run(request("PUT", bytes(limit + 1), contentType = contentType), filters()))
  }

  // Edge case: both limits registered at the highest precedence, either order
  @ParameterizedTest
  @ValueSource(booleans = [true, false])
  fun `a form body above the general cap is refused whichever limit filter runs first`(
    formLimitFirst: Boolean
  ) {
    val body = bytes(generalCap + 1)

    assertRefused(run(request("PUT", body), filters(formLimitFirst = formLimitFirst)))
  }
}
