package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.platform.config.AppLoggingConfig
import org.stellar.anchor.platform.utils.ClientIpResolver
import org.stellar.anchor.platform.utils.RequestLoggerFilter
import org.stellar.anchor.platform.utils.TrustedProxies

class SepRequestHelperTest {
  /** The client IP a controller sees after the request went through the filter. */
  private fun seenByController(
    loggerEnabled: Boolean,
    trustedProxies: List<String>,
    peer: String,
    forwardedFor: String
  ): String? {
    val config = mockk<AppLoggingConfig>(relaxed = true)
    every { config.isRequestLoggerEnabled } returns loggerEnabled
    val filter = RequestLoggerFilter(config, ClientIpResolver(TrustedProxies.parse(trustedProxies)))
    val request =
      MockHttpServletRequest().apply {
        remoteAddr = peer
        addHeader("X-Forwarded-For", forwardedFor)
      }
    var seen: String? = "controller was not reached"
    val chain = FilterChain { req, _ ->
      seen = SepRequestHelper.getClientIpAddress(req as HttpServletRequest)
    }
    filter.doFilter(request, MockHttpServletResponse(), chain)
    return seen
  }

  @Test
  fun `with the request logger disabled the controller still gets the resolved address`() {
    val seen = seenByController(false, listOf(), "198.51.100.99", "203.0.113.9")
    assertEquals("198.51.100.99", seen)
  }

  @Test
  fun `with the request logger enabled the controller gets the resolved address, not the header`() {
    val seen = seenByController(true, listOf(), "198.51.100.99", "203.0.113.9")
    assertEquals("198.51.100.99", seen)
  }

  @Test
  fun `behind a trusted proxy the controller gets the client address with the logger off or on`() {
    val trusted = listOf("198.51.100.7", "10.0.0.0/8")
    assertEquals(
      "203.0.113.9",
      seenByController(false, trusted, "198.51.100.7", "6.6.6.6, 203.0.113.9, 10.0.0.1")
    )
    assertEquals(
      "203.0.113.9",
      seenByController(true, trusted, "198.51.100.7", "6.6.6.6, 203.0.113.9, 10.0.0.1")
    )
  }

  // S10LOG-21: limit is parsed from a String of at most 11 characters
  @Test
  fun `parseLimit reads an absent or empty limit as null`() {
    assertNull(SepRequestHelper.parseLimit(null))
    assertNull(SepRequestHelper.parseLimit(""))
  }

  @Test
  fun `parseLimit reads an int of up to 11 characters`() {
    assertEquals(11, "-2147483648".length)
    assertEquals(Int.MIN_VALUE, SepRequestHelper.parseLimit("-2147483648"))
    assertEquals(Int.MAX_VALUE, SepRequestHelper.parseLimit("2147483647"))
    assertEquals(5, SepRequestHelper.parseLimit("5"))
  }

  @ParameterizedTest
  @ValueSource(strings = ["123456789012", "abc", "0x10", "#10", " 5", "5 ", "2147483648", "1.5"])
  fun `parseLimit refuses a value that is too long or not an int`(value: String) {
    val ex = assertThrows<SepValidationException> { SepRequestHelper.parseLimit(value) }
    assertEquals("The \"limit\" parameter is invalid.", ex.message)
  }

  @Test
  fun `parseLimit refuses a long value without copying it`() {
    assertEquals(12, "123456789012".length)
    val value = "a".repeat(100_000)
    val ex = assertThrows<SepValidationException> { SepRequestHelper.parseLimit(value) }
    assertEquals("The \"limit\" parameter is invalid.", ex.message)
    assertNull(ex.cause)
  }

  // The bound runs before parsing: a 12-character value that parses as an int is still refused,
  // and a long run of zeros is not scanned.
  @Test
  fun `parseLimit refuses a 12-character value even when it parses as an int`() {
    assertEquals(12, "000000000005".length)
    for (value in listOf("000000000005", "0".repeat(100_000))) {
      val ex = assertThrows<SepValidationException> { SepRequestHelper.parseLimit(value) }
      assertEquals("The \"limit\" parameter is invalid.", ex.message)
    }
    assertEquals(5, SepRequestHelper.parseLimit("00000000005"))
  }

  // S10LOG-22: the flag is true only for "true" in any case
  @Test
  fun `parseFlag reads an absent or empty flag as null`() {
    assertNull(SepRequestHelper.parseFlag(null))
    assertNull(SepRequestHelper.parseFlag(""))
  }

  @ParameterizedTest
  @ValueSource(strings = ["true", "TRUE", "True", "tRuE"])
  fun `parseFlag reads true in any case`(value: String) {
    assertEquals(true, SepRequestHelper.parseFlag(value))
  }

  @ParameterizedTest
  @ValueSource(strings = ["false", "FALSE", "1", "yes", "on", "truee", "a", " true", "true "])
  fun `parseFlag reads any other value as false`(value: String) {
    assertEquals(false, SepRequestHelper.parseFlag(value))
  }

  @Test
  fun `parseFlag reads 40000 sigma characters as false in under 50 ms`() {
    val value = "\u03A3".repeat(40_000)
    SepRequestHelper.parseFlag("TRUE")
    val start = System.nanoTime()
    val result = SepRequestHelper.parseFlag(value)
    val millis = (System.nanoTime() - start) / 1_000_000
    assertFalse(result!!)
    assertTrue(millis < 50, "took $millis ms")
  }

  // S10LOG-27: a DEBUG line carries at most 256 characters of a value
  @Test
  fun `forLog keeps a value of up to 256 characters and cuts a longer one with its length`() {
    assertNull(SepRequestHelper.forLog(null))
    val exact = "b".repeat(256)
    assertEquals(exact, SepRequestHelper.forLog(exact))
    assertEquals("b".repeat(253) + "...(length=257)", SepRequestHelper.forLog("b".repeat(257)))
    assertEquals(
      "b".repeat(253) + "...(length=100000)",
      SepRequestHelper.forLog("b".repeat(100_000))
    )
  }
}
