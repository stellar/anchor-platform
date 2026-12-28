package org.stellar.anchor.auth

import io.jsonwebtoken.JwtException
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.MalformedJwtException
import io.jsonwebtoken.UnsupportedJwtException
import io.jsonwebtoken.io.CompressionAlgorithm
import io.mockk.mockk
import java.util.Date
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.TestConstants.Companion.TEST_CLIENT_NAME
import org.stellar.anchor.TestConstants.Companion.TEST_HOME_DOMAIN
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.auth.ApiAuthJwt.CallbackAuthJwt
import org.stellar.anchor.auth.ApiAuthJwt.PlatformAuthJwt
import org.stellar.anchor.auth.JwtService.*
import org.stellar.anchor.auth.MoreInfoUrlJwt.Sep24MoreInfoUrlJwt
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.setupMock
import org.stellar.anchor.util.KeyUtil
import org.stellar.sdk.KeyPair
import org.stellar.walletsdk.horizon.SigningKeyPair
import org.stellar.walletsdk.util.toJava

internal class JwtServiceTest {
  companion object {
    const val TEST_ISS = "test_issuer"
    const val TEST_SUB = "test_sub"
    val TEST_IAT = System.currentTimeMillis() / 1000
    val TEST_EXP = System.currentTimeMillis() / 1000 + 900
    const val TEST_JTI = "test_jti"
    const val TEST_CLIENT_DOMAIN = "test_client_domain"
    const val TEST_ACCOUNT = TestAccounts.USER_ACCOUNT
  }

  lateinit var secretConfig: SecretConfig

  @BeforeEach
  fun setup() {
    secretConfig = mockk()
    secretConfig.setupMock()
  }

  @ValueSource(classes = [Sep10Jwt::class, Sep45Jwt::class])
  @ParameterizedTest
  fun `test apply WebAuthJwt encoding and decoding and make sure the original values are not changed`(
    clazz: Class<out WebAuthJwt>
  ) {
    val jwtService = JwtService(secretConfig)
    val constructor =
      clazz.getConstructor(
        String::class.java,
        String::class.java,
        Long::class.java,
        Long::class.java,
        String::class.java,
        String::class.java,
        String::class.java,
      )
    val token =
      constructor.newInstance(
        TEST_ISS,
        TEST_SUB,
        TEST_IAT,
        TEST_EXP,
        TEST_JTI,
        TEST_CLIENT_DOMAIN,
        null,
      ) as WebAuthJwt
    val cipher = jwtService.encode(token)
    val webAuthJwt = jwtService.decode(cipher, clazz)

    assertEquals(webAuthJwt.iss, token.iss)
    assertEquals(webAuthJwt.sub, token.sub)
    assertEquals(webAuthJwt.iat, token.iat)
    assertEquals(webAuthJwt.exp, token.exp)
    assertEquals(webAuthJwt.jti, token.jti)
    assertEquals(webAuthJwt.clientDomain, token.clientDomain)
    assertEquals(webAuthJwt.account, token.sub)
    assertEquals(webAuthJwt.transactionId, token.jti)
    assertEquals(webAuthJwt.issuer, token.iss)
    assertEquals(webAuthJwt.issuedAt, token.iat)
    assertEquals(webAuthJwt.expiresAt, token.exp)
    assertEquals(null, webAuthJwt.clientName)
    assert(webAuthJwt.hasClientNameClaim())
  }

  @ValueSource(classes = [Sep10Jwt::class, Sep45Jwt::class])
  @ParameterizedTest
  fun `test encoding always carries the client_name claim so a decoded token can tell it apart from one issued before client attribution existed`(
    clazz: Class<out WebAuthJwt>
  ) {
    val jwtService = JwtService(secretConfig)
    val constructor =
      clazz.getConstructor(
        String::class.java,
        String::class.java,
        Long::class.java,
        Long::class.java,
        String::class.java,
        String::class.java,
        String::class.java,
      )
    val attributed =
      constructor.newInstance(
        TEST_ISS,
        TEST_SUB,
        TEST_IAT,
        TEST_EXP,
        TEST_JTI,
        TEST_CLIENT_DOMAIN,
        null
      ) as WebAuthJwt
    attributed.clientName = TEST_CLIENT_NAME
    val decodedAttributed = jwtService.decode(jwtService.encode(attributed), clazz)
    assertEquals(TEST_CLIENT_NAME, decodedAttributed.clientName)
    assert(decodedAttributed.hasClientNameClaim())

    val unattributed =
      constructor.newInstance(
        TEST_ISS,
        TEST_SUB,
        TEST_IAT,
        TEST_EXP,
        TEST_JTI,
        TEST_CLIENT_DOMAIN,
        null
      ) as WebAuthJwt
    val decodedUnattributed = jwtService.decode(jwtService.encode(unattributed), clazz)
    assertEquals(null, decodedUnattributed.clientName)
    assert(decodedUnattributed.hasClientNameClaim())
  }

  @Test
  fun `test apply Sep24MoreInfoUrlJwt encoding and decoding and make sure the original values are not changed`() {
    val jwtService = JwtService(secretConfig)
    val token =
      Sep24MoreInfoUrlJwt(TEST_ACCOUNT, TEST_ISS, TEST_EXP, TEST_CLIENT_DOMAIN, TEST_CLIENT_NAME)
    val cipher = jwtService.encode(token)
    val sep24MoreInfoUrlJwt = jwtService.decode(cipher, Sep24MoreInfoUrlJwt::class.java)

    assertEquals(sep24MoreInfoUrlJwt.sub, token.sub)
    assertEquals(sep24MoreInfoUrlJwt.iss, token.iss)
    assertEquals(sep24MoreInfoUrlJwt.exp, token.exp)
    assertEquals(sep24MoreInfoUrlJwt.claims[CLIENT_DOMAIN], token.claims[CLIENT_DOMAIN])
    assertEquals(sep24MoreInfoUrlJwt.claims[CLIENT_NAME], token.claims[CLIENT_NAME])
  }

  @Test
  fun `test apply Sep24InteractiveUrlJwt encoding and decoding and make sure the original values are not changed`() {
    val jwtService = JwtService(secretConfig)
    val token =
      Sep24InteractiveUrlJwt(
        TEST_ACCOUNT,
        TEST_ISS,
        TEST_EXP,
        TEST_CLIENT_DOMAIN,
        TEST_CLIENT_NAME,
        TEST_HOME_DOMAIN,
      )
    val cipher = jwtService.encode(token)
    val sep24InteractiveUrlJwt = jwtService.decode(cipher, Sep24InteractiveUrlJwt::class.java)

    assertEquals(sep24InteractiveUrlJwt.sub, token.sub)
    assertEquals(sep24InteractiveUrlJwt.iss, token.iss)
    assertEquals(sep24InteractiveUrlJwt.exp, token.exp)
    assertEquals(sep24InteractiveUrlJwt.claims[CLIENT_DOMAIN], token.claims[CLIENT_DOMAIN])
    assertEquals(sep24InteractiveUrlJwt.claims[CLIENT_NAME], token.claims[CLIENT_NAME])
    assertEquals(sep24InteractiveUrlJwt.claims[HOME_DOMAIN], token.claims[HOME_DOMAIN])
  }

  @Test
  fun `make sure decoding bad cipher test throws an error`() {
    val jwtService = JwtService(secretConfig)

    assertThrows<MalformedJwtException> {
      jwtService.decode("This is a bad cipher", Sep10Jwt::class.java)
    }
  }

  @Test
  fun `sep10 token is rejected when decoded as PlatformAuthJwt even when secrets collide`() {
    val sharedSecret = "shared_secret_collision_test_32_chars__"
    val collidingService =
      JwtService(
        "sep6_more_info_unique_secret_32_chars__",
        sharedSecret,
        "sep45_unique_secret_value_32_chars_____",
        "sep24_interactive_unique_secret_32_chars",
        "sep24_more_info_unique_secret_32_chars__",
        "callback_unique_secret_value_32_chars___",
        sharedSecret,
      )

    val sep10Token =
      Sep10Jwt(TEST_ISS, TEST_SUB, TEST_IAT, TEST_EXP, TEST_JTI, TEST_CLIENT_DOMAIN, null)
    val sep10Cipher = collidingService.encode(sep10Token)

    assertThrows<JwtException> { collidingService.decode(sep10Cipher, PlatformAuthJwt::class.java) }
  }

  @Test
  fun `platform token is rejected when decoded as Sep10Jwt even when secrets collide`() {
    val sharedSecret = "shared_secret_collision_test_32_chars__"
    val collidingService =
      JwtService(
        "sep6_more_info_unique_secret_32_chars__",
        sharedSecret,
        "sep45_unique_secret_value_32_chars_____",
        "sep24_interactive_unique_secret_32_chars",
        "sep24_more_info_unique_secret_32_chars__",
        "callback_unique_secret_value_32_chars___",
        sharedSecret,
      )

    val platformToken = PlatformAuthJwt(TEST_IAT, TEST_EXP)
    val platformCipher = collidingService.encode(platformToken)

    assertThrows<JwtException> { collidingService.decode(platformCipher, Sep10Jwt::class.java) }
  }

  private val headerKp = SigningKeyPair(KeyPair.random())

  private fun headerToken(signer: SigningKeyPair, zip: CompressionAlgorithm?): String {
    val builder = Jwts.builder().subject(TEST_SUB).claim("account", TEST_ACCOUNT)
    if (zip != null) builder.compressWith(zip)
    return builder.signWith(signer.toJava().private, Jwts.SIG.EdDSA).compact()
  }

  @ParameterizedTest
  @ValueSource(strings = ["DEF", "GZIP"])
  fun `a header JWT correctly signed by the signing key is refused when it is compressed`(
    zipId: String
  ) {
    val jwtService = JwtService(secretConfig)
    val token = headerToken(headerKp, Jwts.ZIP.get().forKey(zipId))

    val ex =
      assertThrows<SepValidationException> { jwtService.getHeaderJwt(headerKp.address, token) }
    assertEquals("Invalid header signature", ex.message)
  }

  @Test
  fun `an uncompressed header JWT correctly signed by the signing key returns its claims`() {
    val jwtService = JwtService(secretConfig)
    val token = headerToken(headerKp, null)

    val claims = jwtService.getHeaderJwt(headerKp.address, token).payload
    assertEquals(TEST_SUB, claims.subject)
    assertEquals(TEST_ACCOUNT, claims["account"])
  }

  @Test
  fun `a compressed header JWT signed by the wrong key is refused as an invalid signature`() {
    val jwtService = JwtService(secretConfig)
    val token = headerToken(SigningKeyPair(KeyPair.random()), Jwts.ZIP.DEF)

    val ex =
      assertThrows<SepValidationException> { jwtService.getHeaderJwt(headerKp.address, token) }
    assertEquals("Invalid header signature", ex.message)
  }

  @ParameterizedTest
  @ValueSource(strings = ["DEF", "GZIP"])
  fun `a sep10 token signed with the sep10 secret and audience is refused when it is compressed`(
    zipId: String
  ) {
    val sep10Secret = "sep10_unique_secret_value_32_chars_____"
    val jwtService =
      JwtService(
        "sep6_more_info_unique_secret_32_chars__",
        sep10Secret,
        "sep45_unique_secret_value_32_chars_____",
        "sep24_interactive_unique_secret_32_chars",
        "sep24_more_info_unique_secret_32_chars__",
        "callback_unique_secret_value_32_chars___",
        "platform_unique_secret_value_32_chars___",
      )
    fun sep10Cipher(zip: CompressionAlgorithm?): String {
      val builder =
        Jwts.builder()
          .subject(TEST_SUB)
          .issuer(TEST_ISS)
          .expiration(Date((TEST_EXP) * 1000))
          .audience()
          .add(AUD_SEP10)
          .and()
      if (zip != null) builder.compressWith(zip)
      return builder.signWith(KeyUtil.toSecretKeySpecOrNull(sep10Secret), Jwts.SIG.HS256).compact()
    }

    // Control: the same token uncompressed is accepted, so the refusal below is the compression.
    assertEquals(TEST_SUB, jwtService.decode(sep10Cipher(null), Sep10Jwt::class.java).sub)

    val ex =
      assertThrows<UnsupportedJwtException> {
        jwtService.decode(sep10Cipher(Jwts.ZIP.get().forKey(zipId)), Sep10Jwt::class.java)
      }
    assertEquals("Compressed JWTs are not supported", ex.message)
  }

  @Test
  fun `callback token carries exactly the callback_api audience the reference server requires`() {
    val jwtService = JwtService(secretConfig)

    val cipher = jwtService.encode(CallbackAuthJwt(TEST_IAT, TEST_EXP))

    val claims =
      Jwts.parser()
        .verifyWith(KeyUtil.toSecretKeySpecOrNull(secretConfig.callbackAuthSecret))
        .build()
        .parseSignedClaims(cipher)
        .payload
    assertEquals(setOf("callback_api"), claims.audience)
    assertEquals("callback_api", JwtService.AUD_CALLBACK_API)
  }
}
