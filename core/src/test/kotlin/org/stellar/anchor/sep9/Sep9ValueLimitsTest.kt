package org.stellar.anchor.sep9

import io.mockk.every
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.sep.sep12.Sep12CustomerRequestBase
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest
import org.stellar.anchor.util.Log

@ExtendWith(LockAndMockTest::class)
internal class Sep9ValueLimitsTest {
  companion object {
    /** Every String field of the SEP-12 request and its superclass, with its wire name. */
    @JvmStatic
    fun sep12StringFields(): List<Pair<Field, String>> =
      listOf(Sep12PutCustomerRequest::class.java, Sep12CustomerRequestBase::class.java)
        .flatMap { it.declaredFields.toList() }
        .filter { it.type == String::class.java && !Modifier.isStatic(it.modifiers) }
        .map {
          it to
            (it.getAnnotation(com.google.gson.annotations.SerializedName::class.java)?.value
              ?: it.name)
        }

    @JvmStatic fun sep9Keys(): List<String> = Sep9Fields.SEP_9_FIELDS
  }

  private fun requestWith(field: Field, value: String): Sep12PutCustomerRequest {
    val request = Sep12PutCustomerRequest.builder().build()
    field.isAccessible = true
    field.set(request, value)
    return request
  }

  @Test
  fun `a SEP-9 value of exactly 1024 characters is accepted`() {
    assertDoesNotThrow { Sep9ValueLimits.check(mapOf("first_name" to "a".repeat(1024))) }
  }

  @Test
  fun `a SEP-9 value of 1025 characters is refused naming the key`() {
    val ex =
      assertThrows<SepValidationException> {
        Sep9ValueLimits.check(mapOf("first_name" to "a".repeat(1025)))
      }
    assertEquals("first_name exceeds 1024 characters", ex.message)
  }

  @ParameterizedTest
  @MethodSource("sep9Keys")
  fun `every SEP-9 key is checked at 1024 and 1025 characters`(key: String) {
    assertDoesNotThrow { Sep9ValueLimits.check(mapOf(key to "a".repeat(1024))) }
    val ex =
      assertThrows<SepValidationException> { Sep9ValueLimits.check(mapOf(key to "a".repeat(1025))) }
    assertEquals("$key exceeds 1024 characters", ex.message)
  }

  @Test
  fun `a 1 MiB value of control characters is refused with a small allocation`() {
    val bean = java.lang.management.ManagementFactory.getThreadMXBean()
    val sun = bean as? com.sun.management.ThreadMXBean
    org.junit.jupiter.api.Assumptions.assumeTrue(
      sun != null && sun.isThreadAllocatedMemorySupported
    )
    val values = mapOf("first_name" to "\u0001".repeat(1_048_576))
    val before = sun!!.getThreadAllocatedBytes(Thread.currentThread().id)
    assertThrows<SepValidationException> { Sep9ValueLimits.check(values) }
    val after = sun.getThreadAllocatedBytes(Thread.currentThread().id)
    assertTrue(after - before < 1_048_576, "allocated ${after - before} bytes")
  }

  @Test
  fun `an empty value, a null map and an empty map are accepted`() {
    assertDoesNotThrow { Sep9ValueLimits.check(mapOf("first_name" to "")) }
    assertDoesNotThrow { Sep9ValueLimits.check(null as Map<String, String>?) }
    assertDoesNotThrow { Sep9ValueLimits.check(emptyMap<String, String>()) }
    assertDoesNotThrow { Sep9ValueLimits.check(null as Sep12PutCustomerRequest?) }
  }

  @Test
  fun `the SEP-12 field list found by reflection includes the known fields`() {
    val names = sep12StringFields().map { it.second }
    assertTrue(
      names.containsAll(
        listOf("first_name", "bank_account_number", "memo", "type", "id", "account", "city")
      )
    )
  }

  @ParameterizedTest
  @MethodSource("sep12StringFields")
  fun `every String field of the SEP-12 request is checked at 1024 and 1025 characters`(
    entry: Pair<Field, String>
  ) {
    val (field, name) = entry
    assertDoesNotThrow { Sep9ValueLimits.check(requestWith(field, "a".repeat(1024))) }
    val ex =
      assertThrows<SepValidationException> {
        Sep9ValueLimits.check(requestWith(field, "a".repeat(1025)))
      }
    assertEquals("$name exceeds 1024 characters", ex.message)
  }

  @Test
  fun `a binary field of 100 KiB is not checked`() {
    val request = Sep12PutCustomerRequest.builder().build()
    request.photoIdFront = ByteArray(100 * 1024)
    request.firstName = "John"
    assertDoesNotThrow { Sep9ValueLimits.check(request) }
  }

  @Test
  fun `the message never repeats the value`() {
    val ex =
      assertThrows<SepValidationException> {
        Sep9ValueLimits.check(mapOf("first_name" to "SECRET" + "a".repeat(1025)))
      }
    assertFalse(ex.message!!.contains("SECRET"))
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `the refusal log names the key and the length, never the value`() {
    val logged = mutableListOf<List<Any?>>()
    every { Log.infoF(any(), *anyVararg()) } answers
      {
        @Suppress("UNCHECKED_CAST") logged.add((args[1] as Array<Any?>).toList())
      }
    val value = "SECRETVALUE" + "a".repeat(1014) // 1025 characters
    assertThrows<SepValidationException> { Sep9ValueLimits.check(mapOf("first_name" to value)) }
    assertEquals(listOf("first_name", 1025, 1024), logged.single())
    assertFalse(logged.flatten().any { it.toString().contains("SECRETVALUE") })
  }
}
