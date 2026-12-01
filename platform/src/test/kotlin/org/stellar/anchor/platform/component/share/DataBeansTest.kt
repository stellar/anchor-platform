package org.stellar.anchor.platform.component.share

import org.hibernate.boot.MetadataSources
import org.hibernate.boot.registry.StandardServiceRegistryBuilder
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.ComponentScan
import org.stellar.anchor.platform.EventProcessingServer
import org.stellar.anchor.platform.PlatformServer
import org.stellar.anchor.platform.SepServer
import org.stellar.anchor.platform.StellarObservingServer
import org.stellar.anchor.platform.data.JdbcSep31Transaction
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

  @Test
  fun `Hibernate uses the mapper the customizer sets for its JSON columns`() {
    val settings = mutableMapOf<String, Any>()
    DataBeans().jsonFormatMapperCustomizer().customize(settings)
    val mapper = settings.getValue(jsonFormatMapperKey)

    // No connection is opened: dialect fixed, JDBC metadata access off, no schema management.
    val registry =
      StandardServiceRegistryBuilder()
        .applySettings(settings)
        .applySetting("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect")
        .applySetting("hibernate.boot.allow_jdbc_metadata_access", false)
        .applySetting("hibernate.hbm2ddl.auto", "none")
        .build()
    try {
      val sessionFactory =
        MetadataSources(registry)
          .addAnnotatedClass(JdbcSep31Transaction::class.java)
          .buildMetadata()
          .buildSessionFactory() as SessionFactoryImplementor
      sessionFactory.use { assertSame(mapper, it.sessionFactoryOptions.jsonFormatMapper) }
    } finally {
      StandardServiceRegistryBuilder.destroy(registry)
    }
  }
}
