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
  fun `callback_api check_certificate comment warns about man-in-the-middle and names the JVM truststore`() {
    val lines = text.lines()
    val keyLine = lines.indexOfFirst { it.trimStart().startsWith("check_certificate:") }
    assertTrue(keyLine > 0)
    val comment =
      lines.subList(0, keyLine).takeLastWhile { it.trimStart().startsWith("#") }.joinToString("\n")

    assertTrue(comment.contains("every certificate and every host name"), comment)
    assertTrue(comment.contains("dev and test"), comment)
    assertTrue(comment.contains("For production environments, keep it true"), comment)
    assertTrue(comment.contains("man-in-the-middle"), comment)
    assertTrue(comment.contains("javax.net.ssl.trustStore"), comment)
  }
}
