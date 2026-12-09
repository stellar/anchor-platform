package org.stellar.anchor.platform.controller.sep

import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.stellar.anchor.api.exception.SepNotFoundException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep24.Sep24Service
import org.stellar.anchor.util.GsonUtils

/**
 * HackerOne #4265645 / ANCHOR-1628: the SEP-24 controller has its own validation handler, so the
 * answer cap must hold there too. The handler is package-private, hence this test's package.
 */
class Sep24ControllerHandlerTest {
  private val controller =
    Sep24Controller(mockk<Sep24Service>(), mockk<TransactionCreationRateLimiter>())

  // The production message formats that repeat a request value, with the text before the value.
  private val shapes: List<Pair<String, (String) -> String>> =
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

  @Test
  fun `handleValidation bounds each message that repeats a million-character value`() {
    for (fill in listOf("\u0001", "A")) {
      val value = fill.repeat(1_000_000)
      assertEquals(1_000_000, value.length)
      for ((prefix, format) in shapes) {
        val response = controller.handleValidation(SepValidationException(format(value)))

        assertTrue(response.error.startsWith(prefix), "prefix of $prefix")
        assertEquals(1000, response.error.length, prefix)
        val bytes = GsonUtils.getInstance().toJson(response).toByteArray().size
        assertTrue(bytes <= 6100, "$prefix answered $bytes bytes")
      }
    }
  }

  @Test
  fun `handleNotFound bounds a message that repeats a million-character value`() {
    val value = "\u0001".repeat(1_000_000)

    val response = controller.handleNotFound(SepNotFoundException("transaction $value not found"))

    assertTrue(response.error.startsWith("transaction "))
    assertEquals(1000, response.error.length)
  }

  @Test
  fun `handleValidation keeps a message of 200 characters unchanged`() {
    val message = "invalid paging_id field: " + "p".repeat(175)
    assertEquals(200, message.length)

    assertEquals(message, controller.handleValidation(SepValidationException(message)).error)
  }
}
