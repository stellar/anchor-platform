package org.stellar.anchor.platform.data

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import jakarta.persistence.Entity
import jakarta.persistence.MappedSuperclass
import java.lang.reflect.Field
import java.lang.reflect.Type
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.hibernate.type.descriptor.WrapperOptions
import org.hibernate.type.descriptor.java.JavaType
import org.hibernate.type.format.jackson.JacksonJsonFormatMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.type.filter.AnnotationTypeFilter

/**
 * ANCHOR-1604 (HackerOne #4252491): Hibernate's JSON mapper must parse every JSON column without
 * keeping property names, and must otherwise behave as Hibernate's own default does.
 */
class NonRetainingJsonFormatMapperTest {
  private val ours = NonRetainingJsonFormatMapper()
  private val hibernateDefault = JacksonJsonFormatMapper()
  private val options = mockk<WrapperOptions>(relaxed = true)

  private fun javaTypeOf(type: Type): JavaType<Any> =
    mockk<JavaType<Any>> { every { javaType } returns type }

  /** MAP-01: the factory behind the mapper has canonicalization of field names turned off. */
  @Test
  fun `the object mapper's factory does not canonicalize field names`() {
    val factory: JsonFactory = NonRetainingJsonFormatMapper.newObjectMapper().factory

    assertFalse(factory.isEnabled(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES))
  }

  /** MAP-01: a name read twice is not the same String instance, so nothing is interned. */
  @Test
  fun `the same property name read twice returns different String instances`() {
    val type = javaTypeOf(Map::class.java)
    val name = "k".repeat(100_000)

    val first = ours.fromString("{\"$name\":\"v\"}", type, options) as Map<*, *>
    val second =
      ours.fromString("{\"${String(name.toCharArray())}\":\"v\"}", type, options) as Map<*, *>

    assertEquals(name, first.keys.single())
    assertEquals(name, second.keys.single())
    assertNotSame(first.keys.single(), second.keys.single())
  }

  /** MAP-03: every JSON column keeps the text Hibernate's default mapper writes and reads. */
  @Test
  fun `every JSON column writes and reads as Hibernate's default mapper does`() {
    val columns = jsonColumns()
    assertEquals(samples.keys, columns.keys, "every JSON column needs a sample document")

    val reader: ObjectMapper = ObjectMapper().findAndRegisterModules()
    for ((name, field) in columns) {
      val type = javaTypeOf(field.genericType)
      val sampleJson = samples.getValue(name)
      val value: Any = reader.readValue(sampleJson, reader.constructType(field.genericType))
      assertNotNull(value, name)

      val writtenByDefault = hibernateDefault.toString(value, type, options)
      assertEquals(writtenByDefault, ours.toString(value, type, options), "$name: written text")

      val readByOurs = ours.fromString(writtenByDefault, type, options)
      // Some columns' value classes have no equals(), so what was read is compared by the text
      // Hibernate's own mapper writes for it, and against what its own mapper reads.
      val readByDefault = hibernateDefault.fromString(writtenByDefault, type, options)
      assertEquals(
        hibernateDefault.toString(readByDefault, type, options),
        hibernateDefault.toString(readByOurs, type, options),
        "$name: value read back"
      )
      assertEquals(writtenByDefault, ours.toString(readByOurs, type, options), "$name: rewritten")
    }
  }

  /** MAP-03: values written by the old Gson code, with non-ASCII, an empty map, a long value. */
  @Test
  fun `legacy values read as Hibernate's default mapper reads them`() {
    val type = javaTypeOf(JdbcSep31Transaction::class.java.getDeclaredField("fields").genericType)
    val documents =
      listOf(
        """{"receiver_account_number":"${"a".repeat(300)}","type":"SWIFT"}""",
        """{"name":"José Ñandú","city":"東京都 🚀","note":"quote \" and \\ and \n"}""",
        "{}",
        """{"${"k".repeat(5_000)}":"long key stored by the old code"}""",
      )

    for (json in documents) {
      assertEquals(
        hibernateDefault.fromString(json, type, options),
        ours.fromString(json, type, options),
        json.take(60)
      )
    }
  }

  /** Edge case: an empty or `null` text reads as it does with Hibernate's own mapper. */
  @Test
  fun `empty and null JSON text read as Hibernate's default mapper reads them`() {
    val type = javaTypeOf(JdbcSep31Transaction::class.java.getDeclaredField("fields").genericType)

    for (text in listOf<CharSequence?>(null, "", "null")) {
      val expected = runCatching { hibernateDefault.fromString(text, type, options) }
      val actual = runCatching { ours.fromString(text, type, options) }

      assertEquals(expected.isSuccess, actual.isSuccess, "'$text': succeeds")
      assertEquals(expected.getOrNull(), actual.getOrNull(), "'$text': value")
      assertEquals(
        expected.exceptionOrNull()?.javaClass,
        actual.exceptionOrNull()?.javaClass,
        "'$text': exception type"
      )
    }
  }

  /** The JSON columns of every entity in the data package, keyed `Entity.field`. */
  private fun jsonColumns(): Map<String, Field> {
    // The default scanner skips abstract classes, and JdbcSepTransaction is an abstract superclass.
    val scanner =
      object : ClassPathScanningCandidateComponentProvider(false) {
        override fun isCandidateComponent(beanDefinition: AnnotatedBeanDefinition) = true
      }
    scanner.addIncludeFilter(AnnotationTypeFilter(Entity::class.java))
    scanner.addIncludeFilter(AnnotationTypeFilter(MappedSuperclass::class.java))
    return scanner
      .findCandidateComponents("org.stellar.anchor.platform.data")
      .map { Class.forName(it.beanClassName) }
      .flatMap { entity ->
        entity.declaredFields
          .filter { it.getAnnotation(JdbcTypeCode::class.java)?.value == SqlTypes.JSON }
          .map { "${entity.simpleName}.${it.name}" to it }
      }
      .toMap()
  }

  private val refunds = """{"amountRefunded":"10","amountFee":"5","payments":[]}"""

  private val samples =
    mapOf(
      "JdbcSep24Transaction.refunds" to refunds,
      "JdbcSep31Transaction.refunds" to refunds,
      "JdbcSep6Transaction.refunds" to
        """{"amount_refunded":{"amount":"10","asset":"iso4217:USD"},"amount_fee":null,"payments":[]}""",
      "JdbcSep6Transaction.requiredInfoUpdates" to """["first_name","last_name"]""",
      "JdbcSep6Transaction.instructions" to
        """{"organization.bank_number":{"value":"121122676","description":"US bank routing number"}}""",
      "JdbcSep6Transaction.fields" to """{"receiver_account_number":"José Ñandú 東京都"}""",
      "JdbcSep31Transaction.fields" to """{"receiver_account_number":"a9999","type":"SWIFT"}""",
      "JdbcSep31Transaction.requiredInfoUpdates" to
        """{"transaction":{"type":{"description":"Type","choices":["SEPA","SWIFT"],"optional":true}}}""",
      "JdbcSepTransaction.feeDetailsList" to
        """[{"name":"Sell fee","description":"d","amount":"1.5"}]""",
      "JdbcSepTransaction.stellarTransactions" to
        """[{"id":"abc","memo":"m","memoType":"text","createdAt":"2024-05-06T07:08:09.123456Z","envelope":"AAAA","payments":[]}]""",
    )
}
