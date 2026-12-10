package org.stellar.anchor.platform.configurator

import java.util.Properties

/** Lets tests outside this package read the Spring properties the SEP server adapter writes. */
object SepServerConfigAdapterAccess {
  fun springProps(config: ConfigMap): Properties {
    val adapter = SepServerConfigAdapter()
    adapter.validate(config)
    adapter.updateSpringEnv(config)
    return Properties().apply { putAll(adapter.props) }
  }
}
