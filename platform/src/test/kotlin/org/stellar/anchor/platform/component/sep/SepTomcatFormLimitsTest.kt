package org.stellar.anchor.platform.component.sep

import io.mockk.unmockkStatic
import java.util.Calendar
import java.util.function.Supplier
import org.apache.catalina.connector.Connector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.autoconfigure.web.embedded.EmbeddedWebServerFactoryCustomizerAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext
import org.springframework.core.Ordered
import org.stellar.anchor.api.exception.InvalidConfigException
import org.stellar.anchor.platform.component.sep.SepBeans.SepTomcatFormLimitsCustomizer
import org.stellar.anchor.platform.config.SepServerConfig

class SepTomcatFormLimitsTest {
  private fun config(formBodySize: Long = 16384, parameterCount: Int = 100) =
    SepServerConfig().apply {
      maxFormBodySize = formBodySize
      maxParameterCount = parameterCount
    }

  /**
   * Starts Spring Boot's own servlet web server (Tomcat, random port) and hands the connector over.
   */
  private fun <T> withBootTomcat(
    customizer: SepTomcatFormLimitsCustomizer?,
    vararg properties: String,
    block: (Connector) -> T
  ): T {
    // PlatformIntegrationHelperTest mocks Calendar statically and never undoes it. Tomcat's cookie
    // processor reads Calendar when it first loads and, with the mock in place, fails for the rest
    // of the JVM, so a Tomcat started in this class must see the real Calendar.
    unmockkStatic(Calendar::class)
    AnnotationConfigServletWebServerApplicationContext().use { ctx ->
      TestPropertyValues.of("server.port=0", *properties).applyTo(ctx)
      // Boot's own customizer for server.tomcat.max-http-form-post-size lives in the embedded
      // customizer auto-configuration; the SEP customizer has to win against it.
      ctx.register(
        ServletWebServerFactoryAutoConfiguration::class.java,
        EmbeddedWebServerFactoryCustomizerAutoConfiguration::class.java,
      )
      if (customizer != null) {
        ctx.registerBean(
          "sepTomcatFormLimitsCustomizer",
          SepTomcatFormLimitsCustomizer::class.java,
          Supplier { customizer }
        )
      }
      ctx.refresh()
      val tomcat = (ctx.webServer as TomcatWebServer).tomcat
      return block(tomcat.connector)
    }
  }

  @Test
  fun `the defaults are accepted`() {
    SepBeans().sepTomcatFormLimitsCustomizer(config())
  }

  @Test
  fun `a zero or negative form body size fails startup naming the key`() {
    listOf(0L, -1L).forEach {
      val e =
        assertThrows<InvalidConfigException> {
          SepBeans().sepTomcatFormLimitsCustomizer(config(formBodySize = it))
        }
      assertTrue(e.message!!.contains("sep_server.max_form_body_size"), e.message)
    }
  }

  @Test
  fun `a form body size over Integer MAX_VALUE fails startup naming the key`() {
    val e =
      assertThrows<InvalidConfigException> {
        SepBeans().sepTomcatFormLimitsCustomizer(config(formBodySize = Integer.MAX_VALUE + 1L))
      }
    assertTrue(e.message!!.contains("sep_server.max_form_body_size"), e.message)
  }

  @Test
  fun `a form body size of Integer MAX_VALUE is accepted`() {
    SepBeans().sepTomcatFormLimitsCustomizer(config(formBodySize = Integer.MAX_VALUE.toLong()))
  }

  @Test
  fun `a zero or negative parameter count fails startup naming the key`() {
    listOf(0, -1).forEach {
      val e =
        assertThrows<InvalidConfigException> {
          SepBeans().sepTomcatFormLimitsCustomizer(config(parameterCount = it))
        }
      assertTrue(e.message!!.contains("sep_server.max_parameter_count"), e.message)
    }
  }

  @Test
  fun `the customizer runs after Boot's own so its values win`() {
    assertEquals(
      Ordered.LOWEST_PRECEDENCE,
      SepBeans().sepTomcatFormLimitsCustomizer(config()).order
    )
  }

  @Test
  fun `a Boot started Tomcat reports the configured defaults`() {
    withBootTomcat(SepBeans().sepTomcatFormLimitsCustomizer(config())) { connector ->
      assertEquals(16384, connector.maxPostSize)
      assertEquals(100, connector.maxParameterCount)
      assertEquals(100, connector.maxPartCount)
    }
  }

  @Test
  fun `a Boot started Tomcat reports other configured values`() {
    withBootTomcat(
      SepBeans().sepTomcatFormLimitsCustomizer(config(formBodySize = 4096, parameterCount = 7))
    ) { connector ->
      assertEquals(4096, connector.maxPostSize)
      assertEquals(7, connector.maxParameterCount)
      assertEquals(7, connector.maxPartCount)
    }
  }

  @Test
  fun `the customizer wins against Boot's own max-http-form-post-size customizer`() {
    withBootTomcat(
      SepBeans().sepTomcatFormLimitsCustomizer(config()),
      "server.tomcat.max-http-form-post-size=5MB"
    ) { connector ->
      assertEquals(16384, connector.maxPostSize)
    }
  }

  @Test
  fun `without the customizer Boot's customizer sets the configured form post size`() {
    withBootTomcat(null, "server.tomcat.max-http-form-post-size=5MB") { connector ->
      assertEquals(5 * 1024 * 1024, connector.maxPostSize)
    }
  }

  @Test
  fun `without the customizer a Boot started Tomcat keeps 2 MiB and 10000`() {
    withBootTomcat(null) { connector ->
      assertEquals(2097152, connector.maxPostSize)
      assertEquals(10000, connector.maxParameterCount)
    }
  }
}
