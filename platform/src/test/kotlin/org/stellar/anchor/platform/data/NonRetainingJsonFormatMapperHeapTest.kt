package org.stellar.anchor.platform.data

import io.mockk.every
import io.mockk.mockk
import org.hibernate.type.descriptor.WrapperOptions
import org.hibernate.type.descriptor.java.JavaType
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * ANCHOR-1604 (HackerOne #4252491), MAP-02: parsing documents whose property names are new and
 * 100,000 characters long, and then reading the same documents again as stored rows are read after
 * a restart, must not grow the live heap. With Jackson's default name table the first pass alone
 * keeps about 100 MiB; the bound is 20 MiB.
 */
class NonRetainingJsonFormatMapperHeapTest {
  private val mapper = NonRetainingJsonFormatMapper()
  private val options = mockk<WrapperOptions>(relaxed = true)
  private val mapType: JavaType<Any> =
    mockk<JavaType<Any>> {
      every { javaType } returns
        JdbcSep31Transaction::class.java.getDeclaredField("fields").genericType
    }

  private val documents = 200
  private val namesPerDocument = 5
  private val nameLength = 100_000
  private val boundMiB = 20.0

  private fun document(index: Int): String {
    val sb = StringBuilder("{")
    for (k in 0 until namesPerDocument) {
      if (k > 0) sb.append(',')
      val id = (index * namesPerDocument + k + 1).toString(36)
      sb.append('"').append(id).append("n".repeat(nameLength - id.length)).append("\":\"v\"")
    }
    return sb.append('}').toString()
  }

  private fun parseAll() {
    for (d in 0 until documents) {
      mapper.fromString(document(d), mapType, options)
    }
  }

  private fun liveMiB(): Double {
    repeat(3) { System.gc() }
    Thread.sleep(200)
    val rt = Runtime.getRuntime()
    return (rt.totalMemory() - rt.freeMemory()) / 1048576.0
  }

  @Test
  fun `new long property names, then the same documents again, leave the heap flat`() {
    val baseline = liveMiB()

    parseAll()
    val afterFirstPass = liveMiB()
    parseAll()
    val afterSecondPass = liveMiB()

    assertTrue(
      afterFirstPass - baseline < boundMiB,
      "first pass kept %.1f MiB (baseline %.1f, after %.1f)".format(
        afterFirstPass - baseline,
        baseline,
        afterFirstPass
      )
    )
    assertTrue(
      afterSecondPass - baseline < boundMiB,
      "re-reading kept %.1f MiB (baseline %.1f, after %.1f)".format(
        afterSecondPass - baseline,
        baseline,
        afterSecondPass
      )
    )
  }
}
