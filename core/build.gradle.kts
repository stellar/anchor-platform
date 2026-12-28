// The alias call in plugins scope produces IntelliJ false error which is suppressed here.
@Suppress("DSL_SCOPE_VIOLATION")
plugins {
  `java-library`
  alias(libs.plugins.kotlin.jvm)
}

dependencies {
  compileOnly(libs.servlet.api)
  compileOnly(libs.slf4j.api)

  api(libs.lombok)

  annotationProcessor(libs.lombok)

  implementation(libs.apache.commons.lang3)
  implementation(libs.bcastle)
  implementation(libs.bcutil)
  implementation(libs.commons.beanutils)
  implementation(libs.commons.codec)
  implementation(libs.commons.io)
  implementation(libs.dnsjava)
  implementation(libs.google.gson)
  implementation(libs.httpclient)
  implementation(libs.jakarta.annotation.api)
  implementation(libs.jakarta.transaction.api)
  implementation(libs.jakarta.validation.api)
  implementation(libs.jjwt)
  implementation(libs.log4j2.core)
  implementation(libs.micrometer.prometheus)
  implementation(libs.okhttp3)
  implementation(libs.snakeyaml)
  implementation(libs.spring.context)
  implementation(libs.spring.data.commons)
  implementation(variantOf(libs.java.stellar.sdk) { classifier("uber") })

  implementation(project(":api-schema"))
  implementation(project(":lib-util"))

  testImplementation(libs.coroutines.core)
  testImplementation(libs.jackson.annotations)
  testImplementation(libs.okhttp3.mockserver)
  testImplementation(libs.okhttp3.tls)
  testImplementation(libs.servlet.api)
  testImplementation(libs.slf4j.api)
  testImplementation(libs.stellar.wallet.sdk)
  testImplementation(testFixtures(project(":api-schema")))
}
