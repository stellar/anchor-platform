package org.stellar.anchor.platform.guard

import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.stellar.sdk.KeyPair

class CommittedSecretsGuardTest {
  @TempDir lateinit var tmp: Path

  private fun newSeed() = String(KeyPair.random().secretSeed)

  private fun write(relativePath: String, content: String): File =
    File(tmp.toFile(), relativePath).also {
      it.parentFile.mkdirs()
      it.writeText(content)
    }

  /** A PEM block with a random body, so that no key is written in this file. */
  private fun pem(type: String, body: String = randomBody(64)) =
    "-----BEGIN $type-----\n$body\n-----END $type-----\n"

  private fun randomBody(length: Int) =
    (1..length).map { (('A'..'Z') + ('a'..'z') + ('0'..'9')).random() }.joinToString("")

  private fun scan() = CommittedSecretsScanner.scan(tmp.toFile())

  @Test
  fun `test a seed in a scanned file fails naming file and line without the seed`() {
    val seed = newSeed()
    write("service/src/main/resources/profile.env", "a=1\nsecret.sep10.signing_seed=$seed\n")

    val error =
      assertFailsWith<AssertionError> {
        CommittedSecretsScanner.assertNoCommittedSecrets(tmp.toFile())
      }

    assertTrue(error.message!!.contains("service/src/main/resources/profile.env:2"), error.message)
    assertFalse(error.message!!.contains(seed), "the message must not print the seed")
  }

  @Test
  fun `test a seed is flagged in every scanned tree and ignored elsewhere`() {
    val scanned =
      listOf(
        "service/src/main/resources/a.env",
        "helm-charts/chart/values.yaml",
        "docs/resources/deployment-examples/example/config.yaml",
        "quick-run/docker-compose.yaml",
      )
    val ignored =
      listOf("service/src/test/resources/a.env", "docs/other/config.yaml", ".github/workflow.yml")
    scanned.forEach { write(it, "seed: ${newSeed()}\n") }
    ignored.forEach { write(it, "seed: ${newSeed()}\n") }

    val flagged = scan().map { it.substringBefore(":") }.toSet()

    assertEquals(scanned.toSet(), flagged)
  }

  @Test
  fun `test a 56 character seed token is flagged`() {
    val seed = newSeed()
    assertEquals(56, seed.length)
    listOf("$seed", "key=\"$seed\"", "key: $seed # note", "  - $seed,").forEach { line ->
      write("service/src/main/resources/f.txt", "$line\n")
      assertEquals(1, scan().size, "expected a finding for: ${line.replace(seed, "<seed>")}")
    }
  }

  @Test
  fun `test a 55 character token is not flagged`() {
    val shorter = newSeed().dropLast(1)
    assertEquals(55, shorter.length)
    write("service/src/main/resources/f.txt", "key=$shorter\n")

    assertEquals(emptyList(), scan())
  }

  @Test
  fun `test a run inside a longer base32 token is not flagged`() {
    val seed = newSeed()
    write(
      "service/src/main/resources/f.txt",
      listOf("MB${seed}AAAAAAAAAAAA", "${seed}A", "A$seed").joinToString("\n") + "\n",
    )

    assertEquals(emptyList(), scan())
  }

  @Test
  fun `test a token with characters outside base32 is not flagged`() {
    val seed = newSeed()
    val tokens =
      listOf(
        seed.replaceRange(5, 6, "0"),
        seed.replaceRange(6, 7, "1"),
        seed.replaceRange(7, 8, "8"),
        seed.replaceRange(8, 9, "9"),
        seed.replaceRange(9, 10, "a"),
        seed.lowercase(),
      )
    tokens.forEach { assertEquals(56, it.length) }
    write("service/src/main/resources/f.txt", tokens.joinToString("\n") { "k=$it" } + "\n")

    assertEquals(emptyList(), scan())
  }

  @Test
  fun `test a file with NUL bytes is still scanned`() {
    val seed = newSeed()
    File(tmp.toFile(), "service/src/main/resources").mkdirs()
    File(tmp.toFile(), "service/src/main/resources/blob.bin")
      .writeBytes(byteArrayOf(0, 1, 2) + "\nk=$seed\n".toByteArray())

    assertEquals(
      listOf("service/src/main/resources/blob.bin:2: a Stellar secret seed is committed"),
      scan(),
    )
  }

  @Test
  fun `test a literal secret in the secret store chart is flagged`() {
    val path = "helm-charts/secret-store/templates/store.yaml"
    write(
      path,
      """
      "SEP10_JWT_SECRET": "not-a-template-value",
      "SEP10_SIGNING_SEED": "{{ .Values.seed }}",
      "SEP24_INTERACTIVE_JWT_KEY": "literal-key",
      "POSTGRES_PASSWORD": "123456789",
      "SENTRY_AUTH_TOKEN": {{ default "\"\"" .Values.token }}
      """
        .trimIndent() + "\n",
    )

    val findings = scan()

    assertEquals(
      listOf(
        "$path:1: SEP10_JWT_SECRET has a literal value",
        "$path:3: SEP24_INTERACTIVE_JWT_KEY has a literal value",
      ),
      findings,
    )
    findings.forEach {
      assertFalse(it.contains("not-a-template-value") || it.contains("literal-key"), it)
    }
  }

  @Test
  fun `test a PEM private key of any type is flagged at its header without the key`() {
    val path = "service/src/main/resources/secret_key.txt"
    listOf(
        "PRIVATE KEY",
        "ENCRYPTED PRIVATE KEY",
        "RSA PRIVATE KEY",
        "EC PRIVATE KEY",
        "OPENSSH PRIVATE KEY",
        "PGP PRIVATE KEY BLOCK",
      )
      .forEach { type ->
        write(path, "# a comment\n" + pem(type))

        // The exact text also proves that the finding does not carry the key.
        assertEquals(listOf("$path:2: a PEM private key is committed"), scan(), type)
      }
  }

  @Test
  fun `test a PEM private key with encryption headers is flagged`() {
    val path = "service/src/main/resources/key.pem"
    val headers = "Proc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,0123456789ABCDEF\n\n"
    write(path, pem("RSA PRIVATE KEY", headers + randomBody(64)))

    assertEquals(listOf("$path:1: a PEM private key is committed"), scan())
  }

  @Test
  fun `test a PEM private key on one line or indented is flagged`() {
    val env = "quick-run/dev.env"
    val yaml = "helm-charts/chart/values.yaml"
    write(env, "a=1\nKEY=\"${pem("PRIVATE KEY").replace("\n", "\\n")}\"\n")
    write(yaml, "key: |\n" + pem("PRIVATE KEY").prependIndent("    "))

    assertEquals(
      setOf("$env:2: a PEM private key is committed", "$yaml:2: a PEM private key is committed"),
      scan().toSet(),
    )
  }

  @Test
  fun `test every PEM private key of a file is flagged`() {
    val path = "service/src/main/resources/keys.pem"
    write(path, pem("PRIVATE KEY") + pem("CERTIFICATE") + pem("EC PRIVATE KEY"))

    assertEquals(
      listOf("$path:1: a PEM private key is committed", "$path:7: a PEM private key is committed"),
      scan(),
    )
  }

  @Test
  fun `test a key body is 40 base64 characters or more`() {
    val path = "service/src/main/resources/key.pem"
    write(path, pem("PRIVATE KEY", randomBody(39)))
    assertEquals(emptyList(), scan())

    write(path, pem("PRIVATE KEY", randomBody(40)))
    assertEquals(listOf("$path:1: a PEM private key is committed"), scan())
  }

  @Test
  fun `test a key body may hold every base64 character`() {
    val path = "service/src/main/resources/key.pem"
    write(path, pem("PRIVATE KEY", "Ab+/".repeat(9) + "Ab+="))

    assertEquals(listOf("$path:1: a PEM private key is committed"), scan())
  }

  @Test
  fun `test the body of the next PEM block does not count for a header without a key`() {
    write(
      "service/src/main/resources/chain.pem",
      "-----BEGIN PRIVATE KEY-----\n" + pem("CERTIFICATE"),
    )

    assertEquals(emptyList(), scan())
  }

  @Test
  fun `test a PEM header without a key and public PEM blocks are not flagged`() {
    write(
      "service/src/main/java/Pem.java",
      """
      String BEGIN = "-----BEGIN PRIVATE KEY-----";
      String END = "-----END PRIVATE KEY-----";
      String unrelated = "${randomBody(64)}";
      """
        .trimIndent(),
    )
    write("service/src/main/resources/placeholder.pem", pem("PRIVATE KEY", "<your key>"))
    write("service/src/main/resources/tls.crt", pem("CERTIFICATE"))
    write("service/src/main/resources/key.pub", pem("PUBLIC KEY"))

    assertEquals(emptyList(), scan())
  }

  @Test
  fun `test a keystore is flagged by its extension in any case`() {
    val names =
      listOf("a.jks", "a.jceks", "a.bks", "a.keystore", "a.truststore", "a.p12", "a.pfx", "A.JKS")
    // One directory per file: a.jks and A.JKS are the same file on a case-insensitive disk.
    val paths = names.mapIndexed { index, name -> "service/src/main/resources/$index/$name" }
    paths.forEach { write(it, "binary") }

    assertEquals(paths.map { "$it: a keystore is committed" }.toSet(), scan().toSet())
  }

  @Test
  fun `test keys and keystores are flagged in every scanned tree and ignored in tests`() {
    val scanned =
      listOf(
        "service/src/main/resources",
        "helm-charts/chart",
        "docs/resources/deployment-examples/example",
        "quick-run",
      )
    (scanned + "service/src/test/resources").forEach {
      write("$it/key.pem", pem("PRIVATE KEY"))
      write("$it/store.jks", "binary")
    }

    assertEquals(
      scanned.flatMap { listOf("$it/key.pem", "$it/store.jks") }.toSet(),
      scan().map { it.substringBefore(":") }.toSet(),
    )
  }

  @Test
  fun `test only the exact Kafka test files are exempt and only from the key checks`() {
    val directory = "service-runner/src/main/resources/common/secrets"
    write("$directory/kafka.key", pem("EC PRIVATE KEY") + "seed=${newSeed()}\n")
    listOf("kafka.p12", "kafka.keystore.jks", "kafka.truststore.jks").forEach {
      write("$directory/$it", "binary")
    }
    write("$directory/other.key", pem("EC PRIVATE KEY"))
    write("other/src/main/resources/common/secrets/kafka.p12", "binary")

    assertEquals(
      setOf(
        "$directory/kafka.key:4: a Stellar secret seed is committed",
        "$directory/other.key:1: a PEM private key is committed",
        "other/src/main/resources/common/secrets/kafka.p12: a keystore is committed",
      ),
      scan().toSet(),
    )
  }

  @Test
  fun `test every exempt Kafka test file is still committed`() {
    // Git and not the disk: a generated, ignored file at the same path needs no exemption.
    val git = ProcessBuilder("git", "-C", "..", "ls-files", "--cached").start()
    val committed = git.inputStream.bufferedReader().readLines().toSet()
    assumeTrue(git.waitFor() == 0, "git is not available")

    assertEquals(
      emptySet(),
      CommittedSecretsScanner.KAFKA_TEST_KEY_FILES - committed,
      "remove the exemption together with the file",
    )
  }

  @Test
  fun `test the repository tree has no committed secrets`() {
    CommittedSecretsScanner.assertNoCommittedSecrets(File("..").canonicalFile)
  }

  @Test
  fun `test a file git ignores is not scanned`() {
    val git = ProcessBuilder("git", "-C", tmp.toString(), "init", "-q").start().waitFor()
    assumeTrue(git == 0, "git is not available")
    write(".gitignore", "local.env\n")
    write("quick-run/local.env", "seed=${newSeed()}\n")
    write("quick-run/tracked.env", "seed=${newSeed()}\n")

    assertEquals(listOf("quick-run/tracked.env"), scan().map { it.substringBefore(":") })
  }
}
