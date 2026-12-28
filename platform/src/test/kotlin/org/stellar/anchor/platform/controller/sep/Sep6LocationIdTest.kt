package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.stellar.anchor.api.sep.sep6.StartWithdrawExchangeRequest
import org.stellar.anchor.api.sep.sep6.StartWithdrawRequest
import org.stellar.anchor.api.sep.sep6.StartWithdrawResponse
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep6.Sep6Service
import org.stellar.anchor.util.GsonUtils

/** LOC-01, LOC-02, LOC-05 (ANCHOR-600): the withdraw routes read the SEP-6 `location_id`. */
class Sep6LocationIdTest {
  private val sep6Service = mockk<Sep6Service>()

  private val mvc: MockMvc =
    MockMvcBuilders.standaloneSetup(
        Sep6Controller(sep6Service, mockk<TransactionCreationRateLimiter>(relaxed = true))
      )
      .setControllerAdvice(SepControllerExceptionHandler())
      .setMessageConverters(GsonHttpMessageConverter(GsonUtils.getInstance()))
      .build()

  private fun perform(path: String, params: Map<String, String>) {
    val request = get(path).requestAttr(JWT_TOKEN, mockk<WebAuthJwt>(relaxed = true))
    params.forEach { (name, value) -> request.param(name, value) }
    assertEquals(200, mvc.perform(request).andReturn().response.status)
  }

  private fun withdraw(params: Map<String, String>): StartWithdrawRequest {
    val passed = slot<StartWithdrawRequest>()
    every { sep6Service.withdraw(any(), capture(passed)) } returns
      StartWithdrawResponse.builder().id("id").build()
    perform("/sep6/withdraw", mapOf("asset_code" to "USDC") + params)
    return passed.captured
  }

  private fun withdrawExchange(params: Map<String, String>): StartWithdrawExchangeRequest {
    val passed = slot<StartWithdrawExchangeRequest>()
    every { sep6Service.withdrawExchange(any(), capture(passed)) } returns
      StartWithdrawResponse.builder().id("id").build()
    perform(
      "/sep6/withdraw-exchange",
      mapOf("source_asset" to "USDC", "destination_asset" to "iso4217:USD", "amount" to "1") +
        params,
    )
    return passed.captured
  }

  @Test
  fun `withdraw passes location_id to the service`() {
    assertEquals("store-42", withdraw(mapOf("location_id" to "store-42")).locationId)
    assertNull(withdraw(mapOf()).locationId)
  }

  @Test
  fun `withdraw-exchange passes location_id to the service`() {
    assertEquals("store-42", withdrawExchange(mapOf("location_id" to "store-42")).locationId)
    assertNull(withdrawExchange(mapOf()).locationId)
  }
}
