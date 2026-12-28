package org.stellar.anchor.platform.data

import jakarta.persistence.EntityManagerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.TimeZone
import java.util.function.Supplier
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.data.jpa.repository.support.JpaRepositoryFactoryBean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * ANCHOR-793: the store runs its real repository on a PostgreSQL whose schema comes from the
 * project's migrations. The context validates the entity against that schema. Needs Docker.
 */
@Testcontainers
class JdbcSep12CallbackStatusStoreTest {

  companion object {
    @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:15.2-alpine")

    private lateinit var context: AnnotationConfigApplicationContext
    private lateinit var jdbc: JdbcTemplate

    @BeforeAll
    @JvmStatic
    fun migrate() {
      val dataSource =
        DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
      Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate()
      jdbc = JdbcTemplate(dataSource)
      context = buildContext(dataSource)
    }

    @AfterAll
    @JvmStatic
    fun closeContext() {
      context.close()
    }

    private fun buildContext(dataSource: DataSource): AnnotationConfigApplicationContext {
      val context = AnnotationConfigApplicationContext()
      context.registerBean(
        "entityManagerFactory",
        LocalContainerEntityManagerFactoryBean::class.java,
        Supplier {
          LocalContainerEntityManagerFactoryBean().apply {
            this.dataSource = dataSource
            setManagedTypes(PersistenceManagedTypes.of(JdbcSep12CallbackStatus::class.java.name))
            jpaVendorAdapter = HibernateJpaVendorAdapter()
            setJpaPropertyMap(mapOf("hibernate.hbm2ddl.auto" to "validate"))
          }
        },
      )
      context.registerBean(
        "transactionManager",
        JpaTransactionManager::class.java,
        Supplier { JpaTransactionManager(context.getBean(EntityManagerFactory::class.java)) },
      )
      context.registerBean(
        "repo",
        JpaRepositoryFactoryBean::class.java,
        JdbcSep12CallbackStatusRepo::class.java,
      )
      context.refresh()
      return context
    }
  }

  private class MutableClock(var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now
  }

  private val start = Instant.now().truncatedTo(ChronoUnit.SECONDS)
  private lateinit var clock: MutableClock
  private lateinit var repo: JdbcSep12CallbackStatusRepo
  private lateinit var store: JdbcSep12CallbackStatusStore

  @BeforeEach
  fun setUp() {
    jdbc.execute("DROP TRIGGER IF EXISTS refuse_delete ON sep12_callback_status")
    jdbc.execute("DELETE FROM sep12_callback_status")
    clock = MutableClock(start)
    repo = context.getBean(JdbcSep12CallbackStatusRepo::class.java)
    store = JdbcSep12CallbackStatusStore(repo, clock)
  }

  private fun customers(): List<String> =
    jdbc.queryForList(
      "SELECT customer_id FROM sep12_callback_status ORDER BY customer_id",
      String::class.java,
    )

  @Test
  fun `a recorded status is not delivered again to the same client for the same customer`() {
    assertTrue(store.beginDelivery("circle", "c-1", "ACCEPTED"))

    store.recordDelivered("circle", "c-1", "ACCEPTED")

    assertFalse(store.beginDelivery("circle", "c-1", "ACCEPTED"))
    assertTrue(store.beginDelivery("circle", "c-2", "ACCEPTED"))
    assertTrue(store.beginDelivery("other", "c-1", "ACCEPTED"))
  }

  @Test
  fun `beginning the delivery of another status forgets only that customer's last one`() {
    store.recordDelivered("circle", "c-1", "ACCEPTED")
    store.recordDelivered("circle", "c-2", "ACCEPTED")

    assertTrue(store.beginDelivery("circle", "c-1", "NEEDS_INFO"))

    assertEquals(listOf("c-2"), customers())
    assertTrue(store.beginDelivery("circle", "c-1", "ACCEPTED"))
  }

  @Test
  fun `the migration indexes the column the purge filters by`() {
    assertEquals(
      1,
      jdbc.queryForObject(
        "SELECT count(*) FROM pg_indexes WHERE tablename = 'sep12_callback_status'" +
          " AND indexdef LIKE '%btree (delivered_at)'",
        Int::class.java,
      ),
    )
  }

  @Test
  fun `recording again updates the row`() {
    store.recordDelivered("circle", "c-1", "ACCEPTED")
    store.recordDelivered("circle", "c-1", "NEEDS_INFO")

    assertEquals(listOf("c-1"), customers())
    assertFalse(store.beginDelivery("circle", "c-1", "NEEDS_INFO"))
    assertTrue(store.beginDelivery("circle", "c-1", "ACCEPTED"))
  }

  @ParameterizedTest
  @ValueSource(strings = ["UTC", "Asia/Kolkata", "Pacific/Honolulu"])
  fun `recording purges exactly the rows older than 90 days`(zone: String) {
    val previous = TimeZone.getDefault()
    TimeZone.setDefault(TimeZone.getTimeZone(zone))
    try {
      val retention = Duration.ofDays(90)
      repo.save(
        JdbcSep12CallbackStatus("circle", "expired", "ACCEPTED", start - retention.plusSeconds(1))
      )
      repo.save(JdbcSep12CallbackStatus("circle", "kept", "ACCEPTED", start - retention))

      store.recordDelivered("circle", "new", "ACCEPTED")

      assertEquals(listOf("kept", "new"), customers())
    } finally {
      TimeZone.setDefault(previous)
    }
  }

  @Test
  fun `the purge runs at most once an hour`() {
    store.recordDelivered("circle", "c-1", "ACCEPTED")
    repo.save(JdbcSep12CallbackStatus("circle", "expired", "ACCEPTED", start - Duration.ofDays(91)))

    clock.now = start.plusSeconds(3599)
    store.recordDelivered("circle", "c-2", "ACCEPTED")
    assertEquals(listOf("c-1", "c-2", "expired"), customers())

    clock.now = start.plusSeconds(3600)
    store.recordDelivered("circle", "c-2", "ACCEPTED")
    assertEquals(listOf("c-1", "c-2"), customers())
  }

  @Test
  fun `a failed purge keeps the recorded status`() {
    jdbc.execute(
      """
      CREATE OR REPLACE FUNCTION refuse_delete() RETURNS trigger LANGUAGE plpgsql AS
      'BEGIN RAISE EXCEPTION ''refused''; END'
      """
    )
    jdbc.execute(
      "CREATE TRIGGER refuse_delete BEFORE DELETE ON sep12_callback_status" +
        " FOR EACH ROW EXECUTE FUNCTION refuse_delete()"
    )
    repo.save(JdbcSep12CallbackStatus("circle", "expired", "ACCEPTED", start - Duration.ofDays(91)))

    store.recordDelivered("circle", "c-1", "ACCEPTED")

    assertFalse(store.beginDelivery("circle", "c-1", "ACCEPTED"))
    assertEquals(listOf("c-1", "expired"), customers())
  }
}
