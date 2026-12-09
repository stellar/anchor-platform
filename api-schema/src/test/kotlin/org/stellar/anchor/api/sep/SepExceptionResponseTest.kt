package org.stellar.anchor.api.sep

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.stellar.anchor.util.GsonUtils

class SepExceptionResponseTest {
  @Test
  fun `a short message is kept unchanged`() {
    assertEquals("forbidden", SepExceptionResponse("forbidden").error)
  }

  @Test
  fun `a null message leaves error null`() {
    assertNull(SepExceptionResponse(null).error)
  }

  @Test
  fun `a message of exactly 1000 characters is kept unchanged`() {
    val message = "m".repeat(1000)
    assertEquals(1000, message.length)

    val error = SepExceptionResponse(message).error

    assertEquals(message, error)
    assertTrue(!error.endsWith("..."))
  }

  @Test
  fun `a message of 1001 characters is cut to 997 characters and an ellipsis`() {
    val message = (0 until 1001).joinToString("") { ('a' + it % 26).toString() }
    assertEquals(1001, message.length)

    val error = SepExceptionResponse(message).error

    assertEquals(1000, error.length)
    assertEquals(message.take(997) + "...", error)
  }

  @Test
  fun `a message of one million characters is cut to 1000 characters`() {
    val message = "invalid paging_id field: " + "\u0001".repeat(1_000_000)
    assertEquals(1_000_025, message.length)

    val error = SepExceptionResponse(message).error

    assertEquals(1000, error.length)
    assertEquals(message.take(997) + "...", error)
  }

  @Test
  fun `the worst serialized answer for one million control characters is at most 6100 bytes`() {
    val response = SepExceptionResponse("\u0001".repeat(1_000_000))

    val json = GsonUtils.getInstance().toJson(response)

    assertTrue(json.toByteArray().size <= 6100, "the answer is ${json.length} bytes")
  }
}
