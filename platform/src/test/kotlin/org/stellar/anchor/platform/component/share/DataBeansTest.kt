package org.stellar.anchor.platform.component.share

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.stellar.anchor.platform.EventProcessingServer
import org.stellar.anchor.platform.PlatformServer
import org.stellar.anchor.platform.SepServer
import org.stellar.anchor.platform.StellarObservingServer
import org.stellar.anchor.platform.data.NonRetainingJsonFormatMapper

/** ANCHOR-1604 (HackerOne #4252491), MAP-04: the mapper reaches Hibernate in every server. */
class DataBeansTest {
  private val jsonFormatMapperKey = "hibernate.type.json_format_mapper"

  @Test
  fun `the customizer sets the JSON format mapper and leaves every other property alone`() {
    val properties = mutableMapOf<String, Any>("hibernate.show_sql" to true, "other" to "kept")

    DataBeans().jsonFormatMapperCustomizer().customize(properties)

    assertInstanceOf(NonRetainingJsonFormatMapper::class.java, properties[jsonFormatMapperKey])
    assertEquals(true, properties["hibernate.show_sql"])
    assertEquals("kept", properties["other"])
    assertEquals(3, properties.size)
  }

  @Test
  fun `every server that builds the JPA layer scans the package that holds the customizer`() {
    val servers =
      listOf(
        SepServer::class.java,
        PlatformServer::class.java,
        EventProcessingServer::class.java,
        StellarObservingServer::class.java
      )

    for (server in servers) {
      val scanned = server.getAnnotation(ComponentScan::class.java).basePackages.toList()
      assertTrue(
        DataBeans::class.java.packageName in scanned,
        "${server.simpleName} must scan ${DataBeans::class.java.packageName}: $scanned"
      )
    }
  }

  /** MAP-04 AC 6: the customizer reaches Hibernate only if Spring registers it as a bean. */
  @Test
  fun `the customizer is a bean of a configuration class`() {
    val method = DataBeans::class.java.getDeclaredMethod("jsonFormatMapperCustomizer")

    assertTrue(
      DataBeans::class.java.isAnnotationPresent(Configuration::class.java),
      "DataBeans must be a @Configuration"
    )
    assertTrue(method.isAnnotationPresent(Bean::class.java), "the customizer must be a @Bean")
    assertEquals(HibernatePropertiesCustomizer::class.java, method.returnType)
  }
}
