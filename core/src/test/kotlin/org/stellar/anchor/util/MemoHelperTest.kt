package org.stellar.anchor.util

import java.time.Duration
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.stellar.anchor.api.exception.SepException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.util.MemoHelper.*
import org.stellar.sdk.MemoHash
import org.stellar.sdk.MemoId
import org.stellar.sdk.MemoReturnHash
import org.stellar.sdk.MemoText
import org.stellar.sdk.xdr.MemoType.*

private const val MEMO_VALUE_1 = "edb2690440c820de8df242beb313d8ec48cf628ac1e6804939e94c1c2f511ba0"
private const val MEMO_VALUE_2 = "12345678901234567890123456789012"
private const val MEMO_VALUE_HASH_2 =
  "3132333435363738393031323334353637383930313233343536373839303132"

internal class MemoHelperTest {
  @Test
  fun `Test makeMemo error`() {
    assertThrows<SepValidationException> { makeMemo("memo", "bad_type") }
    assertThrows<SepValidationException> { makeMemo("bad_number", "id") }
    assertThrows<IllegalArgumentException> { makeMemo("bad_hash", "hash") }
    assertThrows<SepException> { makeMemo("none", "none") }
    assertThrows<SepException> { makeMemo("return", "return") }
    assertThrows<SepException> { makeMemo("none", MEMO_NONE) }
  }

  @Test
  fun `test memo hash conversion`() {
    val wantHex = "39623738663066612d393366392d343139382d386439332d6537366664303834"
    val gotHex = convertBase64ToHex("OWI3OGYwZmEtOTNmOS00MTk4LThkOTMtZTc2ZmQwODQ=")
    assertEquals(wantHex, gotHex)

    val wantBase64 = "OWI3OGYwZmEtOTNmOS00MTk4LThkOTMtZTc2ZmQwODQ="
    val gotBase64 =
      convertHexToBase64("39623738663066612d393366392d343139382d386439332d6537366664303834")
    assertEquals(wantBase64, gotBase64)
  }

  @Test
  fun `test memoAsString with different memo type`() {
    assertEquals("1234", memoAsString(makeMemo("1234", MEMO_ID)))
    assertEquals("TEXT_1234", memoAsString(makeMemo("TEXT_1234", MEMO_TEXT)))
    assertEquals(MEMO_VALUE_1, memoAsString(MemoHash(MEMO_VALUE_1)))
    assertEquals(MEMO_VALUE_1, memoAsString(MemoReturnHash(MEMO_VALUE_1)))

    assertEquals(
      MEMO_VALUE_HASH_2,
      memoAsString(
        makeMemo(Base64.getEncoder().encodeToString(MEMO_VALUE_2.encodeToByteArray()), MEMO_HASH)
      )
    )

    assertEquals(
      MEMO_VALUE_HASH_2,
      memoAsString(
        makeMemo(Base64.getEncoder().encodeToString(MEMO_VALUE_2.encodeToByteArray()), MEMO_RETURN)
      )
    )
  }

  @Test
  fun `test makeMemoId with valid uint64 values`() {
    // Small value - should not throw
    makeMemoId("1234")

    // Max signed long - should not throw
    makeMemoId("9223372036854775807")

    // Above signed long max (valid uint64)
    makeMemoId("11872666534918305457")

    // Max uint64 - should not throw
    makeMemoId("18446744073709551615")
  }

  @Test
  fun `test makeMemo rejects invalid memo id values`() {
    assertThrows<SepValidationException> { makeMemo("-1", "id") }
    assertThrows<SepValidationException> { makeMemo("18446744073709551616", "id") }
    assertThrows<SepValidationException> { makeMemo("abc", "id") }
  }

  @Test
  fun `test makeMemoId rejects memo ids longer than 20 digits`() {
    assertThrows<NumberFormatException> { makeMemoId("0" + "18446744073709551615") }
    assertThrows<NumberFormatException> { makeMemoId("9".repeat(21)) }
    assertThrows<NumberFormatException> { makeMemoId(null) }
  }

  @Test
  fun `test makeMemo rejects a 1MB memo id without parsing it`() {
    val huge = "9".repeat(1_000_000)
    assertTimeoutPreemptively(Duration.ofSeconds(1)) {
      repeat(100) { assertThrows<SepValidationException> { makeMemo(huge, "id") } }
    }
  }

  @Test
  fun `test makeMemo does not echo an oversized memo in the error`() {
    val ex = assertThrows<SepValidationException> { makeMemo("9".repeat(1_000_000), "id") }
    assertTrue(ex.message!!.length < 200)
    assertTrue(ex.message!!.startsWith("Invalid memo ${"9".repeat(64)}... of type: MEMO_ID"))
  }

  @Test
  fun `test xdrMemoToString round-trip with uint64 memo ids`() {
    // Round-trip: makeMemoId -> toXdr -> xdrMemoToString should preserve the original value
    val testValues =
      listOf("1234", "9223372036854775807", "11872666534918305457", "18446744073709551615")
    for (value in testValues) {
      val memo = makeMemoId(value)
      val xdr = toXdr(memo)
      assertEquals(value, xdrMemoToString(xdr))
    }
  }

  @Test
  fun `test xdrMemoToString with null and none`() {
    assertEquals(null, xdrMemoToString(null))
    val noneMemo = toXdr(null)
    assertEquals(null, xdrMemoToString(noneMemo))
  }

  private fun xdrHashMemo(type: org.stellar.sdk.xdr.MemoType, bytes: ByteArray?) =
    org.stellar.sdk.xdr.Memo().apply {
      discriminant = type
      if (bytes != null) {
        if (type == MEMO_HASH) hash = org.stellar.sdk.xdr.Hash(bytes)
        else retHash = org.stellar.sdk.xdr.Hash(bytes)
      }
    }

  @Test
  fun `test xdrMemoToString reads the return hash of a RETURN memo`() {
    // HackerOne #4298194: the same 32 bytes as a HASH and as a RETURN memo give the same value.
    val bytes = ByteArray(32) { 7 }
    val expected = Base64.getEncoder().encodeToString(bytes)

    assertEquals(expected, xdrMemoToString(xdrHashMemo(MEMO_HASH, bytes)))
    assertEquals(expected, xdrMemoToString(xdrHashMemo(MEMO_RETURN, bytes)))
  }

  @Test
  fun `test xdrMemoToString returns null for a hash or RETURN memo without its bytes`() {
    assertEquals(null, xdrMemoToString(xdrHashMemo(MEMO_HASH, null)))
    assertEquals(null, xdrMemoToString(xdrHashMemo(MEMO_RETURN, null)))
  }

  @Test
  fun `test toXdr()`() {
    val memoId: MemoId = makeMemo("123", MEMO_ID) as MemoId
    assertEquals("123", "${toXdr(memoId).id.uint64.number}")

    val memoText: MemoText = makeMemo("memo text", MEMO_TEXT) as MemoText
    assertEquals("memo text", "${toXdr(memoText).text}")
  }
}
