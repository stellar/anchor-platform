package org.stellar.anchor.platform.controller.platform

import io.mockk.mockk
import io.mockk.verify
import io.sentry.Sentry
import io.sentry.SentryLevel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.exception.SepCustomerInfoNeededException
import org.stellar.anchor.api.exception.SepNotAuthorizedException
import org.stellar.anchor.api.exception.SepNotImplementedException
import org.stellar.anchor.api.exception.ServerErrorException
import org.stellar.anchor.platform.controller.AbstractControllerExceptionHandler
import org.stellar.anchor.platform.controller.sep.Sep10Controller
import org.stellar.anchor.platform.controller.sep.SepControllerExceptionHandler
import org.stellar.anchor.util.GsonUtils

/**
 * ANCHOR-1014: a client error is answered with its own 4xx status and, like a 501, creates no
 * Sentry event; 500 and 502 answers still create one. Requests go through Spring MVC's real
 * exception resolution, with the production controllers for the 405, 415 and 406 cases.
 */
@ExtendWith(LockAndMockTest::class)
class ClientErrorSentryTest {
  class Page {
    var limit: Int = 0
  }

  @RestController
  class FailingController {
    @GetMapping("/header") fun header(@RequestHeader("X-Required") value: String): String = value

    @PostMapping("/part") fun part(@RequestPart("file") file: MultipartFile): String = file.name

    @GetMapping("/binding") fun binding(@ModelAttribute page: Page): String = "${page.limit}"

    // The variable is not in the path: Spring declares this one a 500.
    @GetMapping("/variable") fun variable(@PathVariable("missing") value: String): String = value

    @GetMapping("/conflict")
    fun conflict(): String = throw ResponseStatusException(HttpStatus.CONFLICT, "already done")

    @GetMapping("/no-reason")
    fun noReason(): String = throw ResponseStatusException(HttpStatus.CONFLICT)

    @GetMapping("/unavailable")
    fun unavailable(): String = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)

    @GetMapping("/not-implemented")
    fun notImplemented(): String = throw SepNotImplementedException("not yet")

    @GetMapping("/forbidden") fun forbidden(): String = throw SepNotAuthorizedException("no token")

    @GetMapping("/customer-info")
    fun customerInfo(): String = throw SepCustomerInfoNeededException(listOf("first_name"))

    @GetMapping("/broken") fun broken(): String = throw IllegalStateException("internal failure")

    @GetMapping("/upstream") fun upstream(): String = throw ServerErrorException("upstream down")
  }

  private fun perform(
    controller: Any,
    advice: AbstractControllerExceptionHandler,
    request: MockHttpServletRequestBuilder,
  ): MockHttpServletResponse =
    MockMvcBuilders.standaloneSetup(controller)
      .setControllerAdvice(advice)
      .setMessageConverters(
        StringHttpMessageConverter(Charsets.UTF_8),
        GsonHttpMessageConverter(GsonUtils.getInstance()),
      )
      .build()
      .perform(request)
      .andReturn()
      .response

  private fun sep(request: MockHttpServletRequestBuilder) =
    perform(Sep10Controller(mockk()), SepControllerExceptionHandler(), request)

  private fun failing(request: MockHttpServletRequestBuilder) =
    perform(FailingController(), SepControllerExceptionHandler(), request)

  private fun assertError(status: Int, error: String, response: MockHttpServletResponse) {
    assertEquals(status, response.status)
    assertEquals(
      mapOf("error" to error),
      GsonUtils.getInstance().fromJson(response.contentAsString, Map::class.java),
    )
    assertTrue(response.contentType!!.startsWith(MediaType.APPLICATION_JSON_VALUE))
  }

  private fun assertSentryEvents(exceptions: Int) {
    verify(exactly = exceptions) { Sentry.captureException(any()) }
    verify(exactly = 0) { Sentry.captureMessage(any()) }
    verify(exactly = 0) { Sentry.captureMessage(any(), any<SentryLevel>()) }
    verify(exactly = 0) { Sentry.captureEvent(any()) }
  }

  // CLIERR-01, CLIERR-03
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `a wrong method on a SEP route answers 405 with Allow`() {
    val response = sep(delete("/auth"))

    assertError(405, "Method 'DELETE' is not supported.", response)
    assertEquals(
      setOf("GET", "POST"),
      response.getHeader("Allow")!!.split(",").map { it.trim() }.toSet(),
    )
    assertSentryEvents(0)
  }

  // CLIERR-01, CLIERR-03
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `a wrong method on a Platform route answers 405 with Allow`() {
    val response =
      perform(
        PlatformController(mockk(), mockk()),
        PlatformControllerExceptionHandler(),
        delete("/transactions/1"),
      )

    assertError(405, "Method 'DELETE' is not supported.", response)
    assertEquals("GET", response.getHeader("Allow"))
    assertSentryEvents(0)
  }

  // CLIERR-02, CLIERR-03
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `a Content-Type the route does not consume answers 415`() {
    val response = sep(post("/auth").contentType(MediaType.TEXT_XML).content("<a/>"))

    assertError(415, "Content-Type 'text/xml' is not supported.", response)
    assertEquals(
      setOf("application/json", "application/x-www-form-urlencoded"),
      response.getHeader("Accept")!!.split(",").map { it.trim() }.toSet(),
    )
    assertSentryEvents(0)
  }

  // CLIERR-02, CLIERR-03
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `an Accept the route does not produce answers 406 with a JSON body`() {
    val response = sep(get("/auth").param("account", "G").accept(MediaType.TEXT_HTML))

    assertError(406, "Acceptable representations: [application/json].", response)
    assertEquals("application/json", response.getHeader("Accept"))
    assertSentryEvents(0)
  }

  // CLIERR-02, CLIERR-03
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `a missing header, a missing part or a parameter that does not bind answers 400`() {
    assertError(400, "Required header 'X-Required' is not present.", failing(get("/header")))
    assertError(400, "Required part 'file' is not present.", failing(multipart("/part")))
    assertError(400, "Invalid request content.", failing(get("/binding").param("limit", "x")))
    assertSentryEvents(0)
  }

  // CLIERR-02, CLIERR-03
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `another declared status below 500 is kept`() {
    assertError(409, "already done", failing(get("/conflict")))
    assertError(409, "Conflict", failing(get("/no-reason")))
    assertSentryEvents(0)
  }

  // CLIERR-04
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `an operation that is not implemented answers 501 without a Sentry event`() {
    assertError(501, "not yet", failing(get("/not-implemented")))
    assertSentryEvents(0)
  }

  // CLIERR-03
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `the 403 answers create no Sentry event`() {
    assertError(403, "no token", failing(get("/forbidden")))
    val customerInfo = failing(get("/customer-info"))
    assertEquals(403, customerInfo.status)
    assertTrue(customerInfo.contentAsString.contains("first_name"))
    assertSentryEvents(0)
  }

  // CLIERR-05
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `an unexpected exception answers 500 and creates one Sentry event`() {
    assertError(500, "internal failure", failing(get("/broken")))
    assertSentryEvents(1)
  }

  // CLIERR-05
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `an invalid upstream answer is a 502 and creates one Sentry event`() {
    assertError(502, "upstream down", failing(get("/upstream")))
    assertSentryEvents(1)
  }

  // CLIERR-05
  @Test
  @LockAndMockStatic([Sentry::class])
  fun `a declared status of 500 or above answers 500 and creates one Sentry event each`() {
    assertEquals(500, failing(get("/variable")).status)
    assertSentryEvents(1)
    assertEquals(500, failing(get("/unavailable")).status)
    assertSentryEvents(2)
  }
}
