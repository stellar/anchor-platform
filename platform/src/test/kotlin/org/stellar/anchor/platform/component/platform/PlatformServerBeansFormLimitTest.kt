package org.stellar.anchor.platform.component.platform

import io.mockk.every
import io.mockk.mockk
import java.util.Properties
import java.util.function.Supplier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.boot.web.servlet.filter.OrderedFormContentFilter
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.Ordered
import org.springframework.core.ResolvableType
import org.springframework.core.env.PropertiesPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import org.stellar.anchor.api.exception.InvalidConfigException
import org.stellar.anchor.auth.AuthType
import org.stellar.anchor.platform.config.PlatformApiConfig
import org.stellar.anchor.platform.config.PlatformServerConfig
import org.stellar.anchor.platform.config.PropertySecretConfig
import org.stellar.anchor.platform.configurator.ConfigHelper
import org.stellar.anchor.platform.configurator.ConfigMap.ConfigSource.VERSION_SCHEMA
import org.stellar.anchor.platform.utils.FormBodySizeLimitFilter

/**
 * HackerOne #4250452 (ANCHOR-1602): configuration and registration of the form body limit on the
 * Platform server.
 */
class PlatformServerBeansFormLimitTest {
  private fun config(size: Long) =
    PlatformServerConfig(mockk()).apply {
      maxFormBodySize = size
      maxRequestBodySize = 1048576
      maxPatchRecords = 1000
    }

  // PFORM-13
  @Test
  fun `the shipped default limit is 16 KiB`() {
    val defaults = ConfigHelper.loadDefaultConfig()
    assertEquals(16384, defaults.getInt("platform_server.max_form_body_size"))
  }

  // PFORM-13
  @Test
  fun `the configured limit is bound from platform_server max_form_body_size`() {
    val env = StandardEnvironment()
    val props = Properties().apply { setProperty("platform_server.max_form_body_size", "2048") }
    env.propertySources.addFirst(PropertiesPropertySource("test", props))
    // The bean is created in SharedConfigBeans and bound with @ConfigurationProperties.
    val bound = PlatformServerConfig(mockk())
    Binder.get(env).bind("platform-server", Bindable.ofInstance(bound))
    assertEquals(2048, bound.maxFormBodySize)
  }

  // PFORM-14
  @Test
  fun `the key is a legal key of the config schema`() {
    val schema =
      ConfigHelper.loadConfig(
        ClassPathResource("config/anchor-config-schema-v1.yaml"),
        VERSION_SCHEMA
      )
    assertTrue(schema.names().contains("platform_server.max_form_body_size"))
  }

  // PFORM-15
  @Test
  fun `a zero or negative limit refuses to start and names the key`() {
    listOf(0L, -1L).forEach { size ->
      val e =
        assertThrows<InvalidConfigException> {
          PlatformServerBeans().formBodySizeLimitFilter(config(size))
        }
      assertTrue(e.message!!.contains("platform_server.max_form_body_size"), e.message)
    }
  }

  // PFORM-16
  @Test
  fun `the filter is registered first, on every path`() {
    val registration = PlatformServerBeans().formBodySizeLimitFilter(config(16384))
    assertEquals(Ordered.HIGHEST_PRECEDENCE, registration.order)
    assertEquals(setOf("/*"), registration.urlPatterns.toSet())
  }

  // PFORM-16
  @Test
  fun `the Spring context registers the filter as a bean`() {
    AnnotationConfigApplicationContext().use { context ->
      context.registerBean(PlatformServerConfig::class.java, Supplier { config(16384) })
      context.register(PlatformServerBeans::class.java)
      // Only the form limit bean is built: the other beans of the class need a full server.
      context.addBeanFactoryPostProcessor { beanFactory ->
        beanFactory.beanDefinitionNames.forEach {
          beanFactory.getBeanDefinition(it).isLazyInit = true
        }
      }
      context.refresh()

      val registrations =
        context.getBeanNamesForType(
          ResolvableType.forClassWithGenerics(
            FilterRegistrationBean::class.java,
            FormBodySizeLimitFilter::class.java,
          )
        )
      assertEquals(listOf("formBodySizeLimitFilter"), registrations.toList())
      val registration =
        context.getBean("formBodySizeLimitFilter", FilterRegistrationBean::class.java)
      assertEquals(Ordered.HIGHEST_PRECEDENCE, registration.order)
      assertEquals(setOf("/*"), registration.urlPatterns.toSet())
    }
  }

  // PFORM-16
  @Test
  fun `the filter runs before Spring's form filter and before the token filter`() {
    val secretConfig = mockk<PropertySecretConfig>()
    every { secretConfig.platformAuthSecret } returns "secret"
    val apiConfig = mockk<PlatformApiConfig>()
    every { apiConfig.auth.type } returns AuthType.NONE

    val formLimit = PlatformServerBeans().formBodySizeLimitFilter(config(16384))
    val tokenFilter =
      PlatformServerBeans().platformTokenFilter(PlatformServerConfig(secretConfig), apiConfig)

    assertTrue(formLimit.order < OrderedFormContentFilter.DEFAULT_ORDER)
    assertTrue(formLimit.order < tokenFilter.order)
  }
}
