package org.stellar.anchor.platform.data

import com.sun.management.ThreadMXBean
import io.mockk.MockKAnnotations
import io.mockk.impl.annotations.MockK
import java.lang.management.ManagementFactory
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.stellar.anchor.api.sep.sep24.GetTransactionsRequest
import org.stellar.anchor.api.sep.sep24.GetTransactionsResponse
import org.stellar.anchor.asset.DefaultAssetService
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.client.DefaultClientService
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.platform.config.MoreInfoUrlConfig
import org.stellar.anchor.platform.data.SepListTestSupport.heavyStellarTransactionsJson
import org.stellar.anchor.platform.data.SepListTestSupport.insertRows
import org.stellar.anchor.platform.service.Sep24MoreInfoUrlConstructor
import org.stellar.anchor.platform.utils.setupMock
import org.stellar.anchor.sep24.Sep24Helper
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * ANCHOR-1669 (HackerOne #4294093, #4294201), SEPLIST-13 and SEPLIST-16. One SEP-24 list request
 * (store query, then `Sep24Helper.fromTxn` with the real `Sep24MoreInfoUrlConstructor` and JWT
 * signing, inside a bound request) is measured by the bytes the test thread allocates, which is
 * deterministic where wall time and heap are not. On 5.0.1 a list of 100 plain rows allocated about
 * 64 KiB per row, and 100 rows that each hold 100 recorded Stellar payments (about 0.85 MB of
 * `stellar_transactions`) about 3.4 MiB per row. Needs Docker.
 */
@Testcontainers
class Sep24TransactionListAllocationTest {
  companion object {
    @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:15.2-alpine")

    private const val PLAIN_ACCOUNT = "GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO"
    private const val MANY_ROWS_ACCOUNT = "GCEZWKCA5VLDNRLN3RPRJMRZOX3Z6G5CHCGSNFHEYVXM3XOJMDS674JZ"
    private const val HEAVY_ACCOUNT = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    private const val USDC = "GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN"
    private const val ROWS = 100
    private const val WARM_UP_RUNS = 3
    private const val MEASURED_RUNS = 5

    private const val MANY_ACCOUNT_ROWS = 1000

    /** SEPLIST-13: what 100 rows with recorded payments may allocate beyond 100 rows without. */
    private const val HEAVY_OVER_PLAIN_MARGIN_BYTES = 1L * 1024 * 1024

    /** SEPLIST-16: what one list request over [MANY_ACCOUNT_ROWS] plain rows may allocate. */
    private const val LIST_REQUEST_ALLOCATION_CAP_BYTES = 12L * 1024 * 1024

    private lateinit var context: AnnotationConfigApplicationContext

    @BeforeAll
    @JvmStatic
    fun setUp() {
      Flyway.configure()
        .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        .locations("classpath:db/migration")
        .load()
        .migrate()
      context =
        SepIndexSupport.context(
          DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password),
          "none",
        )
      val jdbc = JdbcTemplate(context.getBean(DataSource::class.java))
      jdbc.execute("DELETE FROM sep24_transaction")
      insertRows(jdbc, "sep24_transaction", "plain", PLAIN_ACCOUNT, ROWS)
      insertRows(jdbc, "sep24_transaction", "many", MANY_ROWS_ACCOUNT, MANY_ACCOUNT_ROWS)
      insertRows(
        jdbc,
        "sep24_transaction",
        "heavy",
        HEAVY_ACCOUNT,
        ROWS,
        stellarTransactions = heavyStellarTransactionsJson,
      )
      // typical deposit rows: the columns the answer reads
      jdbc.update(
        """
        UPDATE sep24_transaction
        SET amount_in = '100', amount_in_asset = 'stellar:USDC:$USDC', amount_out = '95',
            amount_out_asset = 'iso4217:USD', amount_fee = '5', amount_fee_asset = 'iso4217:USD',
            to_account = 'IBAN123', from_account = 'GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP',
            request_asset_issuer = '$USDC', client_domain = 'lobstr.co', memo = 'memo-1',
            memo_type = 'text', status = 'pending_user_transfer_start'
        """
      )
    }

    @AfterAll
    @JvmStatic
    fun tearDown() {
      context.close()
    }
  }

  @MockK(relaxed = true) private lateinit var secretConfig: SecretConfig

  private lateinit var store: JdbcSep24TransactionStore
  private lateinit var constructor: Sep24MoreInfoUrlConstructor
  private val assetService = DefaultAssetService.fromJsonResource("test_assets.json")

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    secretConfig.setupMock()
    store = JdbcSep24TransactionStore(SepIndexSupport.repo24(context))
    constructor =
      Sep24MoreInfoUrlConstructor(
        assetService,
        DefaultClientService.fromYamlResourceFile("test_clients.yaml"),
        MoreInfoUrlConfig("http://localhost:8080/more_info_url", 600, emptyList()),
        JwtService(secretConfig),
      )
  }

  @AfterEach
  fun unbindRequest() {
    RequestContextHolder.resetRequestAttributes()
  }

  /** One list request: the store query and the conversion of every row, in a bound request. */
  private fun listRequest(account: String): GetTransactionsResponse {
    RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))
    try {
      val rows =
        store.findTransactions(
          account,
          null,
          "USDC",
          null,
          GetTransactionsRequest.of("USDC", null, 1000, null, null, null),
        )
      val response = GetTransactionsResponse()
      response.transactions = rows.map { Sep24Helper.fromTxn(assetService, constructor, it, "en") }
      return response
    } finally {
      RequestContextHolder.resetRequestAttributes()
    }
  }

  /** The median bytes allocated by the test thread over [MEASURED_RUNS] list requests. */
  private fun allocatedBytes(account: String, expectedRows: Int = ROWS): Long {
    val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
    val thread = Thread.currentThread().id
    repeat(WARM_UP_RUNS) { listRequest(account) }
    val runs =
      (1..MEASURED_RUNS).map {
        val before = threads.getThreadAllocatedBytes(thread)
        val response = listRequest(account)
        val allocated = threads.getThreadAllocatedBytes(thread) - before
        assertEquals(expectedRows, response.transactions.size)
        allocated
      }
    return runs.sorted()[runs.size / 2]
  }

  // SEPLIST-13
  @Test
  fun `a list of 100 rows with recorded Stellar payments allocates no more than a list without`() {
    val plain = allocatedBytes(PLAIN_ACCOUNT)
    val heavy = allocatedBytes(HEAVY_ACCOUNT)

    assertTrue(
      heavy <= plain + HEAVY_OVER_PLAIN_MARGIN_BYTES,
      "100 rows with recorded payments allocated $heavy bytes, 100 rows without $plain",
    )
  }

  // SEPLIST-16: an account with 1,000 rows asking for `limit=1000`, as the reporter did
  @Test
  fun `a list request over 1000 plain rows returns 100 and allocates a bounded amount`() {
    val allocated = allocatedBytes(MANY_ROWS_ACCOUNT, expectedRows = ROWS)

    assertTrue(
      allocated <= LIST_REQUEST_ALLOCATION_CAP_BYTES,
      "one list request over $MANY_ACCOUNT_ROWS plain rows allocated $allocated bytes",
    )
  }
}
