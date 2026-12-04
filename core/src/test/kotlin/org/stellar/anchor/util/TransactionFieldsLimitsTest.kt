package org.stellar.anchor.util

import io.mockk.every
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.exception.BadRequestException

@ExtendWith(LockAndMockTest::class)
internal class TransactionFieldsLimitsTest {
  private fun check(fields: Map<String, String?>?) {
    @Suppress("UNCHECKED_CAST")
    TransactionFieldsLimits.check("fields.transaction", fields as Map<String, String>?)
  }

  @Test
  fun `a value of exactly 1024 characters is accepted`() {
    assertDoesNotThrow { check(mapOf("bank_account_number" to "a".repeat(1024))) }
  }

  @Test
  fun `a value of 1025 characters is refused with the value message`() {
    val ex =
      assertThrows<BadRequestException> { check(mapOf("bank_account_number" to "a".repeat(1025))) }
    assertEquals(
      "fields.transaction value for [bank_account_number] exceeds 1024 characters",
      ex.message,
    )
  }

  @Test
  fun `keys and values adding up to exactly 8192 characters are accepted`() {
    // 8 entries of a 4-character key and a 1020-character value: 8 x 1024 = 8192.
    val fields = (0 until 8).associate { "k%03d".format(it) to "a".repeat(1020) }
    assertDoesNotThrow { check(fields) }
  }

  @Test
  fun `keys and values adding up to 8193 characters are refused with the total message`() {
    // The same 8192 characters plus one more key of 1 character with an empty value.
    val fields = LinkedHashMap<String, String>()
    (0 until 8).forEach { fields["k%03d".format(it)] = "a".repeat(1020) }
    fields["x"] = ""
    val ex = assertThrows<BadRequestException> { check(fields) }
    assertEquals("fields.transaction exceeds 8192 characters in total", ex.message)
  }

  @Test
  fun `the key length counts toward the total`() {
    // A single entry whose value is in bounds but whose key takes it over 8192.
    val ex = assertThrows<BadRequestException> { check(mapOf("k".repeat(8000) to "a".repeat(193))) }
    assertEquals("fields.transaction exceeds 8192 characters in total", ex.message)
  }

  @Test
  fun `1 MiB of short keys with short values is refused with the total message`() {
    val fields = LinkedHashMap<String, String>()
    var i = 0
    while (fields.size * 20 < 1_048_576) fields["k%09d".format(i++)] = "v".repeat(10)
    val ex = assertThrows<BadRequestException> { check(fields) }
    assertEquals("fields.transaction exceeds 8192 characters in total", ex.message)
  }

  @Test
  fun `a refused key longer than 64 characters is echoed as its first 64 characters and dots`() {
    val key = "k".repeat(64) + "TAIL"
    val ex = assertThrows<BadRequestException> { check(mapOf(key to "a".repeat(1025))) }
    assertEquals(
      "fields.transaction value for [${"k".repeat(64)}...] exceeds 1024 characters",
      ex.message,
    )
  }

  @Test
  fun `the message never repeats the value`() {
    val value = "SECRET" + "a".repeat(1025)
    val ex = assertThrows<BadRequestException> { check(mapOf("f" to value)) }
    assertEquals(false, ex.message!!.contains("SECRET"))
  }

  @Test
  fun `the name given by the caller is used in the message`() {
    val ex =
      assertThrows<BadRequestException> {
        TransactionFieldsLimits.check("transaction", mapOf("f" to "a".repeat(1025)))
      }
    assertEquals("transaction value for [f] exceeds 1024 characters", ex.message)
  }

  @Test
  fun `entries are checked in order and the first limit crossed is the one reported`() {
    // 8 x 1024 = 8192, then a key of 1 character crosses the total before its 1025-character value
    // could be reported as too long.
    val fields = LinkedHashMap<String, String>()
    (0 until 8).forEach { fields["k%03d".format(it)] = "a".repeat(1020) }
    fields["x"] = "a".repeat(1025)
    val ex = assertThrows<BadRequestException> { check(fields) }
    assertEquals("fields.transaction value for [x] exceeds 1024 characters", ex.message)

    val crossing = LinkedHashMap<String, String>()
    (0 until 8).forEach { crossing["k%03d".format(it)] = "a".repeat(1020) }
    crossing["y"] = "a"
    crossing["z"] = "a".repeat(1025)
    val ex2 = assertThrows<BadRequestException> { check(crossing) }
    assertEquals("fields.transaction exceeds 8192 characters in total", ex2.message)
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `the refusal log names the cut key and the lengths, never the value`() {
    val logged = mutableListOf<List<Any?>>()
    every { Log.infoF(any(), *anyVararg()) } answers
      {
        @Suppress("UNCHECKED_CAST") logged.add((args[1] as Array<Any?>).toList())
      }
    val longKey = "k".repeat(64) + "TAIL"
    val cutKey = "k".repeat(64) + "..."

    val value = "SECRETVALUE" + "a".repeat(1014) // 1025 characters
    assertThrows<BadRequestException> { check(mapOf(longKey to value)) }
    assertEquals(listOf("fields.transaction", cutKey, 1025, 1024, 68L + 1025L), logged.single())

    logged.clear()
    val total = LinkedHashMap<String, String>()
    (0 until 8).forEach { total["k%03d".format(it)] = "SECRETVALUE" + "a".repeat(1009) }
    total[longKey] = "SECRETVALUE"
    assertThrows<BadRequestException> { check(total) }
    assertEquals(
      listOf("fields.transaction", 8192L + 68L + 11L, cutKey, 11, 8192),
      logged.single(),
    )
    assertFalse(logged.flatten().any { it.toString().contains("SECRETVALUE") })
  }

  @Test
  fun `a null map, a null value and an empty map are accepted`() {
    assertDoesNotThrow { check(null) }
    assertDoesNotThrow { check(mapOf("f" to null)) }
    assertDoesNotThrow { check(emptyMap()) }
  }
}
