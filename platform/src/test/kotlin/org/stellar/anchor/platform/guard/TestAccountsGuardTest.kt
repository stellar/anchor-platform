package org.stellar.anchor.platform.guard

import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.bouncycastle.math.ec.rfc8032.Ed25519
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.stellar.anchor.TestAccounts
import org.stellar.sdk.KeyPair
import org.stellar.sdk.MuxedAccount
import org.stellar.sdk.StrKey

class TestAccountsGuardTest {
  @TempDir lateinit var tmp: Path

  private val defined = KeyPair.random().accountId
  private val undefined = KeyPair.random().accountId

  private fun write(relativePath: String, content: String) =
    File(tmp.toFile(), relativePath).let {
      it.parentFile.mkdirs()
      it.writeText(content)
    }

  private fun scan() = TestAccountsScanner.scan(tmp.toFile())

  @BeforeEach
  fun setUp() {
    write(TestAccountsScanner.CONSTANTS_FILE, "const val USER = \"$defined\"\n")
  }

  @Test
  fun `test an address in test code fails naming file and line`() {
    write("a/src/test/kotlin/ATest.kt", "\nval account = \"$undefined\"\n")

    val error =
      assertFailsWith<AssertionError> {
        TestAccountsScanner.assertNoHardCodedAccounts(tmp.toFile())
      }

    assertTrue(error.message!!.contains("a/src/test/kotlin/ATest.kt:2: $undefined"), error.message)
  }

  @Test
  fun `test code cannot repeat an address the constants file defines`() {
    write("a/src/test/kotlin/ATest.kt", "\"$defined\"\n")
    write("a/src/test/java/BTest.java", "\"$defined\"\n")
    write("b/src/testFixtures/kotlin/C.kt", "\"$defined\"\n")

    assertEquals(
      listOf(
        "a/src/test/java/BTest.java:1: $defined",
        "a/src/test/kotlin/ATest.kt:1: $defined",
        "b/src/testFixtures/kotlin/C.kt:1: $defined",
      ),
      scan(),
    )
  }

  @Test
  fun `test a resource can only repeat an address the constants file defines`() {
    write("a/src/test/resources/a.json", "{ \"account\": \"$defined\" }\n")
    write("a/src/test/resources/b.json", "{\n \"account\": \"$undefined\" }\n")

    assertEquals(listOf("a/src/test/resources/b.json:2: $undefined"), scan())
  }

  @Test
  fun `test an address followed by lowercase text is reported`() {
    write("a/src/test/kotlin/ATest.kt", "\"USDC:${undefined}iso4217:USD\"\n")

    assertEquals(listOf("a/src/test/kotlin/ATest.kt:1: $undefined"), scan())
  }

  @Test
  fun `test a run inside a longer base32 token is not reported`() {
    val muxed = MuxedAccount(undefined, 1.toBigInteger()).address
    write("a/src/test/kotlin/ATest.kt", "\"$muxed\" \"A$undefined\" \"${undefined}A\"\n")

    assertEquals(emptyList(), scan())
  }

  @Test
  fun `test an address outside the test trees is ignored`() {
    write("a/src/main/kotlin/A.kt", "\"$undefined\"\n")
    write("docs/README.md", "$undefined\n")

    assertEquals(emptyList(), scan())
  }

  @Test
  fun `test the noncompliant signer is a well formed address of no ed25519 key`() {
    val publicKey = StrKey.decodeEd25519PublicKey(TestAccounts.NONCOMPLIANT_SIGNER)

    assertFalse(Ed25519.validatePublicKeyFull(publicKey, 0))
    assertTrue(Ed25519.validatePublicKeyFull(KeyPair.random().publicKey, 0))
  }

  @Test
  fun `test the repository tests have no hard coded accounts`() {
    TestAccountsScanner.assertNoHardCodedAccounts(File("..").canonicalFile)
  }
}
