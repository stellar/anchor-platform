package org.stellar.anchor.platform.data

import com.google.gson.Gson
import io.mockk.mockk
import java.time.Instant
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.data.jpa.repository.Query
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.stellar.anchor.api.sep.sep24.GetTransactionsRequest
import org.stellar.anchor.api.shared.FeeDescription
import org.stellar.anchor.asset.DefaultAssetService
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.client.DefaultClientService
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.platform.config.MoreInfoUrlConfig
import org.stellar.anchor.platform.data.SepListTestSupport.ENVELOPE_LENGTH
import org.stellar.anchor.platform.data.SepListTestSupport.RECORDED_TRANSACTIONS
import org.stellar.anchor.platform.data.SepListTestSupport.heavyStellarTransactions
import org.stellar.anchor.platform.data.SepListTestSupport.heavyStellarTransactionsJson
import org.stellar.anchor.platform.data.SepListTestSupport.insertRows
import org.stellar.anchor.platform.service.Sep24MoreInfoUrlConstructor
import org.stellar.anchor.platform.utils.setupMock
import org.stellar.anchor.sep24.Sep24Helper
import org.stellar.anchor.util.GsonUtils
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * ANCHOR-1669 (HackerOne #4294093, #4294201). The SEP-24 transaction list returns at most 100 rows
 * and never loads the `stellar_transactions` column, up to about 0.85 MB per row, which no list
 * answer returns. Runs the real repository queries on PostgreSQL with the project's Flyway
 * migrations. Needs Docker.
 */
@Testcontainers
class Sep24TransactionListPostgresTest {
  companion object {
    @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:15.2-alpine")

    private const val ACCOUNT = "GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO"
    private const val TABLE = "sep24_transaction"
    private val gson: Gson = GsonUtils.getInstance()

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
    }

    @AfterAll
    @JvmStatic
    fun tearDown() {
      context.close()
    }
  }

  private lateinit var jdbc: JdbcTemplate
  private lateinit var repo: JdbcSep24TransactionRepo
  private lateinit var store: JdbcSep24TransactionStore

  @BeforeEach
  fun reset() {
    jdbc = JdbcTemplate(context.getBean(javax.sql.DataSource::class.java))
    jdbc.execute("DELETE FROM $TABLE")
    repo = SepIndexSupport.repo24(context)
    store = JdbcSep24TransactionStore(repo)
  }

  private fun request(limit: Int?, pagingId: String? = null) =
    GetTransactionsRequest.of("USDC", null, limit, null, pagingId, null)

  private fun list(limit: Int?, account: String = ACCOUNT, memo: String? = null) =
    store.findTransactions(account, memo, "USDC", null, request(limit))

  // SEPLIST-02, SEPLIST-03; L-025: the limit as accepted (100 -> 100, 99 -> 99) and above the cap
  @Test
  fun `a list of an account that owns 150 rows returns the 100 newest and honors a limit up to 100`() {
    insertRows(jdbc, TABLE, "t", ACCOUNT, 150)
    val newest100 = (1..100).map { "t$it" }

    // `limit` absent, zero and negative fall back to the default page
    for (limit in listOf(null, 0, -5)) {
      assertEquals(newest100, list(limit).map { it.id }, "limit=$limit")
    }
    assertEquals(newest100.take(99), list(99).map { it.id }, "limit=99")
    assertEquals(newest100, list(100).map { it.id }, "limit=100")
    assertEquals(newest100, list(101).map { it.id }, "limit=101")
    assertEquals(newest100, list(1000).map { it.id }, "limit=1000")
    assertEquals(newest100, list(Int.MAX_VALUE).map { it.id }, "limit=MAX")
  }

  // SEPLIST-02: paging_id still returns the rows older than the cursor
  @Test
  fun `paging_id returns the rows older than the cursor`() {
    insertRows(jdbc, TABLE, "t", ACCOUNT, 150)

    val page2 = store.findTransactions(ACCOUNT, null, "USDC", null, request(100, pagingId = "t100"))

    assertEquals((101..150).map { "t$it" }, page2.map { it.id })
  }

  // SEPLIST-07
  @Test
  fun `rows with recorded Stellar payments come back without them`() {
    assertTrue(
      heavyStellarTransactionsJson.length in 800_000..900_000,
      "the attack row is about 0.85 MB: ${heavyStellarTransactionsJson.length}",
    )
    assertEquals(
      RECORDED_TRANSACTIONS * ENVELOPE_LENGTH,
      Regex("A{$ENVELOPE_LENGTH}").findAll(heavyStellarTransactionsJson).count() * ENVELOPE_LENGTH,
    )
    insertRows(
      jdbc,
      TABLE,
      "h",
      ACCOUNT,
      5,
      stellarTransactions = heavyStellarTransactionsJson,
    )
    assertEquals(
      5,
      jdbc.queryForObject(
        "SELECT count(*) FROM $TABLE WHERE stellar_transactions IS NOT NULL",
        Int::class.javaObjectType
      )!!,
    )

    val rows = list(100)

    assertEquals(5, rows.size)
    rows.forEach { assertNull(it.stellarTransactions, "row ${it.id}") }
  }

  // SEPLIST-07: the memo-scoped caller's legacy `account:memo` fallback skips the column as well
  @Test
  fun `the legacy account and memo fallback returns rows without recorded Stellar payments`() {
    insertRows(
      jdbc,
      TABLE,
      "legacy",
      "$ACCOUNT:1234",
      5,
      stellarTransactions = heavyStellarTransactionsJson,
    )

    val rows = list(100, memo = "1234")

    assertEquals(5, rows.size)
    assertEquals((1..5).map { "legacy$it" }, rows.map { it.id })
    rows.forEach { assertNull(it.stellarTransactions, "row ${it.id}") }
  }

  // SEPLIST-07: the memo query itself
  @Test
  fun `a memo-scoped caller's rows come back without recorded Stellar payments`() {
    insertRows(
      jdbc,
      TABLE,
      "m",
      ACCOUNT,
      5,
      memo = "1234",
      stellarTransactions = heavyStellarTransactionsJson,
    )
    insertRows(jdbc, TABLE, "other", ACCOUNT, 3, memo = "9999")

    val rows = list(100, memo = "1234")

    assertEquals((1..5).map { "m$it" }, rows.map { it.id })
    rows.forEach { assertNull(it.stellarTransactions, "row ${it.id}") }
  }

  /** A row with every persistent attribute set, JSON columns included. */
  private fun fullRow(): JdbcSep24Transaction =
    JdbcSep24Transaction().apply {
      id = "full"
      status = "pending_anchor"
      updatedAt = Instant.parse("2026-01-02T03:04:05Z")
      amountExpected = "100"
      amountIn = "100"
      amountInAsset = "stellar:USDC:GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN"
      amountOut = "95"
      amountOutAsset = "iso4217:USD"
      amountFee = "5"
      amountFeeAsset = "iso4217:USD"
      feeDetailsList = listOf(FeeDescription("Service fee", "the fee", "5"))
      startedAt = Instant.parse("2026-01-01T01:02:03Z")
      completedAt = Instant.parse("2026-01-03T04:05:06Z")
      transferReceivedAt = Instant.parse("2026-01-02T01:00:00Z")
      userActionRequiredBy = Instant.parse("2026-01-09T00:00:00Z")
      stellarTransactionId = "stellar_tx_1"
      externalTransactionId = "external_tx_1"
      requestClientIpAddress = "10.0.0.1"
      kind = "deposit"
      statusEta = "30"
      transactionId = "txn_full"
      message = "a message"
      refunded = true
      refunds =
        gson.fromJson(
          """{"amount_refunded":"60","amount_fee":"1",
              "payments":[{"id":"r1","idType":"stellar","amount":"60","fee":"1"}]}""",
          JdbcSep24Refunds::class.java,
        )
      withdrawAnchorAccount = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
      memo = "memo-1"
      memoType = "text"
      fromAccount = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
      toAccount = "IBAN123"
      requestAssetCode = "USDC"
      requestAssetIssuer = "GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN"
      webAuthAccount = ACCOUNT
      webAuthAccountMemo = "1234"
      clientDomain = "lobstr.co"
      clientName = "lobstr"
      claimableBalanceSupported = true
      refundMemo = "refund-memo"
      refundMemoType = "text"
      quoteId = "quote_1"
      stellarTransactions = heavyStellarTransactions()
    }

  // SEPLIST-09
  @Test
  fun `a listed row equals the stored row in every attribute except the recorded payments`() {
    val saved =
      TransactionTemplate(context.getBean(JpaTransactionManager::class.java)).execute {
        repo.save(fullRow())
      }!!
    assertNotNull(saved.stellarTransactions)

    val listed = list(100, memo = "1234").single() as JdbcSep24Transaction

    val attributes = TransactionListRows.persistentFieldNames(JdbcSep24Transaction::class.java)
    assertTrue(attributes.size > 30)
    for (name in attributes - "stellarTransactions") {
      assertEquals(json(field(saved, name)), json(field(listed, name)), "attribute $name")
      assertNotNull(field(listed, name), "attribute $name must be populated by the test row")
    }
    assertNull(listed.stellarTransactions)
  }

  private fun field(row: JdbcSep24Transaction, name: String): Any? {
    val f =
      generateSequence<Class<*>>(row.javaClass) { it.superclass }
        .flatMap { it.declaredFields.asSequence() }
        .first { it.name == name }
    f.isAccessible = true
    return f.get(row)
  }

  private fun json(value: Any?) = gson.toJson(value)

  // SEPLIST-10
  @Test
  fun `the select list names every persistent attribute of the entity except stellarTransactions`() {
    val selected =
      Regex("""t\.(\w+) AS (\w+)""")
        .findAll(JdbcSep24TransactionRepo.LIST_SELECT)
        .map {
          assertEquals(
            it.groupValues[1],
            it.groupValues[2],
            "each attribute is selected under its own name"
          )
          it.groupValues[1]
        }
        .toList()

    assertEquals(selected.size, selected.toSet().size, "an attribute is selected twice")
    assertEquals(
      TransactionListRows.persistentFieldNames(JdbcSep24Transaction::class.java) -
        "stellarTransactions",
      selected.toSet(),
    )
  }

  // SEPLIST-10: the check is sensitive to a new attribute
  @Test
  fun `a persistent attribute added to the entity is reported`() {
    class WithNewAttribute : JdbcSep24Transaction() {
      @Suppress("unused") val addedLater: String = "x"
    }

    val names = TransactionListRows.persistentFieldNames(WithNewAttribute::class.java)

    assertTrue("addedLater" in names)
    assertTrue("addedLater" !in JdbcSep24TransactionRepo.LIST_SELECT)
  }

  // SEPLIST-10: both list queries select exactly that list
  @Test
  fun `both list queries select the list`() {
    for (method in listOf("findTransactionsWithFilters", "findTransactionsWithMemoAndFilters")) {
      val query =
        JdbcSep24TransactionRepo::class
          .java
          .methods
          .first { it.name == method }
          .getAnnotation(Query::class.java)
          .value
      assertTrue(
        query.startsWith(
          "SELECT ${JdbcSep24TransactionRepo.LIST_SELECT} FROM JdbcSep24Transaction t "
        ),
        method,
      )
    }
  }

  // SEPLIST-12: the list path and the single-transaction path build the same answer
  @Test
  fun `a listed row is answered exactly like the same row read for the single transaction route`() {
    TransactionTemplate(context.getBean(JpaTransactionManager::class.java)).execute {
      repo.save(fullRow())
    }
    val secretConfig = mockk<SecretConfig>(relaxed = true).also { it.setupMock() }
    val assetService = DefaultAssetService.fromJsonResource("test_assets.json")
    val constructor =
      Sep24MoreInfoUrlConstructor(
        assetService,
        DefaultClientService.fromYamlResourceFile("test_clients.yaml"),
        MoreInfoUrlConfig("http://localhost:8080/more_info_url", 600, listOf("kind", "status")),
        JwtService(secretConfig),
      )
    fun answer(txn: Any) = gson.toJson(txn).replace(Regex("token=[^&\"]*"), "token=<token>")

    val listed =
      list(100, memo = "1234").single().let {
        Sep24Helper.fromTxn(assetService, constructor, it, "en")
      }
    val single =
      store.findByTransactionId("txn_full").let {
        Sep24Helper.fromTxn(assetService, constructor, it!!, "en")
      }

    assertTrue(answer(single).contains("txn_full"))
    assertEquals(answer(single), answer(listed))
  }
}
