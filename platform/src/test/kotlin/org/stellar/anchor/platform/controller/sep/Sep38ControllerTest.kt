package org.stellar.anchor.platform.controller.sep

import io.mockk.*
import io.mockk.impl.annotations.MockK
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.Logger
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.api.sep.sep38.GetPriceResponse
import org.stellar.anchor.api.sep.sep38.Sep38Context
import org.stellar.anchor.api.sep.sep38.Sep38GetPriceRequest
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.sep38.Sep38Service
import org.stellar.anchor.util.Log

@ExtendWith(LockAndMockTest::class)
class Sep38ControllerTest {
  @MockK(relaxed = true) private lateinit var sep38Service: Sep38Service
  @MockK(relaxed = true) private lateinit var logger: Logger

  private lateinit var controller: Sep38Controller

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    controller = Sep38Controller(sep38Service)
  }

  // ANCHOR-1633 (HackerOne #4268596): GET /sep38/price copies the request parameters into a
  // Sep38GetPriceRequest. These tests pin what that copy delivers to the service; the mapping
  // tests were written and run on the unchanged controller first.

  private fun serializedName(field: java.lang.reflect.Field): String =
    field.getAnnotation(com.google.gson.annotations.SerializedName::class.java)?.value ?: field.name

  private fun requestFields(): List<java.lang.reflect.Field> =
    Sep38GetPriceRequest::class
      .java
      .declaredFields
      .filter { !it.isSynthetic && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
      .onEach { it.isAccessible = true }

  private fun requestWithToken(token: WebAuthJwt?): HttpServletRequest {
    val request = mockk<HttpServletRequest>(relaxed = true)
    every { request.getAttribute(any()) } returns null
    every { request.getAttribute(JWT_TOKEN) } returns token
    return request
  }

  private data class Call(val token: WebAuthJwt?, val request: Sep38GetPriceRequest)

  private fun getPrice(
    params: Map<String, String>,
    token: WebAuthJwt? = mockk(relaxed = true),
  ): Call {
    val tokenSlot = slot<WebAuthJwt?>()
    val requestSlot = slot<Sep38GetPriceRequest>()
    every { sep38Service.getPrice(captureNullable(tokenSlot), capture(requestSlot)) } returns
      mockk<GetPriceResponse>(relaxed = true)
    controller.getPrice(requestWithToken(token), params)
    return Call(if (tokenSlot.isCaptured) tokenSlot.captured else null, requestSlot.captured)
  }

  // SEP38P-02
  @Test
  fun `test getPrice passes a sell_asset of control characters unchanged`() {
    val sellAsset = "\u0001".repeat(1_046_000)

    val result = getPrice(mapOf("sell_asset" to sellAsset)).request

    assertEquals(sellAsset, result.sellAssetName)
  }

  // SEP38P-03: every String field arrives under its serialized name
  @Test
  fun `test getPrice maps every text parameter to the field of the same serialized name`() {
    val textFields = requestFields().filter { it.type == String::class.java }
    // Every field is text or the context enum; a new type would go unchecked.
    assertTrue(
      requestFields().all { it.type == String::class.java || it.type == Sep38Context::class.java }
    )
    assertEquals(
      setOf(
        "sell_asset",
        "sell_amount",
        "sell_delivery_method",
        "buy_asset",
        "buy_amount",
        "buy_delivery_method",
        "country_code",
      ),
      textFields.map { serializedName(it) }.toSet(),
    )
    val values =
      textFields.associate { serializedName(it) to "v-${serializedName(it)}-\"<&é\u0001" }

    val result = getPrice(values).request

    for (field in textFields) {
      assertEquals(values[serializedName(field)], field.get(result), serializedName(field))
    }
  }

  // SEP38P-04
  @Test
  fun `test getPrice maps each context value to its enum constant`() {
    assertEquals(Sep38Context.SEP6, getPrice(mapOf("context" to "sep6")).request.context)
    assertEquals(Sep38Context.SEP24, getPrice(mapOf("context" to "sep24")).request.context)
    assertEquals(Sep38Context.SEP31, getPrice(mapOf("context" to "sep31")).request.context)
  }

  // SEP38P-05
  @Test
  fun `test getPrice maps an unknown context to null and keeps the other parameters`() {
    val result = getPrice(mapOf("context" to "sep99", "sell_asset" to "iso4217:USD")).request

    assertNull(result.context)
    assertEquals("iso4217:USD", result.sellAssetName)
  }

  // SEP38P-06
  @Test
  fun `test getPrice ignores a parameter that is not a request field`() {
    val result =
      getPrice(
          mapOf(
            "sell_asset" to "iso4217:USD",
            "not_a_sep38_field" to "x",
            "buy_asset" to "stellar:USDC:${TestAccounts.CIRCLE_USDC_ISSUER_MAINNET}",
          )
        )
        .request

    assertEquals("iso4217:USD", result.sellAssetName)
    assertEquals(
      "stellar:USDC:${TestAccounts.CIRCLE_USDC_ISSUER_MAINNET}",
      result.buyAssetName,
    )
    assertNull(result.sellAmount)
  }

  // SEP38P-07
  @Test
  fun `test getPrice hands the SEP-10 token to the service`() {
    val token = mockk<WebAuthJwt>(relaxed = true)

    val call = getPrice(mapOf("sell_asset" to "iso4217:USD"), token)

    assertSame(token, call.token)
    assertEquals("iso4217:USD", call.request.sellAssetName)
  }

  // SEP38P-07
  @Test
  fun `test getPrice passes a null token when the request carries none`() {
    val call = getPrice(mapOf("sell_asset" to "iso4217:USD"), null)

    assertNull(call.token)
    assertEquals("iso4217:USD", call.request.sellAssetName)
  }

  // SEP38P-08
  @Test
  fun `test getPrice without any parameter passes a request with every field null`() {
    val result = getPrice(emptyMap()).request

    for (field in requestFields()) {
      assertNull(field.get(result), serializedName(field))
    }
  }

  // SEP38P-01 (HackerOne #4268596): a multipart text part of any name lands in the parameter map.
  // A 1 MiB control-character value used to cost 24.0 MiB because the map was written out as one
  // JSON string and parsed back (each char below 0x20 is written as six). Allocation on the
  // calling thread is the only observable: the request arrives equal either way.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test getPrice does not amplify a 1 MiB parameter of control characters`() {
    val threadMXBean =
      java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
    assumeTrue(threadMXBean != null && threadMXBean.isThreadAllocatedMemorySupported)
    // The test logger runs at DEBUG and would format the whole map in `debugF`; that line is not
    // the reported sink, so it is kept out of the measurement.
    every { Log.getLogger() } returns logger
    val params = mapOf("sell_asset" to "iso4217:USD", "x" to "\u0001".repeat(1_046_000))
    val request = requestWithToken(mockk(relaxed = true))
    every { sep38Service.getPrice(any(), any()) } returns mockk<GetPriceResponse>(relaxed = true)
    // Warm up so class loading is not counted.
    repeat(3) { controller.getPrice(request, params) }

    val threadId = Thread.currentThread().id
    val before = threadMXBean!!.getThreadAllocatedBytes(threadId)
    controller.getPrice(request, params)
    val allocated = threadMXBean.getThreadAllocatedBytes(threadId) - before

    assertTrue(allocated < 1024 * 1024, "allocated $allocated bytes for a 1 MiB parameter")
  }
}
