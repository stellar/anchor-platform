package org.stellar.anchor.platform.controller

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.lang.management.ManagementFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.stellar.anchor.api.exception.BadRequestException
import org.stellar.anchor.api.platform.HealthCheckResponse
import org.stellar.anchor.platform.controller.platform.PlatformHealthController
import org.stellar.anchor.platform.controller.sep.SepControllerExceptionHandler
import org.stellar.anchor.platform.controller.sep.SepHealthController
import org.stellar.anchor.platform.service.HealthCheckService
import org.stellar.anchor.util.GsonUtils

/**
 * S10LOG-28 (#4290311): `GET /health` reads `checks` as a bounded String, so a long value with
 * commas is refused before it is split into one string per comma.
 */
class HealthChecksParamTest {
  private val healthCheckService = mockk<HealthCheckService>()
  private val captured = slot<List<String>>()

  init {
    every { healthCheckService.check(capture(captured)) } returns
      HealthCheckResponse().complete(listOf())
  }

  private val mvc: MockMvc =
    MockMvcBuilders.standaloneSetup(SepHealthController(healthCheckService))
      .setControllerAdvice(SepControllerExceptionHandler())
      .setMessageConverters(GsonHttpMessageConverter(GsonUtils.getInstance()))
      .build()

  private fun perform(vararg checks: String): MvcResult {
    val request = get("/health")
    checks.forEach { request.param("checks", it) }
    return mvc.perform(request).andReturn()
  }

  private fun allocated(block: () -> Unit): Long {
    val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val id = Thread.currentThread().id
    val before = mx.getThreadAllocatedBytes(id)
    block()
    return mx.getThreadAllocatedBytes(id) - before
  }

  @Test
  fun `no checks parameter asks for all checks`() {
    assertEquals(200, perform().response.status)
    assertEquals(listOf("all"), captured.captured)
  }

  @Test
  fun `a single tag and a comma list with spaces are split and trimmed`() {
    assertEquals(200, perform("all").response.status)
    assertEquals(listOf("all"), captured.captured)

    assertEquals(200, perform("sep10, sep24").response.status)
    assertEquals(listOf("sep10", "sep24"), captured.captured)
  }

  @Test
  fun `a repeated checks parameter still reaches every tag`() {
    assertEquals(200, perform("sep10", "sep24").response.status)
    assertEquals(listOf("sep10", "sep24"), captured.captured)
  }

  @Test
  fun `checks of 256 characters is accepted and 257 is refused`() {
    assertEquals(200, perform("a".repeat(256)).response.status)

    val result = perform("a".repeat(257))
    assertEquals(400, result.response.status)
    assertTrue(result.response.contentAsString.contains("The \\\"checks\\\" parameter is invalid."))
  }

  @Test
  fun `a 16,000-character comma list is refused before it is split, at the cost of a normal request`() {
    val attack = "A,".repeat(8_000)
    perform("all")
    perform(attack)
    val normal = allocated { perform("all") }
    var result: MvcResult? = null
    val refused = allocated { result = perform(attack) }

    assertEquals(400, result!!.response.status)
    assertTrue(
      refused <= 2 * normal + attack.length * 4L,
      "refused request allocated $refused bytes, a normal one $normal",
    )
    verify(exactly = 2) { healthCheckService.check(any()) }
  }

  @Test
  fun `parseChecks refuses a long value with a fixed message`() {
    val ex =
      assertThrows(BadRequestException::class.java) {
        HealthController.parseChecks("A,".repeat(500_000))
      }
    assertEquals("The \"checks\" parameter is invalid.", ex.message)
    assertEquals(listOf("all"), HealthController.parseChecks(null))
    assertEquals(listOf<String>(), HealthController.parseChecks(""))
  }

  @Test
  fun `the platform health route uses the same bound`() {
    val platform =
      MockMvcBuilders.standaloneSetup(PlatformHealthController(healthCheckService))
        .setControllerAdvice(SepControllerExceptionHandler())
        .setMessageConverters(GsonHttpMessageConverter(GsonUtils.getInstance()))
        .build()
    val result = platform.perform(get("/health").param("checks", "A,".repeat(200))).andReturn()
    assertEquals(400, result.response.status)
  }
}
