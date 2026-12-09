package org.stellar.anchor.sep31

import java.lang.reflect.Modifier
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest
import org.stellar.anchor.util.GsonUtils

// ANCHOR-1624 (HackerOne #4265236): LOGV-03, 04, 05, 08 and the null view of LOGV-13.
class Sep31RequestLogViewTest {
  // The helper serializes with GsonUtils.builder() plus an exclusion strategy for @PII/@Secret
  // fields; the view declares none, so the plain builder writes the same text.
  private val gson = GsonUtils.builder().create()

  private val loggedFields = Sep31RequestLogView.LOGGED_FIELDS

  private fun json(request: Sep31PostTransactionRequest?): String =
    gson.toJson(Sep31RequestLogView.from(request))

  private fun controlChars(length: Int): String = String(CharArray(length) { '\u0001' })

  private fun declaredField(name: String) =
    Sep31PostTransactionRequest::class.java.getDeclaredField(name)

  private fun sepName(fieldName: String): String =
    declaredField(fieldName)
      .getAnnotation(com.google.gson.annotations.SerializedName::class.java)
      ?.value
      ?: fieldName

  private fun requestWith(fieldName: String, value: String): Sep31PostTransactionRequest {
    val request = Sep31PostTransactionRequest()
    val field = declaredField(fieldName)
    field.isAccessible = true
    field.set(request, value)
    return request
  }

  private fun shortRequest(): Sep31PostTransactionRequest {
    val request = Sep31PostTransactionRequest()
    request.amount = "100"
    request.assetCode = "USDC"
    request.assetIssuer = "GISSUER"
    request.destinationAsset = "iso4217:BRL"
    request.quoteId = "quote-1"
    request.fundingMethod = "SEPA"
    request.lang = "en"
    request.refundMemoType = "text"
    return request
  }

  @Test
  fun `test every allowlisted value of 40 characters or fewer is logged unchanged in allowlist order`() {
    assertEquals(
      """{"values":{"amount":"100","asset_code":"USDC","asset_issuer":"GISSUER",""" +
        """"destination_asset":"iso4217:BRL","quote_id":"quote-1","funding_method":"SEPA",""" +
        """"lang":"en","refund_memo_type":"text"}}""",
      json(shortRequest()),
    )
  }

  @ParameterizedTest
  @ValueSource(
    strings =
      [
        "amount",
        "assetCode",
        "assetIssuer",
        "destinationAsset",
        "quoteId",
        "fundingMethod",
        "lang",
        "refundMemoType",
      ]
  )
  fun `test an allowlisted value of 201 characters is cut to 200 characters and its length`(
    fieldName: String
  ) {
    val value = "a".repeat(201)
    assertEquals(201, value.length)

    assertEquals(
      """{"values":{"${sepName(fieldName)}":"${"a".repeat(200)}...(length 201)"}}""",
      json(requestWith(fieldName, value)),
    )
  }

  @ParameterizedTest
  @ValueSource(
    strings =
      [
        "amount",
        "assetCode",
        "assetIssuer",
        "destinationAsset",
        "quoteId",
        "fundingMethod",
        "lang",
        "refundMemoType",
      ]
  )
  fun `test an allowlisted value of exactly 200 characters is logged unchanged`(fieldName: String) {
    val value = "b".repeat(200)
    assertEquals(200, value.length)

    assertEquals(
      """{"values":{"${sepName(fieldName)}":"$value"}}""",
      json(requestWith(fieldName, value)),
    )
  }

  @Test
  fun `test the reporter value is cut to 200 characters and its length`() {
    val value = controlChars(1_047_000)
    assertEquals(1_047_000, value.length)

    val written = json(requestWith("destinationAsset", value))

    assertEquals(
      """{"values":{"destination_asset":"${"\\u0001".repeat(200)}...(length 1047000)"}}""",
      written,
    )
  }

  @Test
  fun `test a null value is omitted and an empty string is kept`() {
    val request = Sep31PostTransactionRequest()
    request.amount = ""
    request.assetCode = "USDC"

    assertEquals("""{"values":{"amount":"","asset_code":"USDC"}}""", json(request))
  }

  @Test
  fun `test a null request gives an empty view`() {
    assertEquals("""{"values":{}}""", json(null))
  }

  @Test
  fun `test a control character value of 200 characters is bounded to 1200 escaped characters`() {
    val value = controlChars(200)
    assertEquals(200, value.length)

    val written = json(requestWith("amount", value))

    assertEquals("""{"values":{"amount":"${"\\u0001".repeat(200)}"}}""", written)
    assertEquals(1200, "\\u0001".repeat(200).length)
  }

  @Test
  fun `test a reporter value in every allowlisted field stays under 12000 characters`() {
    val value = controlChars(1_047_000)
    val request = Sep31PostTransactionRequest()
    request.amount = value
    request.assetCode = value
    request.assetIssuer = value
    request.destinationAsset = value
    request.quoteId = value
    request.fundingMethod = value
    request.lang = value
    request.refundMemoType = value

    val written = json(request)

    assertTrue(written.length < 12_000, "view is ${written.length} characters")
    assertEquals(8, Regex("\\.\\.\\.\\(length 1047000\\)").findAll(written).count())
  }

  @Test
  fun `test sender_id receiver_id and refund_memo never reach the view`() {
    val request = shortRequest()
    request.senderId = "SENDER-SENTINEL-7f3a"
    request.receiverId = "RECEIVER-SENTINEL-91c2"
    request.refundMemo = "MEMO-SENTINEL-55d0"

    val written = json(request)

    assertFalse(written.contains("SENDER-SENTINEL-7f3a"))
    assertFalse(written.contains("RECEIVER-SENTINEL-91c2"))
    assertFalse(written.contains("MEMO-SENTINEL-55d0"))
    assertFalse(written.contains("sender_id"))
    assertFalse(written.contains("receiver_id"))
    assertFalse(written.contains("refund_memo\""))
  }

  @Test
  fun `test every declared field of the request is either logged or excluded`() {
    val declared =
      Sep31PostTransactionRequest::class
        .java
        .declaredFields
        .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
        .map { it.name }
        .toSet()
    assertTrue(declared.isNotEmpty())

    assertTrue(
      loggedFields.intersect(Sep31RequestLogView.EXCLUDED_FIELDS).isEmpty(),
      "a field is both logged and excluded",
    )
    assertEquals(
      declared,
      loggedFields + Sep31RequestLogView.EXCLUDED_FIELDS,
      "a field of Sep31PostTransactionRequest is neither in LOGGED_FIELDS nor in EXCLUDED_FIELDS",
    )
  }

  @Test
  fun `test every logged field produces a key in the view`() {
    assertEquals(8, loggedFields.size)
    for (fieldName in loggedFields) {
      val written = json(requestWith(fieldName, "v-$fieldName"))
      assertEquals("""{"values":{"${sepName(fieldName)}":"v-$fieldName"}}""", written)
    }
  }
}
