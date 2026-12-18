package org.stellar.anchor.platform.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CallbackApiCertificateConfigTest {
  private val text: String =
    javaClass.classLoader.getResource("config/anchor-config-default-values.yaml")!!.readText()

  @Test
  fun `callback_api check_certificate defaults to true`() {
    val defaults = ObjectMapper(YAMLFactory()).readTree(text)

    assertTrue(defaults["callback_api"]["check_certificate"].isBoolean)
    assertTrue(defaults["callback_api"]["check_certificate"].asBoolean())
  }

  @Test
  fun `callback_api check_certificate comment says it must stay true and how to trust a private CA`() {
    val lines = text.lines()
    val keyLine = lines.indexOfFirst { it.trimStart().startsWith("check_certificate:") }
    assertTrue(keyLine > 0)
    val comment =
      lines.subList(0, keyLine).takeLastWhile { it.trimStart().startsWith("#") }.joinToString("\n")

    assertTrue(comment.contains("must stay true"), comment)
    assertTrue(comment.contains("false is refused at startup"), comment)
    assertTrue(comment.contains("callback credential and the customer data"), comment)
    assertTrue(comment.contains("man-in-the-middle"), comment)
    assertTrue(comment.contains("ssl_truststore_location"), comment)
    assertTrue(comment.contains("javax.net.ssl.trustStore"), comment)
  }

  @Test
  fun `callback_api ssl_truststore_location is shipped empty and listed in the schema`() {
    val defaults = ObjectMapper(YAMLFactory()).readTree(text)
    val location = defaults["callback_api"]["ssl_truststore_location"]
    assertTrue(location != null && (location.isNull || location.asText().isEmpty()), "$location")

    val schema =
      javaClass.classLoader.getResource("config/anchor-config-schema-v1.yaml")!!.readText()
    assertTrue(schema.lines().contains("callback_api.ssl_truststore_location:"))
  }
}
