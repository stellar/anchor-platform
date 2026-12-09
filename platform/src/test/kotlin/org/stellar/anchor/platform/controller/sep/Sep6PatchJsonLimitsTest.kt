package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.lang.management.ManagementFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.stellar.anchor.api.sep.sep6.Sep6GetTransactionResponse
import org.stellar.anchor.api.sep.sep6.Sep6PatchTransactionRequest
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.component.sep.SepBeans
import org.stellar.anchor.platform.config.SepServerConfig
import org.stellar.anchor.platform.utils.RequestBodySizeLimitFilter
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep6.Sep6Service
import org.stellar.anchor.util.GsonUtils

const val TOO_COMPLEX_BODY = """{"error":"The request body is too complex."}"""
const val MALFORMED_BODY = """{"error":"Your request body is wrong in some way."}"""

/** The SEP server's JSON request stack as wired in production: filter, converter bean, handler. */
internal fun sepJsonStack(
  vararg controllers: Any,
  maxNodes: Int = 5000,
  maxDepth: Int = 32,
  maxBodySize: Long = 1_048_576L,
): StandaloneMockMvcBuilder =
  MockMvcBuilders.standaloneSetup(*controllers)
    .addFilters<StandaloneMockMvcBuilder>(RequestBodySizeLimitFilter(maxBodySize))
    .setControllerAdvice(SepControllerExceptionHandler())
    .setMessageConverters(
      SepBeans()
        .sepBoundedGsonHttpMessageConverter(
          GsonUtils.getInstance(),
          SepServerConfig().apply {
            maxJsonNodes = maxNodes
            maxJsonDepth = maxDepth
          },
        )
    )

/** `{"transaction":{"0":"","1":"",...}}` with [keys] keys, the shape of the reporter's body. */
internal fun patchBodyWithKeys(keys: Int): ByteArray {
  val sb = StringBuilder("""{"transaction":{""")
  for (i in 0 until keys) {
    if (i > 0) sb.append(',')
    sb.append('"').append(i).append("\":\"\"")
  }
  return sb.append("}}").toString().toByteArray()
}

/** `PATCH /sep6/transactions/{id}` through the real filter, converter and handler. */
class Sep6PatchJsonLimitsTest {
  private lateinit var sep6Service: Sep6Service
  private val token = mockk<WebAuthJwt>(relaxed = true)

  @BeforeEach
  fun setup() {
    sep6Service = mockk()
    every { sep6Service.patchTransaction(any(), any()) } returns Sep6GetTransactionResponse(null)
  }

  private fun mvc(maxNodes: Int = 5000, maxBodySize: Long = 1_048_576L): MockMvc =
    sepJsonStack(
        Sep6Controller(sep6Service, mockk<TransactionCreationRateLimiter>(relaxed = true)),
        maxNodes = maxNodes,
        maxBodySize = maxBodySize,
      )
      .build()

  private fun send(mvc: MockMvc, body: ByteArray): ResultActions =
    mvc.perform(
      patch("/sep6/transactions/txn-1")
        .requestAttr(JWT_TOKEN, token)
        .contentType(MediaType.APPLICATION_JSON)
        .content(body)
    )

  private fun send(mvc: MockMvc, body: String): ResultActions = send(mvc, body.toByteArray())

  @Test
  fun `the reporter body is refused with 400, under 2 MiB allocated, and never reaches the service`() {
    val body = patchBodyWithKeys(96_242)
    assertEquals(1_047_569, body.size)
    val mvc = mvc()
    val thread = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    // warm up so class loading does not count
    send(mvc, patchBodyWithKeys(10_000))

    val before = thread.getThreadAllocatedBytes(Thread.currentThread().id)
    val result = send(mvc, body)
    val allocated = thread.getThreadAllocatedBytes(Thread.currentThread().id) - before

    result.andExpect(status().isBadRequest).andExpect(content().json(TOO_COMPLEX_BODY, true))
    assertTrue(allocated < 2L * 1024 * 1024, "allocated $allocated bytes on the reading thread")
    verify(exactly = 0) { sep6Service.patchTransaction(any(), any()) }
  }

  @Test
  fun `a body over the node limit answers 400 too complex and skips the service`() {
    // object, object, "1", "2", "3" = 5 values
    send(mvc(maxNodes = 4), """{"transaction":{"a":"1","b":"2","c":"3"}}""")
      .andExpect(status().isBadRequest)
      .andExpect(content().json(TOO_COMPLEX_BODY, true))

    verify(exactly = 0) { sep6Service.patchTransaction(any(), any()) }
  }

  @Test
  fun `a body with exactly the node limit values reaches the service with its map`() {
    val request = slot<Sep6PatchTransactionRequest>()
    every { sep6Service.patchTransaction(token, capture(request)) } returns
      Sep6GetTransactionResponse(null)

    // object, object, "1", "2" = 4 values
    send(mvc(maxNodes = 4), """{"transaction":{"a":"1","b":"2"}}""").andExpect(status().isOk)

    verify(exactly = 1) { sep6Service.patchTransaction(any(), any()) }
    assertEquals("txn-1", request.captured.id)
    assertEquals(mapOf("a" to "1", "b" to "2"), request.captured.transaction)
  }

  @Test
  fun `one value over the node limit is refused where the limit itself is accepted`() {
    val mvc = mvc(maxNodes = 4)

    send(mvc, """{"transaction":{"a":"1","b":"2"}}""").andExpect(status().isOk)
    send(mvc, """{"transaction":{"a":"1","b":"2","c":"3"}}""").andExpect(status().isBadRequest)

    verify(exactly = 1) { sep6Service.patchTransaction(any(), any()) }
  }

  @Test
  fun `a normal transaction map reaches the service unchanged`() {
    val request = slot<Sep6PatchTransactionRequest>()
    every { sep6Service.patchTransaction(token, capture(request)) } returns
      Sep6GetTransactionResponse(null)

    send(mvc(), """{"transaction":{"amount_in":"10","external_id":"abc","note":"hi"}}""")
      .andExpect(status().isOk)

    assertEquals(
      mapOf("amount_in" to "10", "external_id" to "abc", "note" to "hi"),
      request.captured.transaction,
    )
  }

  @Test
  fun `a null transaction and a missing transaction reach the service as null`() {
    val requests = mutableListOf<Sep6PatchTransactionRequest>()
    every { sep6Service.patchTransaction(token, capture(requests)) } returns
      Sep6GetTransactionResponse(null)

    send(mvc(), """{"transaction":null}""").andExpect(status().isOk)
    send(mvc(), """{}""").andExpect(status().isOk)

    assertEquals(2, requests.size)
    requests.forEach { assertNull(it.transaction) }
  }

  @Test
  fun `malformed JSON answers the existing 400, not the too complex error`() {
    send(mvc(), """{"transaction":{"a":""")
      .andExpect(status().isBadRequest)
      .andExpect(content().json(MALFORMED_BODY, true))

    verify(exactly = 0) { sep6Service.patchTransaction(any(), any()) }
  }

  @Test
  fun `a body over both the byte cap and the node limit answers 413`() {
    val body = patchBodyWithKeys(50)

    send(mvc(maxNodes = 4, maxBodySize = 100), body).andExpect(status().isPayloadTooLarge)

    verify(exactly = 0) { sep6Service.patchTransaction(any(), any()) }
  }

  @Test
  fun `values under an undeclared member are not counted`() {
    val extra = (1..20).joinToString(",") { "\"$it\"" }

    send(mvc(maxNodes = 4), """{"extra":[$extra],"transaction":{"a":"1","b":"2"}}""")
      .andExpect(status().isOk)

    verify(exactly = 1) { sep6Service.patchTransaction(any(), any()) }
  }
}
