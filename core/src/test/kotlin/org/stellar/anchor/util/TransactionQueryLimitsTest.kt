package org.stellar.anchor.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TransactionQueryLimitsTest {
  @Test
  fun `the cursor bound is 255`() {
    assertEquals(255, TransactionQueryLimits.MAX_CURSOR_PARAM_LENGTH)
  }

  @Test
  fun `a list request returns at most 100 rows and a request without limit returns 100`() {
    assertEquals(100, TransactionQueryLimits.DEFAULT_LIMIT)
    assertEquals(100, TransactionQueryLimits.MAX_LIMIT)
  }

  @Test
  fun `null and empty values do not exceed the cursor limit`() {
    assertFalse(TransactionQueryLimits.exceedsCursorLimit(null))
    assertFalse(TransactionQueryLimits.exceedsCursorLimit(""))
  }

  @Test
  fun `a value of exactly 255 characters does not exceed the cursor limit`() {
    val value = "a".repeat(255)
    assertEquals(255, value.length)
    assertFalse(TransactionQueryLimits.exceedsCursorLimit(value))
  }

  @Test
  fun `a value of 256 characters exceeds the cursor limit`() {
    val value = "a".repeat(256)
    assertEquals(256, value.length)
    assertTrue(TransactionQueryLimits.exceedsCursorLimit(value))
  }

  @Test
  fun `a value of one million control characters exceeds the cursor limit`() {
    val value = "\u0001".repeat(1_000_000)
    assertEquals(1_000_000, value.length)
    assertTrue(TransactionQueryLimits.exceedsCursorLimit(value))
  }
}
