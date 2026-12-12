package org.stellar.anchor.platform.component.sep

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.stellar.anchor.api.exception.InvalidConfigException
import org.stellar.anchor.platform.config.SepServerConfig
import org.stellar.anchor.platform.utils.MultipartPartHeaderLimitValve

class SepMultipartBeansTest {
  private fun config(lines: Int) = SepServerConfig().apply { maxPartHeaderLines = lines }

  // MPCFG-02
  @Test
  fun `a zero or negative max_part_header_lines fails startup naming the key`() {
    listOf(0, -1).forEach {
      val e =
        assertThrows<InvalidConfigException> {
          SepBeans().multipartPartHeaderLimitValveCustomizer(config(it))
        }
      assertEquals("sep_server.max_part_header_lines must be a positive number", e.message)
    }
  }

  // MPCFG-02 (L-025: the smallest valid value is accepted)
  @Test
  fun `a max_part_header_lines of 1 adds a valve with that limit`() {
    val factory = TomcatServletWebServerFactory()
    SepBeans().multipartPartHeaderLimitValveCustomizer(config(1)).customize(factory)
    val valve = factory.contextValves.filterIsInstance<MultipartPartHeaderLimitValve>().single()
    assertEquals(1, valve.maxPartHeaderLines)
  }

  // MPROUTE-05
  @Test
  fun `the multipart resolver is the route-scoped one`() {
    assertTrue(SepBeans().multipartResolver() is SepRouteMultipartResolver)
  }
}
