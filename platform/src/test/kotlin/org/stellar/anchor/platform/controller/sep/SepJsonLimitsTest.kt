package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.Property
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.stellar.anchor.api.sep.sep10.ValidationResponse
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerResponse
import org.stellar.anchor.api.sep.sep24.InteractiveTransactionResponse
import org.stellar.anchor.api.sep.sep31.Sep31GetTransactionResponse
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionResponse
import org.stellar.anchor.api.sep.sep38.Sep38QuoteResponse
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.controller.AbstractControllerExceptionHandler
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep10.Sep10Service
import org.stellar.anchor.sep12.Sep12Service
import org.stellar.anchor.sep24.Sep24Service
import org.stellar.anchor.sep31.Sep31Service
import org.stellar.anchor.sep38.Sep38Service
import org.stellar.anchor.sep45.Sep45Service

/** Every SEP server JSON route through the real filter, converter bean and handler. */
class SepJsonLimitsTest {
  private val token = mockk<WebAuthJwt>(relaxed = true)
  private lateinit var sep24Service: Sep24Service
  private lateinit var sep31Service: Sep31Service
  private lateinit var sep12Service: Sep12Service
  private lateinit var sep38Service: Sep38Service
  private lateinit var sep10Service: Sep10Service
  private lateinit var sep45Service: Sep45Service
  private val logged = mutableListOf<String>()

  private val appender =
    object : AbstractAppender("sep-json-limit-test", null, null, true, Property.EMPTY_ARRAY) {
      override fun append(event: LogEvent) {
        logged.add("${event.level} ${event.message.formattedMessage}")
      }
    }

  private val logger =
    (LogManager.getContext(false) as LoggerContext).getLogger(
      AbstractControllerExceptionHandler::class.java.name
    )

  /** Every event of every logger, to prove no log line carries the body. */
  private val everything = mutableListOf<String>()

  private val rootAppender =
    object : AbstractAppender("sep-json-limit-root", null, null, true, Property.EMPTY_ARRAY) {
      override fun append(event: LogEvent) {
        everything.add("${event.loggerName} ${event.level} ${event.message.formattedMessage}")
      }
    }

  private val rootLogger = LogManager.getRootLogger() as org.apache.logging.log4j.core.Logger

  @BeforeEach
  fun setup() {
    sep24Service = mockk()
    sep31Service = mockk()
    sep12Service = mockk()
    sep38Service = mockk()
    sep10Service = mockk()
    sep45Service = mockk()
    every { sep24Service.deposit(any(), any()) } returns
      InteractiveTransactionResponse("interactive_customer_info_needed", "https://x", "id-1")
    every { sep24Service.withdraw(any(), any()) } returns
      InteractiveTransactionResponse("interactive_customer_info_needed", "https://x", "id-2")
    every { sep31Service.postTransaction(any(), any()) } returns
      Sep31PostTransactionResponse.builder().id("tx-1").build()
    every { sep31Service.patchTransaction(any(), any()) } returns Sep31GetTransactionResponse(null)
    every { sep12Service.putCustomer(any(), any()) } returns
      Sep12PutCustomerResponse.builder().id("cust-1").build()
    every { sep12Service.deleteCustomer(any(), any(), any(), any()) } returns Unit
    every { sep38Service.postQuote(any(), any()) } returns
      Sep38QuoteResponse.builder().id("quote-1").build()
    every { sep10Service.validateChallenge(any()) } returns ValidationResponse.of("jwt")
    every { sep45Service.validate(any()) } returns
      org.stellar.anchor.api.sep.sep45.ValidationResponse.builder().token("jwt").build()
    appender.start()
    logger.addAppender(appender)
    rootAppender.start()
    rootLogger.addAppender(rootAppender)
  }

  @AfterEach
  fun detachAppender() {
    logger.removeAppender(appender)
    appender.stop()
    rootLogger.removeAppender(rootAppender)
    rootAppender.stop()
  }

  private fun mvc(maxNodes: Int = 5000, maxDepth: Int = 32): MockMvc {
    val limiter = mockk<TransactionCreationRateLimiter>(relaxed = true)
    return sepJsonStack(
        Sep24Controller(sep24Service, limiter),
        Sep31Controller(sep31Service, limiter),
        Sep12Controller(sep12Service),
        Sep38Controller(sep38Service),
        Sep10Controller(sep10Service),
        Sep45Controller(sep45Service),
        maxNodes = maxNodes,
        maxDepth = maxDepth,
      )
      .build()
  }

  private fun json(
    mvc: MockMvc,
    builder: org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder,
    body: String
  ): ResultActions =
    mvc.perform(
      builder.requestAttr(JWT_TOKEN, token).contentType(MediaType.APPLICATION_JSON).content(body)
    )

  /** `{"k0":"v","k1":"v",...}`: one object plus [entries] strings. */
  private fun flat(entries: Int): String =
    (0 until entries).joinToString(",", "{", "}") { "\"k$it\":\"v\"" }

  private fun assertTooComplex(result: ResultActions) {
    result.andExpect(status().isBadRequest).andExpect(content().json(TOO_COMPLEX_BODY, true))
  }

  // ---- SEP-24 -------------------------------------------------------------------------------

  @Test
  fun `sep24 deposit refuses N+1 values and accepts N`() {
    val mvc = mvc(maxNodes = 6)
    val path = "/sep24/transactions/deposit/interactive"

    json(mvc, post(path), flat(5)).andExpect(status().isOk) // object + 5 = 6 values
    assertTooComplex(json(mvc, post(path), flat(6))) // 7 values

    verify(exactly = 1) { sep24Service.deposit(any(), any()) }
  }

  @Test
  fun `sep24 withdraw refuses N+1 values and accepts N`() {
    val mvc = mvc(maxNodes = 6)
    val path = "/sep24/transactions/withdraw/interactive"

    json(mvc, post(path), flat(5)).andExpect(status().isOk)
    assertTooComplex(json(mvc, post(path), flat(6)))

    verify(exactly = 1) { sep24Service.withdraw(any(), any()) }
  }

  @Test
  fun `sep24 deposit with 20 realistic parameters reaches the controller unchanged`() {
    val params = (1..20).associate { "param_$it" to "value-$it" }
    val received = slot<Map<String, String>>()
    every { sep24Service.deposit(any(), capture(received)) } returns
      InteractiveTransactionResponse("interactive_customer_info_needed", "https://x", "id-1")

    json(
        mvc(),
        post("/sep24/transactions/deposit/interactive"),
        params.entries.joinToString(",", "{", "}") { "\"${it.key}\":\"${it.value}\"" },
      )
      .andExpect(status().isOk)

    params.forEach { (k, v) -> assertEquals(v, received.captured[k]) }
  }

  // ---- SEP-31 -------------------------------------------------------------------------------

  // root object, "1", fields object, transaction object, three strings = 7 values
  private val sep31PostThreeFields =
    """{"amount":"1","fields":{"transaction":{"a":"1","b":"2","c":"3"}}}"""

  @Test
  fun `sep31 post refuses N+1 values inside fields transaction and accepts N`() {
    val mvc = mvc(maxNodes = 7)

    json(mvc, post("/sep31/transactions"), sep31PostThreeFields).andExpect(status().isCreated)
    assertTooComplex(
      json(
        mvc,
        post("/sep31/transactions"),
        """{"amount":"1","fields":{"transaction":{"a":"1","b":"2","c":"3","d":"4"}}}""",
      )
    )

    verify(exactly = 1) { sep31Service.postTransaction(any(), any()) }
  }

  @Test
  fun `sep31 post with realistic fields reaches the controller unchanged`() {
    val received = slot<Sep31PostTransactionRequest>()
    every { sep31Service.postTransaction(any(), capture(received)) } returns
      Sep31PostTransactionResponse.builder().id("tx-1").build()
    val fields = (1..15).joinToString(",") { "\"field_$it\":\"value-$it\"" }

    json(
        mvc(),
        post("/sep31/transactions"),
        """{"amount":"100","asset_code":"USDC","sender_id":"s","receiver_id":"r","fields":{"transaction":{$fields}}}""",
      )
      .andExpect(status().isCreated)

    assertEquals("100", received.captured.amount)
    assertEquals(15, received.captured.fields.transaction.size)
    assertEquals("value-7", received.captured.fields.transaction["field_7"])
  }

  @Test
  fun `sep31 patch refuses N+1 values inside fields transaction and accepts N`() {
    val mvc = mvc(maxNodes = 5)

    // root object, fields object, transaction object, two strings = 5
    json(mvc, patch("/sep31/transactions/tx-1"), """{"fields":{"transaction":{"a":"1","b":"2"}}}""")
      .andExpect(status().isOk)
    assertTooComplex(
      json(
        mvc,
        patch("/sep31/transactions/tx-1"),
        """{"fields":{"transaction":{"a":"1","b":"2","c":"3"}}}""",
      )
    )

    verify(exactly = 1) { sep31Service.patchTransaction(any(), any()) }
  }

  // ---- SEP-12, SEP-38, SEP-10, SEP-45 -----------------------------------------------------

  @Test
  fun `sep12 put customer refuses N+1 values and accepts N`() {
    val mvc = mvc(maxNodes = 4)

    json(
        mvc,
        put("/sep12/customer"),
        """{"first_name":"a","last_name":"b","additional_name":"c"}"""
      )
      .andExpect(status().isAccepted)
    assertTooComplex(
      json(
        mvc,
        put("/sep12/customer"),
        """{"first_name":"a","last_name":"b","additional_name":"c","address_country_code":"d"}""",
      )
    )

    verify(exactly = 1) { sep12Service.putCustomer(any(), any()) }
  }

  @Test
  fun `sep12 delete customer refuses N+1 values and accepts N`() {
    val mvc = mvc(maxNodes = 3)

    json(mvc, delete("/sep12/customer/GACCOUNT"), """{"memo":"1","memo_type":"id"}""")
      .andExpect(status().isOk)
    assertTooComplex(
      json(
        mvc,
        delete("/sep12/customer/GACCOUNT"),
        """{"account":"x","memo":"1","memo_type":"id"}"""
      )
    )

    verify(exactly = 1) { sep12Service.deleteCustomer(any(), any(), any(), any()) }
  }

  @Test
  fun `sep38 post quote refuses N+1 values and accepts N`() {
    val mvc = mvc(maxNodes = 4)

    json(mvc, post("/sep38/quote"), """{"sell_asset":"a","sell_amount":"1","buy_asset":"b"}""")
      .andExpect(status().isCreated)
    assertTooComplex(
      json(
        mvc,
        post("/sep38/quote"),
        """{"sell_asset":"a","sell_amount":"1","buy_asset":"b","buy_amount":"2"}""",
      )
    )

    verify(exactly = 1) { sep38Service.postQuote(any(), any()) }
  }

  @Test
  fun `sep10 json validation refuses N+1 values and accepts N`() {
    val mvc = mvc(maxNodes = 2)

    mvc
      .perform(
        post("/auth").contentType(MediaType.APPLICATION_JSON).content("""{"transaction":"x"}""")
      )
      .andExpect(status().isOk)
    assertTooComplex(
      mvc.perform(
        post("/auth")
          .contentType(MediaType.APPLICATION_JSON)
          .content("""{"transaction":"x","transaction":"y"}""")
      )
    )

    verify(exactly = 1) { sep10Service.validateChallenge(any()) }
  }

  @Test
  fun `sep45 json validation refuses N+1 values and accepts N`() {
    val mvc = mvc(maxNodes = 2)

    mvc
      .perform(
        post("/sep45/auth")
          .contentType(MediaType.APPLICATION_JSON)
          .content("""{"authorization_entries":"x"}""")
      )
      .andExpect(status().isOk)
    assertTooComplex(
      mvc.perform(
        post("/sep45/auth")
          .contentType(MediaType.APPLICATION_JSON)
          .content("""{"authorization_entries":"x","authorization_entries":"y"}""")
      )
    )

    verify(exactly = 1) { sep45Service.validate(any()) }
  }

  // ---- depth --------------------------------------------------------------------------------

  @Test
  fun `a body nested deeper than max_json_depth is refused and one at the depth is accepted`() {
    // root object (1) > fields (2) > transaction (3)
    val body = """{"fields":{"transaction":{"a":"1"}}}"""

    json(mvc(maxDepth = 3), patch("/sep31/transactions/tx-1"), body).andExpect(status().isOk)
    assertTooComplex(json(mvc(maxDepth = 2), patch("/sep31/transactions/tx-1"), body))

    verify(exactly = 1) { sep31Service.patchTransaction(any(), any()) }
  }

  // ---- bodies that are not JSON -------------------------------------------------------------

  @Test
  fun `form and multipart bodies are not subject to the JSON limits`() {
    val mvc = mvc(maxNodes = 2)
    val received = slot<Map<String, String>>()
    every { sep24Service.deposit(any(), capture(received)) } returns
      InteractiveTransactionResponse("interactive_customer_info_needed", "https://x", "id-1")

    // 10 multipart parameters against a limit of 2 values
    var request = multipart("/sep24/transactions/deposit/interactive").requestAttr(JWT_TOKEN, token)
    (1..10).forEach { request = request.param("p$it", "v$it") }
    mvc.perform(request).andExpect(status().isOk)
    assertTrue(received.captured.keys.containsAll((1..10).map { "p$it" }))

    // 10 multipart parameters on SEP-12 PUT /customer against a limit of 2 values
    var put =
      multipart("/sep12/customer")
        .with { it.apply { method = "PUT" } }
        .requestAttr(JWT_TOKEN, token)
    mapOf("first_name" to "a", "last_name" to "b", "email_address" to "c").forEach { (k, v) ->
      put = put.param(k, v)
    }
    (1..7).forEach { put = put.param("extra_$it", "v$it") }
    mvc.perform(put).andExpect(status().isAccepted)
    verify(exactly = 1) { sep12Service.putCustomer(any(), any()) }

    // a form-encoded SEP-10 validation
    mvc
      .perform(
        post("/auth").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("transaction", "x")
      )
      .andExpect(status().isOk)
  }

  // ---- logging ------------------------------------------------------------------------------

  @Test
  fun `one warning per refusal names the route and the limit and never the body`() {
    val mvc = mvc(maxNodes = 3)

    assertTooComplex(
      json(
        mvc,
        post("/sep24/transactions/deposit/interactive"),
        """{"a":"SECRET-MARKER-1","b":"SECRET-MARKER-2","c":"SECRET-MARKER-3"}""",
      )
    )

    val warnings = logged.filter { it.startsWith("WARN") }
    assertEquals(1, warnings.size, warnings.toString())
    val message = warnings.single()
    assertTrue(message.contains("POST /sep24/transactions/deposit/interactive"), message)
    assertTrue(message.contains("max_json_nodes of 3"), message)
    assertFalse(message.contains("SECRET-MARKER"), message)
    assertTrue(
      everything.none { it.contains("SECRET-MARKER") },
      "a log line carries the body: ${everything.filter { it.contains("SECRET-MARKER") }}",
    )
  }

  @Test
  fun `a depth refusal logs max_json_depth and its value`() {
    val mvc = mvc(maxDepth = 2)

    assertTooComplex(
      json(mvc, patch("/sep31/transactions/tx-1"), """{"fields":{"transaction":{"a":"1"}}}""")
    )

    val message = logged.single { it.startsWith("WARN") }
    assertTrue(message.contains("max_json_depth"), message)
    assertTrue(message.contains("of 2"), message)
  }
}
