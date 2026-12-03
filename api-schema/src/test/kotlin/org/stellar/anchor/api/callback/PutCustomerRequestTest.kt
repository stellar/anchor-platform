package org.stellar.anchor.api.callback

import com.google.gson.annotations.SerializedName
import java.lang.management.ManagementFactory
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest

class PutCustomerRequestTest {
  private val photoFields =
    listOf(
      "photo_id_front",
      "photo_id_back",
      "notary_approval_of_photo_id",
      "photo_proof_residence",
      "photo_proof_of_income",
      "proof_of_liveness",
    )

  private fun serializedName(field: Field): String =
    field.getAnnotation(SerializedName::class.java)?.value ?: field.name

  /** Instance fields of the class and of its superclasses, keyed by serialized name. */
  private fun fieldsByName(type: Class<*>): Map<String, Field> {
    val fields = linkedMapOf<String, Field>()
    var current: Class<*>? = type
    while (current != null && current != Any::class.java) {
      current.declaredFields
        .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
        .forEach {
          it.isAccessible = true
          fields[serializedName(it)] = it
        }
      current = current.superclass
    }
    return fields
  }

  private val sourceFields = fieldsByName(Sep12PutCustomerRequest::class.java)
  private val targetFields = fieldsByName(PutCustomerRequest::class.java)

  /** A value that differs per field and holds characters JSON escapes. */
  private fun valueFor(name: String, field: Field): Any =
    when (field.type) {
      String::class.java -> "value of $name \" < & é \\ /"
      ByteArray::class.java -> ByteArray(10) { (name.hashCode() + it).toByte() }
      else -> fail("unsupported field type ${field.type} for $name: extend this test")
    }

  private fun newSource(values: Map<String, Any>): Sep12PutCustomerRequest {
    val request = Sep12PutCustomerRequest.builder().build()
    values.forEach { (name, value) -> sourceFields.getValue(name).set(request, value) }
    return request
  }

  private fun assertSameValue(name: String, expected: Any?, actual: Any?) {
    if (expected is ByteArray) {
      assertNotNull(actual, name)
      assertArrayEquals(expected, actual as ByteArray, name)
    } else {
      assertEquals(expected, actual, name)
    }
  }

  @Test
  fun `every field of Sep12PutCustomerRequest has a field of the same name and type in PutCustomerRequest`() {
    // PCOPY-09
    assertTrue(sourceFields.isNotEmpty())
    sourceFields.forEach { (name, field) ->
      val target = targetFields[name]
      assertNotNull(target, "PutCustomerRequest has no field with the serialized name $name")
      assertEquals(field.type, target!!.type, name)
    }
  }

  @Test
  fun `from copies every field to the field of the same serialized name`() {
    // PCOPY-06, PCOPY-10
    val values = sourceFields.mapValues { (name, field) -> valueFor(name, field) }

    val copy = PutCustomerRequest.from(newSource(values))

    values.forEach { (name, expected) ->
      assertSameValue(name, expected, targetFields.getValue(name).get(copy))
    }
  }

  @Test
  fun `from leaves a null field null and copies the base-class fields alone`() {
    // PCOPY-07 and the base-fields-only edge case
    val base = listOf("id", "account", "memo", "memo_type", "transaction_id", "type")
    val values = base.associateWith { valueFor(it, sourceFields.getValue(it)) }

    val copy = PutCustomerRequest.from(newSource(values))

    targetFields.forEach { (name, field) ->
      if (name in base) assertSameValue(name, values.getValue(name), field.get(copy))
      else assertNull(field.get(copy), name)
    }
  }

  @Test
  fun `from returns the six photo arrays with exactly the source contents`() {
    // PCOPY-03
    val photos =
      photoFields.mapIndexed { i, name -> name to ByteArray(100 + i) { (i * 31 + it).toByte() } }
    val copy = PutCustomerRequest.from(newSource(photos.toMap()))

    photos.forEach { (name, bytes) ->
      assertArrayEquals(bytes, targetFields.getValue(name).get(copy) as ByteArray, name)
    }
    assertArrayEquals(photos[0].second, copy.photoIdFront)
    assertArrayEquals(photos[1].second, copy.photoIdBack)
    assertArrayEquals(photos[2].second, copy.notaryApprovalOfPhotoId)
    assertArrayEquals(photos[3].second, copy.photoProofResidence)
    assertArrayEquals(photos[4].second, copy.photoProofOfIncome)
    assertArrayEquals(photos[5].second, copy.proofOfLiveness)
  }

  @Test
  fun `from keeps an empty photo array empty and not null`() {
    // PCOPY-04
    val copy = PutCustomerRequest.from(newSource(mapOf("photo_id_front" to ByteArray(0))))

    assertNotNull(copy.photoIdFront)
    assertEquals(0, copy.photoIdFront.size)
    assertNull(copy.photoIdBack)
  }

  @Test
  fun `from called twice returns equal copies and leaves the source request unchanged`() {
    // edge case: the same request copied twice
    val values = sourceFields.mapValues { (name, field) -> valueFor(name, field) }
    val snapshot =
      values.mapValues { (_, value) -> if (value is ByteArray) value.clone() else value }
    val source = newSource(values)

    val first = PutCustomerRequest.from(source)
    val second = PutCustomerRequest.from(source)

    assertEquals(first, second)
    snapshot.forEach { (name, expected) ->
      assertSameValue(name, expected, targetFields.getValue(name).get(first))
      assertSameValue(name, expected, targetFields.getValue(name).get(second))
      assertSameValue(name, expected, sourceFields.getValue(name).get(source))
    }
  }

  /** Bytes allocated on the calling thread by [block], after one warm-up call. */
  private fun allocatedBy(warmUp: () -> Unit, block: () -> Unit): Long {
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    assumeTrue(threads.isThreadAllocatedMemorySupported)
    threads.isThreadAllocatedMemoryEnabled = true
    warmUp()
    val id = Thread.currentThread().id
    val before = threads.getThreadAllocatedBytes(id)
    block()
    return threads.getThreadAllocatedBytes(id) - before
  }

  @Test
  fun `from allocates less than 1 MiB for a 1000000-byte photo`() {
    // PCOPY-01 (88.4 MiB with the JSON round trip)
    val photo = ByteArray(1_000_000) { it.toByte() }
    val source = newSource(mapOf("photo_id_front" to photo))
    val small = newSource(mapOf("photo_id_front" to ByteArray(1)))

    val allocated =
      allocatedBy({ PutCustomerRequest.from(small) }) { PutCustomerRequest.from(source) }

    assertTrue(allocated < ONE_MIB, "allocated $allocated bytes for a 1,000,000-byte photo")
  }

  @Test
  fun `from allocates less than 1 MiB for six photos that total the body cap`() {
    // PCOPY-02
    val photos = photoFields.associateWith { ByteArray(174_762) { i -> i.toByte() } }
    val source = newSource(photos)
    val small = newSource(mapOf("photo_id_front" to ByteArray(1)))
    assertEquals(1_048_572, photos.values.sumOf { it.size })

    val allocated =
      allocatedBy({ PutCustomerRequest.from(small) }) { PutCustomerRequest.from(source) }

    assertTrue(allocated < ONE_MIB, "allocated $allocated bytes for six photos of 174,762 bytes")
  }

  @Test
  fun `from returns null for a null request`() {
    // PCOPY-08
    assertNull(PutCustomerRequest.from(null))
  }

  private companion object {
    const val ONE_MIB = 1024L * 1024L
  }
}
