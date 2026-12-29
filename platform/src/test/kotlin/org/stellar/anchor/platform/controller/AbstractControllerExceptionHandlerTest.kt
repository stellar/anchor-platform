package org.stellar.anchor.platform.controller

import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.sentry.Sentry
import io.sentry.protocol.SentryId
import jakarta.persistence.PersistenceException
import java.sql.SQLException
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.event.Level
import org.springframework.core.MethodParameter
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionSystemException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.multipart.MaxUploadSizeExceededException
import org.springframework.web.multipart.MultipartException
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.exception.BadRequestException
import org.stellar.anchor.api.exception.SepCustomerInfoNeededException
import org.stellar.anchor.api.exception.SepNotAuthorizedException
import org.stellar.anchor.api.exception.SepNotFoundException
import org.stellar.anchor.api.exception.SepNotImplementedException
import org.stellar.anchor.api.exception.SepRateLimitExceededException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.exception.ServerErrorException
import org.stellar.anchor.api.sep.SepExceptionResponse
import org.stellar.anchor.platform.controller.observer.ObserverControllerExceptionHandler
import org.stellar.anchor.platform.controller.platform.PlatformControllerExceptionHandler
import org.stellar.anchor.platform.controller.sep.CapturingLogger
import org.stellar.anchor.platform.controller.sep.SepControllerExceptionHandler
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log

/**
 * Covers the SEP-10 "GET /auth rejects requests with no 'account' parameter" gap: `account` is a
 * required `@RequestParam` on
 * [Sep10Controller][org.stellar.anchor.platform.controller.sep.Sep10Controller.createChallenge], so
 * a missing value never reaches that method -- Spring throws
 * [MissingServletRequestParameterException] first, which this handler is meant to turn into a clean
 * 400 instead of a generic error page.
 *
 * `handleMissingParams` and its `@ResponseStatus(BAD_REQUEST)` live entirely on
 * [AbstractControllerExceptionHandler], inherited unchanged by its three empty
 * `@RestControllerAdvice` subclasses ([SepControllerExceptionHandler],
 * `PlatformControllerExceptionHandler`, `ObserverControllerExceptionHandler`). This test targets
 * the abstract class directly (via one concrete subclass, since the behavior isn't SEP-specific) so
 * it protects all three, not just SEP-10's.
 *
 * This calls the advice method directly, which only proves the response body's message is correct
 * -- it does not go through real Spring MVC exception resolution, so it can't confirm the
 * `@ResponseStatus(BAD_REQUEST)` annotation actually produces an HTTP 400 for a live request. A
 * `@WebMvcTest` would prove that end-to-end, but this app boots multiple `@SpringBootApplication`
 * entry points (`SepServer`, `PlatformServer`, etc.) from shared `@ComponentScan` packages, and
 * `SepServer`'s scan pulls in `component.share` beans (e.g. `CallbackApiConfig`) that fail to bind
 * without a full application config -- there's no cheap way to slice-test just the web layer here.
 * Full end-to-end confirmation of the HTTP status instead comes from
 * `Sep10Tests.testAuthWithMissingAccountReturns400` in essential-tests' live-server integration
 * suite.
 */
class AbstractControllerExceptionHandlerTest {
  @Test
  fun `missing required request parameter returns a 400 with a clear message`() {
    val handler = SepControllerExceptionHandler()
    val ex = MissingServletRequestParameterException("account", "String")

    val response = handler.handleMissingParams(ex)

    assertEquals("The \"account\" parameter is missing.", response.error)
  }

  @Test
  fun `handler method is annotated to produce HTTP 400`() {
    val method =
      AbstractControllerExceptionHandler::class
        .java
        .getMethod("handleMissingParams", MissingServletRequestParameterException::class.java)

    val responseStatus = method.getAnnotation(ResponseStatus::class.java)

    assertEquals(HttpStatus.BAD_REQUEST, responseStatus.value)
  }

  @Test
  fun `rate limit exceeded returns the exception message`() {
    val handler = SepControllerExceptionHandler()
    val ex = SepRateLimitExceededException("too many requests")

    val response = handler.handleRateLimitExceeded(ex)

    assertEquals("too many requests", response.error)
  }

  @Test
  fun `rate limit handler method is annotated to produce HTTP 429`() {
    val method =
      AbstractControllerExceptionHandler::class
        .java
        .getMethod("handleRateLimitExceeded", SepRateLimitExceededException::class.java)

    val responseStatus = method.getAnnotation(ResponseStatus::class.java)

    assertEquals(HttpStatus.TOO_MANY_REQUESTS, responseStatus.value)
  }

  // The driver text of the #4113076 PoC: a 300-character field value overflowing VARCHAR(255).
  private val pocMessage =
    "could not execute statement [ERROR: value too long for type character varying(255)] " +
      "[insert into sep31_transaction (amount_expected,fields,required_info_updates) " +
      "values (?,?,?)]"

  private val fixedBody = "An internal error occurred."

  // One input per way the criteria name a persistence failure: each of the four types, and a
  // wrapper that only has one in its cause chain.
  private fun persistenceFailures(): List<Exception> =
    listOf(
      DataIntegrityViolationException(pocMessage),
      TransactionSystemException(pocMessage),
      PersistenceException(pocMessage),
      SQLException(pocMessage),
      RuntimeException("outer $pocMessage", SQLException(pocMessage)),
    )

  @Test
  fun `data access exception answers a fixed 500 body`() {
    val response =
      SepControllerExceptionHandler()
        .handleInternalError(DataIntegrityViolationException(pocMessage))

    assertEquals(fixedBody, response.error)
  }

  @Test
  fun `transaction exception answers a fixed 500 body`() {
    val handler = SepControllerExceptionHandler()

    assertEquals(
      fixedBody,
      handler.handleInternalError(TransactionSystemException(pocMessage)).error
    )
    assertEquals(
      fixedBody,
      handler.handleInternalError(CannotCreateTransactionException(pocMessage)).error
    )
  }

  @Test
  fun `persistence exception answers a fixed 500 body`() {
    val response =
      SepControllerExceptionHandler().handleInternalError(PersistenceException(pocMessage))

    assertEquals(fixedBody, response.error)
  }

  @Test
  fun `sql exception answers a fixed 500 body`() {
    val response = SepControllerExceptionHandler().handleInternalError(SQLException(pocMessage))

    assertEquals(fixedBody, response.error)
  }

  @Test
  fun `wrapped persistence exception answers a fixed 500 body`() {
    val wrapped =
      RuntimeException(
        "outer $pocMessage",
        IllegalStateException("middle $pocMessage", SQLException(pocMessage))
      )

    val response = SepControllerExceptionHandler().handleInternalError(wrapped)

    assertEquals(fixedBody, response.error)
  }

  @Test
  fun `sanitized body leaks nothing`() {
    val response =
      SepControllerExceptionHandler()
        .handleInternalError(DataIntegrityViolationException(pocMessage))

    for (leaked in
      listOf(
        pocMessage,
        "insert into",
        "sep31_transaction",
        "required_info_updates",
        "varchar(255)",
        "value too long",
        "character varying",
      )) {
      assertFalse(
        response.error.contains(leaked, ignoreCase = true),
        "the body must not contain \"$leaked\": ${response.error}"
      )
    }
  }

  @Test
  fun `sanitized exception is logged and captured`() {
    mockkStatic(Log::class)
    mockkStatic(Sentry::class)
    try {
      every { Log.errorEx(any<Throwable>()) } just Runs
      every { Sentry.captureException(any()) } returns SentryId.EMPTY_ID

      for (ex in persistenceFailures()) {
        SepControllerExceptionHandler().handleInternalError(ex)

        verify(exactly = 1) { Log.errorEx(ex) }
        verify(exactly = 1) { Sentry.captureException(ex) }
      }
    } finally {
      unmockkStatic(Sentry::class)
      unmockkStatic(Log::class)
    }
  }

  // S10LOG-26: Sentry gets the original exception when every message fits, otherwise a copy with
  // the class names, the start of each message and the original frames.
  private fun captured(ex: Throwable): Throwable {
    mockkStatic(Log::class)
    mockkStatic(Sentry::class)
    try {
      every { Log.errorEx(any<Throwable>()) } just Runs
      val sent = mutableListOf<Throwable>()
      every { Sentry.captureException(any()) } answers
        {
          sent.add(firstArg())
          SentryId.EMPTY_ID
        }
      SepControllerExceptionHandler().handleInternalError(ex as Exception)
      return sent.single()
    } finally {
      unmockkStatic(Sentry::class)
      unmockkStatic(Log::class)
    }
  }

  @Test
  fun `sentry gets the same exception when its messages fit`() {
    val ex = IllegalStateException("e".repeat(1000), IllegalArgumentException("short"))

    assertTrue(captured(ex) === ex)
  }

  @Test
  fun `sentry gets a bounded copy of an exception with an oversized message`() {
    val cause = IllegalArgumentException("y".repeat(100_000))
    val ex = IllegalStateException("x".repeat(100_000), cause)

    val sent = captured(ex)

    assertEquals("java.lang.IllegalStateException: " + "x".repeat(997) + "...", sent.message)
    assertEquals(ex.stackTrace.toList(), sent.stackTrace.toList())
    val sentCause = sent.cause!!
    assertEquals(
      "java.lang.IllegalArgumentException: " + "y".repeat(997) + "...",
      sentCause.message
    )
    assertEquals(cause.stackTrace.toList(), sentCause.stackTrace.toList())
    assertEquals(null, sentCause.cause)
  }

  @Test
  fun `sentry gets a copy for a message of 1001 characters and keeps a null message as the class`() {
    val ex = RuntimeException(null, IllegalStateException("a".repeat(1001)))

    val sent = captured(ex)

    assertEquals("java.lang.RuntimeException", sent.message)
    assertEquals(
      "java.lang.IllegalStateException: " + "a".repeat(997) + "...",
      sent.cause!!.message
    )
  }

  @Test
  fun `sentry copy of a circular chain ends`() {
    val a = IllegalStateException("x".repeat(5000))
    val b = IllegalArgumentException("b", a)
    a.initCause(b)

    val sent = assertTimeoutPreemptively<Throwable>(Duration.ofSeconds(5)) { captured(a) }

    assertEquals("java.lang.IllegalArgumentException: b", sent.cause!!.message)
    assertEquals(null, sent.cause!!.cause)
  }

  @Test
  fun `other exception keeps its message`() {
    val response =
      SepControllerExceptionHandler().handleInternalError(IllegalStateException("not a db failure"))

    assertEquals("not a db failure", response.error)
  }

  @Test
  fun `internal error handler is annotated to produce HTTP 500`() {
    val method =
      AbstractControllerExceptionHandler::class
        .java
        .getMethod("handleInternalError", Exception::class.java)

    assertEquals(
      HttpStatus.INTERNAL_SERVER_ERROR,
      method.getAnnotation(ResponseStatus::class.java).value
    )
  }

  @Test
  fun `all three advices sanitize persistence errors`() {
    val advices: List<AbstractControllerExceptionHandler> =
      listOf(
        SepControllerExceptionHandler(),
        PlatformControllerExceptionHandler(),
        ObserverControllerExceptionHandler(),
      )

    for (advice in advices) {
      for (ex in persistenceFailures()) {
        assertEquals(
          fixedBody,
          advice.handleInternalError(ex).error,
          "${advice.javaClass.simpleName} / ${ex.javaClass.simpleName}"
        )
      }
    }
  }

  @Test
  fun `persistence failures are routed to the internal error handler`() {
    // Spring picks the closest @ExceptionHandler for the thrown type. No other handler may claim a
    // persistence failure, or the fixed body would never be reached for it.
    val handlers =
      AbstractControllerExceptionHandler::class.java.declaredMethods.filter {
        it.isAnnotationPresent(ExceptionHandler::class.java)
      }

    for (ex in persistenceFailures()) {
      val claiming =
        handlers
          .filter { m ->
            m.getAnnotation(ExceptionHandler::class.java).value.any { it.java.isInstance(ex) }
          }
          .map { it.name }
      assertEquals(listOf("handleInternalError"), claiming, ex.javaClass.simpleName)
    }
  }

  @Test
  fun `cyclic cause chain answers without looping`() {
    val persistence = SQLException(pocMessage)
    val wrapper = RuntimeException("outer $pocMessage")
    persistence.initCause(wrapper)
    wrapper.initCause(persistence)

    val other1 = IllegalStateException("not a db failure")
    val other2 = IllegalArgumentException("also not a db failure")
    other1.initCause(other2)
    other2.initCause(other1)

    val handler = SepControllerExceptionHandler()

    assertTimeoutPreemptively(Duration.ofSeconds(5)) {
      assertEquals(fixedBody, handler.handleInternalError(wrapper).error)
      assertEquals("not a db failure", handler.handleInternalError(other1).error)
    }
  }

  // ---- HackerOne #4298512 / ANCHOR-1679: a multipart body that cannot be read ----

  // MPHDR-01, MPHDR-03 (answer)
  @Test
  fun `a multipart parse failure answers 400 with a fixed text that does not repeat the cause`() {
    val handler = SepControllerExceptionHandler()
    val cause = java.io.IOException("Header section has more than 512 bytes: zz-attacker-text")
    val failures =
      listOf(
        MultipartException("Failed to parse multipart servlet request", cause),
        MaxUploadSizeExceededException(10, cause),
      )
    for (ex in failures) {
      val error = handler.handleMultipartError(ex).error
      assertEquals("The multipart request could not be read.", error)
      assertFalse(error.contains("zz-attacker-text"))
    }
    val method =
      AbstractControllerExceptionHandler::class.java.declaredMethods.single {
        it.name == "handleMultipartError"
      }
    assertEquals(HttpStatus.BAD_REQUEST, method.getAnnotation(ResponseStatus::class.java).value)
    assertEquals(
      listOf(MultipartException::class.java),
      method.getAnnotation(ExceptionHandler::class.java).value.map { it.java }
    )
  }

  @Test
  fun `specific handlers are unchanged`() {
    // Typed as the abstract class: `handleNotFound` is package-private there.
    val handler: AbstractControllerExceptionHandler = SepControllerExceptionHandler()

    assertEquals("bad input", handler.handleBadRequest(BadRequestException("bad input")).error)
    assertEquals("no token", handler.handleAuthError(SepNotAuthorizedException("no token")).error)
    assertEquals("missing", handler.handleNotFound(SepNotFoundException("missing")).error)
    assertEquals(
      "not yet",
      handler.handleNotImplementedError(SepNotImplementedException("not yet")).error
    )
    assertEquals(
      "upstream down",
      handler.handleServerErrorException(ServerErrorException("upstream down")).error
    )
    assertEquals(
      listOf("first_name"),
      handler.handle(SepCustomerInfoNeededException(listOf("first_name"))).fields
    )
    assertEquals(
      "The \"account\" parameter is missing.",
      handler
        .handleMissingParams(MissingServletRequestParameterException("account", "String"))
        .error
    )
    assertEquals(
      "too many",
      handler.handleRateLimitExceeded(SepRateLimitExceededException("too many")).error
    )

    // Every specific handler keeps the status it answers with.
    val statuses =
      mapOf(
        "handleBadRequest" to HttpStatus.BAD_REQUEST,
        "handleMissingParams" to HttpStatus.BAD_REQUEST,
        "handleAuthError" to HttpStatus.FORBIDDEN,
        "handle" to HttpStatus.FORBIDDEN,
        "handleRateLimitExceeded" to HttpStatus.TOO_MANY_REQUESTS,
        "handleNotImplementedError" to HttpStatus.NOT_IMPLEMENTED,
        "handleServerErrorException" to HttpStatus.BAD_GATEWAY,
        "handleNotFound" to HttpStatus.NOT_FOUND,
      )
    for ((name, status) in statuses) {
      val method =
        AbstractControllerExceptionHandler::class.java.declaredMethods.single { it.name == name }
      assertEquals(status, method.getAnnotation(ResponseStatus::class.java).value, name)
    }
  }

  // ---- HackerOne #4265645 / ANCHOR-1628: no answer repeats a request value without a bound ----

  // The production message formats that repeat a request value, with the text before the value.
  private val echoShapes: List<Pair<String, (String) -> String>> =
    listOf(
      "quote(id=" to { v -> "quote(id=$v) was not found." },
      "invalid account " to { v -> "invalid account $v" },
      "funding_method(" to
        { v ->
          "funding_method($v) does not match quote buy delivery method(x)"
        },
      "asset code " to { v -> "asset code $v not supported" },
      "invalid paging_id field: " to { v -> "invalid paging_id field: $v" },
    )

  private fun assertBounded(prefix: String, response: SepExceptionResponse) {
    assertTrue(response.error.startsWith(prefix), "prefix of $prefix")
    assertEquals(1000, response.error.length, prefix)
    val bytes = GsonUtils.getInstance().toJson(response).toByteArray().size
    assertTrue(bytes <= 6100, "$prefix answered $bytes bytes")
  }

  @Test
  fun `handleBadRequest bounds each message that repeats a million-character value`() {
    val handler = SepControllerExceptionHandler()
    for (fill in listOf("\u0001", "A")) {
      val value = fill.repeat(1_000_000)
      assertEquals(1_000_000, value.length)
      for ((prefix, format) in echoShapes) {
        assertBounded(prefix, handler.handleBadRequest(SepValidationException(format(value))))
        assertBounded(prefix, handler.handleBadRequest(BadRequestException(format(value))))
      }
    }
  }

  @Test
  fun `the Platform and Observer advices inherit the bound`() {
    val value = "\u0001".repeat(1_000_000)
    val message = "invalid account $value"

    assertBounded(
      "invalid account ",
      PlatformControllerExceptionHandler().handleBadRequest(SepValidationException(message))
    )
    assertBounded(
      "invalid account ",
      ObserverControllerExceptionHandler().handleBadRequest(BadRequestException(message))
    )
  }

  @Test
  fun `handleBadRequest keeps a message of exactly 1000 characters unchanged`() {
    val message =
      "asset code " + "a".repeat(1000 - "asset code  not supported".length) + " not supported"
    assertEquals(1000, message.length)

    val error = SepControllerExceptionHandler().handleBadRequest(BadRequestException(message)).error

    assertEquals(message, error)
  }

  @Test
  fun `handleBadRequest keeps a message of 200 characters unchanged`() {
    val handler = SepControllerExceptionHandler()
    val message = "quote(id=" + "q".repeat(175) + ") was not found."
    assertEquals(200, message.length)

    assertEquals(message, handler.handleBadRequest(BadRequestException(message)).error)
    assertEquals(message, handler.handleBadRequest(SepValidationException(message)).error)
  }
}

/**
 * S10LOG-18, S10LOG-19: a typed parameter that does not convert (#4289029) is answered 400 with a
 * fixed text, without an ERROR line, a stack trace or Sentry; any other exception keeps the 500.
 */
@ExtendWith(LockAndMockTest::class)
class TypeMismatchHandlerTest {
  @RestController
  class TypedParamController {
    @GetMapping("/typed")
    fun typed(@RequestParam(value = "limit", required = false) limit: Int?): String = "ok $limit"

    @GetMapping("/broken") fun broken(): String = throw IllegalStateException("internal failure")
  }

  private val logger = CapturingLogger()
  private val value = "a".repeat(100_000)

  private fun mvc(): MockMvc =
    MockMvcBuilders.standaloneSetup(TypedParamController())
      .setControllerAdvice(SepControllerExceptionHandler())
      .build()

  private fun mismatch(): MethodArgumentTypeMismatchException {
    val parameter =
      MethodParameter(
        TypedParamController::class.java.getMethod("typed", Integer::class.java),
        0,
      )
    return MethodArgumentTypeMismatchException(
      value,
      Integer::class.java,
      "limit",
      parameter,
      NumberFormatException("For input string: \"$value\""),
    )
  }

  @Test
  @LockAndMockStatic([Log::class, Sentry::class])
  fun `type mismatch answers a fixed text and logs only the name and the length`() {
    every { Log.getLogger() } returns logger

    val response = SepControllerExceptionHandler().handleTypeMismatch(mismatch())

    assertEquals("The \"limit\" parameter is invalid.", response.error)
    assertEquals(listOf("Invalid request parameter: limit, length=100000"), logger.debugLines)
    assertTrue(logger.linesAt(Level.ERROR).isEmpty())
    assertFalse(logger.allLines.any { it.contains("a".repeat(20)) })
    verify(exactly = 0) { Sentry.captureException(any()) }
  }

  @Test
  @LockAndMockStatic([Log::class, Sentry::class])
  fun `type mismatch of a value that is not a String logs only the name`() {
    every { Log.getLogger() } returns logger
    val parameter =
      MethodParameter(
        TypedParamController::class.java.getMethod("typed", Integer::class.java),
        0,
      )
    val ex =
      MethodArgumentTypeMismatchException(
        listOf("x"),
        Integer::class.java,
        "limit",
        parameter,
        IllegalArgumentException("not a number"),
      )

    val response = SepControllerExceptionHandler().handleTypeMismatch(ex)

    assertEquals("The \"limit\" parameter is invalid.", response.error)
    assertEquals(listOf("Invalid request parameter: limit"), logger.debugLines)
    assertTrue(logger.linesAt(Level.ERROR).isEmpty())
    verify(exactly = 0) { Sentry.captureException(any()) }
  }

  @Test
  fun `type mismatch handler is annotated to produce HTTP 400`() {
    val method =
      AbstractControllerExceptionHandler::class
        .java
        .getMethod("handleTypeMismatch", MethodArgumentTypeMismatchException::class.java)

    assertEquals(HttpStatus.BAD_REQUEST, method.getAnnotation(ResponseStatus::class.java).value)
  }

  @Test
  @LockAndMockStatic([Log::class, Sentry::class])
  fun `a request whose typed parameter does not convert gets the 400`() {
    every { Log.getLogger() } returns logger

    val result = mvc().perform(get("/typed").param("limit", value)).andReturn()

    assertEquals(400, result.response.status)
    assertTrue(result.response.contentAsString.contains("The \\\"limit\\\" parameter is invalid."))
    assertFalse(result.response.contentAsString.contains("a".repeat(20)))
    assertTrue(logger.linesAt(Level.ERROR).isEmpty())
    assertFalse(logger.allLines.any { it.contains("a".repeat(20)) })
    verify(exactly = 0) { Sentry.captureException(any()) }
  }

  @Test
  @LockAndMockStatic([Log::class, Sentry::class])
  fun `a valid typed parameter and an internal error keep their answers`() {
    every { Log.getLogger() } returns logger
    every { Sentry.captureException(any()) } returns SentryId.EMPTY_ID

    val ok = mvc().perform(get("/typed").param("limit", "5")).andReturn()
    val broken = mvc().perform(get("/broken")).andReturn()

    assertEquals(200, ok.response.status)
    assertEquals("ok 5", ok.response.contentAsString)
    assertEquals(500, broken.response.status)
    val error = logger.linesAt(Level.ERROR).single()
    assertTrue(error.startsWith("java.lang.IllegalStateException: internal failure"))
    assertTrue(error.contains("\tat "))
    verify(exactly = 1) { Sentry.captureException(any()) }
  }
}

/** S10LOG-29 (#4292231): an unreadable body is logged by its cause class and length. */
@ExtendWith(LockAndMockTest::class)
class UnreadableBodyHandlerTest {
  private val logger = CapturingLogger()
  private val name = "a".repeat(100_000)

  @Test
  @LockAndMockStatic([Log::class, Sentry::class])
  fun `an unreadable body logs the cause class and the length, not the message`() {
    every { Log.getLogger() } returns logger
    val gson =
      com.google.gson.JsonSyntaxException(
        com.google.gson.stream.MalformedJsonException(
          "Invalid escape sequence at line 1 column 100008 path \$.$name"
        )
      )
    val ex =
      org.springframework.http.converter.HttpMessageNotReadableException(
        "JSON parse error: ${gson.message}",
        gson,
        org.springframework.mock.http.MockHttpInputMessage(ByteArray(0)),
      )

    val response = SepControllerExceptionHandler().handleRandomException(ex)

    assertEquals(HttpStatus.BAD_REQUEST, response.statusCode)
    assertEquals(
      "Your request body is wrong in some way.",
      (response.body as org.stellar.anchor.api.sep.SepExceptionResponse).error,
    )
    assertEquals(
      listOf(
        "Spring is unable to read HTTP message: MalformedJsonException, length=${ex.message!!.length}"
      ),
      logger.debugLines,
    )
    assertTrue(ex.message!!.length > 100_000)
    assertFalse(logger.allLines.any { it.contains("a".repeat(20)) })
  }
}

/** ANCHOR-779: throw sites no longer log, so the 502 entry must carry the cause by itself. */
@ExtendWith(LockAndMockTest::class)
class ServerErrorHandlerTest {
  private val logger = CapturingLogger()

  @Test
  @LockAndMockStatic([Log::class, Sentry::class])
  fun `a server error is logged once with its cause and the stack trace`() {
    every { Log.getLogger() } returns logger
    every { Sentry.captureException(any()) } returns SentryId.EMPTY_ID
    val ex = ServerErrorException("unable to verify", IllegalStateException("connection reset"))

    val response = SepControllerExceptionHandler().handleServerErrorException(ex)

    assertEquals("unable to verify", response.error)
    val error = logger.linesAt(Level.ERROR).single()
    assertTrue(
      error.contains("org.stellar.anchor.api.exception.ServerErrorException: unable to verify"),
      error,
    )
    assertTrue(
      error.contains("Caused by: java.lang.IllegalStateException: connection reset"),
      error,
    )
    assertTrue(error.contains("\tat "), error)
    verify(exactly = 1) { Sentry.captureException(ex) }
  }
}
