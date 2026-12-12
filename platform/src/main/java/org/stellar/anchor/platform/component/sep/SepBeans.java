package org.stellar.anchor.platform.component.sep;

import com.google.gson.Gson;
import jakarta.servlet.Filter;
import jakarta.servlet.MultipartConfigElement;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.MultipartConfigFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.converter.json.GsonHttpMessageConverter;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.stellar.anchor.MoreInfoUrlConstructor;
import org.stellar.anchor.api.callback.CustomerIntegration;
import org.stellar.anchor.api.callback.RateIntegration;
import org.stellar.anchor.api.exception.InvalidConfigException;
import org.stellar.anchor.apiclient.PlatformApiClient;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.auth.JwtService;
import org.stellar.anchor.auth.NonceManager;
import org.stellar.anchor.auth.NonceStore;
import org.stellar.anchor.client.ClientFinder;
import org.stellar.anchor.client.ClientService;
import org.stellar.anchor.config.*;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.filter.WebAuthJwtFilter;
import org.stellar.anchor.ledger.LedgerClient;
import org.stellar.anchor.ledger.StellarRpc;
import org.stellar.anchor.platform.condition.OnAllSepsEnabled;
import org.stellar.anchor.platform.condition.OnAnySepsEnabled;
import org.stellar.anchor.platform.config.*;
import org.stellar.anchor.platform.service.SimpleInteractiveUrlConstructor;
import org.stellar.anchor.platform.utils.BoundedGsonHttpMessageConverter;
import org.stellar.anchor.platform.utils.FormBodySizeLimitFilter;
import org.stellar.anchor.platform.utils.KotlinSerializationConverterRemover;
import org.stellar.anchor.platform.utils.MultipartPartHeaderLimitValve;
import org.stellar.anchor.platform.utils.RequestBodyReadDeadlineValve;
import org.stellar.anchor.platform.utils.RequestBodySizeLimitFilter;
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter;
import org.stellar.anchor.sep1.Sep1Service;
import org.stellar.anchor.sep10.Sep10Service;
import org.stellar.anchor.sep12.Sep12Service;
import org.stellar.anchor.sep24.InteractiveUrlConstructor;
import org.stellar.anchor.sep24.Sep24Service;
import org.stellar.anchor.sep24.Sep24TransactionStore;
import org.stellar.anchor.sep31.Sep31CustomerIdOwnerStore;
import org.stellar.anchor.sep31.Sep31Service;
import org.stellar.anchor.sep31.Sep31TransactionStore;
import org.stellar.anchor.sep38.Sep38QuoteStore;
import org.stellar.anchor.sep38.Sep38Service;
import org.stellar.anchor.sep45.Sep45Service;
import org.stellar.anchor.sep6.Sep6Service;
import org.stellar.anchor.sep6.Sep6TransactionStore;
import org.stellar.anchor.util.ExchangeAmountsCalculator;
import org.stellar.anchor.util.SepRequestValidator;

/** SEP configurations */
@Configuration
public class SepBeans {

  /**********************************
   * SEP configurations
   */
  @Bean
  @ConfigurationProperties(prefix = "sep1")
  Sep1Config sep1Config() {
    return new PropertySep1Config();
  }

  @Bean
  @ConfigurationProperties(prefix = "sep10")
  Sep10Config sep10Config(
      StellarNetworkConfig stellarNetworkConfig,
      SecretConfig secretConfig,
      ClientService clientService) {
    return new PropertySep10Config(stellarNetworkConfig, clientService, secretConfig);
  }

  @Bean
  @ConfigurationProperties(prefix = "sep12")
  Sep12Config sep12Config(CallbackApiConfig callbackApiConfig) {
    return new PropertySep12Config(callbackApiConfig);
  }

  @Bean
  @ConfigurationProperties(prefix = "sep38")
  Sep38Config sep38Config() {
    return new PropertySep38Config();
  }

  @Bean
  @ConfigurationProperties(prefix = "rate-limit")
  RateLimitConfig rateLimitConfig() {
    return new PropertyRateLimitConfig();
  }

  @Bean
  TransactionCreationRateLimiter transactionCreationRateLimiter(RateLimitConfig rateLimitConfig) {
    return new TransactionCreationRateLimiter(rateLimitConfig);
  }

  @Bean
  @ConfigurationProperties(prefix = "sep45")
  Sep45Config sep45Config(
      StellarNetworkConfig stellarNetworkConfig,
      SecretConfig secretConfig,
      ClientService clientService) {
    return new PropertySep45Config(stellarNetworkConfig, secretConfig, clientService);
  }

  @Bean
  public FilterRegistrationBean<RequestBodySizeLimitFilter> sepRequestBodySizeLimitFilter(
      SepServerConfig sepServerConfig) throws InvalidConfigException {
    long maxRequestBodySize = sepServerConfig.getMaxRequestBodySize();
    if (maxRequestBodySize <= 0) {
      throw new InvalidConfigException(
          "sep_server.max_request_body_size must be a positive number of bytes");
    }
    return RequestBodySizeLimitFilter.registration(maxRequestBodySize);
  }

  @Bean
  public MultipartConfigElement sepMultipartConfigElement(SepServerConfig sepServerConfig)
      throws InvalidConfigException {
    long maxRequestBodySize = sepServerConfig.getMaxRequestBodySize();
    if (maxRequestBodySize <= 0) {
      throw new InvalidConfigException(
          "sep_server.max_request_body_size must be a positive number of bytes");
    }
    MultipartConfigFactory factory = new MultipartConfigFactory();
    factory.setMaxFileSize(DataSize.ofBytes(maxRequestBodySize));
    factory.setMaxRequestSize(DataSize.ofBytes(maxRequestBodySize));
    return factory.createMultipartConfig();
  }

  @Bean
  public FilterRegistrationBean<FormBodySizeLimitFilter> formBodySizeLimitFilter(
      SepServerConfig sepServerConfig) throws InvalidConfigException {
    long maxFormBodySize = sepServerConfig.getMaxFormBodySize();
    if (maxFormBodySize <= 0) {
      throw new InvalidConfigException(
          "sep_server.max_form_body_size must be a positive number of bytes");
    }
    FilterRegistrationBean<FormBodySizeLimitFilter> registrationBean =
        new FilterRegistrationBean<>();
    registrationBean.setFilter(new FormBodySizeLimitFilter(maxFormBodySize));
    registrationBean.addUrlPatterns("/*");
    // Must run before Spring's FormContentFilter, which parses the form body.
    registrationBean.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return registrationBean;
  }

  /**
   * Binds every SEP server JSON body through a reader that refuses a body as soon as it holds too
   * many values or nests too deep. A bean of this type replaces Spring Boot's own Gson converter.
   */
  @Bean
  public GsonHttpMessageConverter sepBoundedGsonHttpMessageConverter(
      Gson gson, SepServerConfig sepServerConfig) throws InvalidConfigException {
    if (sepServerConfig.getMaxJsonNodes() <= 0) {
      throw new InvalidConfigException("sep_server.max_json_nodes must be positive");
    }
    if (sepServerConfig.getMaxJsonDepth() <= 0) {
      throw new InvalidConfigException("sep_server.max_json_depth must be positive");
    }
    // The RPC batch and PATCH /transactions limits apply to types the SEP server never binds.
    return new BoundedGsonHttpMessageConverter(
        gson,
        BoundedGsonHttpMessageConverter.Limits.builder()
            .maxNodes(sepServerConfig.getMaxJsonNodes())
            .maxDepth(sepServerConfig.getMaxJsonDepth())
            .build());
  }

  /**
   * Keeps Spring's Kotlin serialization converters from reading a SEP server body ahead of {@link
   * #sepBoundedGsonHttpMessageConverter}: they read a plain map without any limit.
   */
  @Bean
  public WebMvcConfigurer sepKotlinSerializationConverterRemover() {
    return new KotlinSerializationConverterRemover();
  }

  /**
   * Limit the total time a request body may take to arrive. See {@link
   * RequestBodyReadDeadlineValve}.
   */
  @Bean
  public WebServerFactoryCustomizer<TomcatServletWebServerFactory>
      requestBodyReadDeadlineCustomizer(SepServerConfig sepServerConfig)
          throws InvalidConfigException {
    long seconds = sepServerConfig.getRequestBodyReadTimeoutSeconds();
    if (seconds <= 0) {
      throw new InvalidConfigException(
          "sep_server.request_body_read_timeout_seconds must be a positive number of seconds");
    }
    return RequestBodyReadDeadlineValve.customizer(seconds);
  }

  /**
   * Refuse a multipart part with more than {@code sep_server.max_part_header_lines} header lines,
   * or one that nests a multipart/mixed body, before Tomcat parses it. See {@link
   * MultipartPartHeaderLimitValve}.
   */
  @Bean
  public WebServerFactoryCustomizer<TomcatServletWebServerFactory>
      multipartPartHeaderLimitValveCustomizer(SepServerConfig sepServerConfig)
          throws InvalidConfigException {
    int maxPartHeaderLines = sepServerConfig.getMaxPartHeaderLines();
    if (maxPartHeaderLines <= 0) {
      throw new InvalidConfigException(
          "sep_server.max_part_header_lines must be a positive number");
    }
    return MultipartPartHeaderLimitValve.customizer(maxPartHeaderLines);
  }

  /**
   * Parse multipart bodies only on the SEP routes that accept them. The name replaces the resolver
   * of Boot's multipart auto-configuration. See {@link SepRouteMultipartResolver}.
   */
  @Bean(name = "multipartResolver")
  public MultipartResolver multipartResolver() {
    return new SepRouteMultipartResolver();
  }

  /**
   * Bounds what Tomcat reads of a form-encoded POST ({@code getParameter} parses it from the
   * connector's own buffer, past {@link RequestBodySizeLimitFilter}, chunked or not) and how many
   * parameters it builds. It runs last: Boot's own customizer sets {@code maxPostSize} from {@code
   * server.tomcat.max-http-form-post-size} (2 MiB) and would overwrite this one otherwise.
   */
  @Bean
  public SepTomcatFormLimitsCustomizer sepTomcatFormLimitsCustomizer(
      SepServerConfig sepServerConfig) throws InvalidConfigException {
    long maxFormBodySize = sepServerConfig.getMaxFormBodySize();
    if (maxFormBodySize <= 0 || maxFormBodySize > Integer.MAX_VALUE) {
      throw new InvalidConfigException(
          "sep_server.max_form_body_size must be a positive number of bytes, at most "
              + Integer.MAX_VALUE);
    }
    int maxParameterCount = sepServerConfig.getMaxParameterCount();
    if (maxParameterCount <= 0) {
      throw new InvalidConfigException("sep_server.max_parameter_count must be a positive number");
    }
    return new SepTomcatFormLimitsCustomizer((int) maxFormBodySize, maxParameterCount);
  }

  public static class SepTomcatFormLimitsCustomizer
      implements WebServerFactoryCustomizer<TomcatServletWebServerFactory>, Ordered {
    private final int maxFormBodySize;
    private final int maxParameterCount;

    SepTomcatFormLimitsCustomizer(int maxFormBodySize, int maxParameterCount) {
      this.maxFormBodySize = maxFormBodySize;
      this.maxParameterCount = maxParameterCount;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
      factory.addConnectorCustomizers(
          connector -> {
            connector.setMaxPostSize(maxFormBodySize);
            connector.setMaxParameterCount(maxParameterCount);
            // Tomcat 10.1.62 (gradle.properties) limits multipart parts apart from
            // maxParameterCount
            // (default 50; 10.1.19 had no such limit). Keep both on the same value so
            // max_parameter_count bounds them.
            connector.setMaxPartCount(maxParameterCount);
          });
    }

    @Override
    public int getOrder() {
      return Ordered.LOWEST_PRECEDENCE;
    }
  }

  /**
   * Register sep-10 token filter.
   *
   * @return Spring Filter Registration Bean
   */
  @Bean
  public FilterRegistrationBean<Filter> sep10TokenFilter(
      JwtService jwtService, Sep38Config sep38Config) {
    FilterRegistrationBean<Filter> registrationBean = new FilterRegistrationBean<>();
    registrationBean.setFilter(new WebAuthJwtFilter(jwtService));
    registrationBean.addUrlPatterns("/sep6/deposit/*");
    registrationBean.addUrlPatterns("/sep6/deposit-exchange/*");
    registrationBean.addUrlPatterns("/sep6/withdraw/*");
    registrationBean.addUrlPatterns("/sep6/withdraw-exchange/*");
    registrationBean.addUrlPatterns("/sep6/transaction/*");
    registrationBean.addUrlPatterns("/sep6/transactions/*");
    registrationBean.addUrlPatterns("/sep12/*");
    registrationBean.addUrlPatterns("/sep24/transaction/*");
    registrationBean.addUrlPatterns("/sep24/transactions/*");
    registrationBean.addUrlPatterns("/sep31/transactions");
    registrationBean.addUrlPatterns("/sep31/transactions/*");
    registrationBean.addUrlPatterns("/sep38/quote");
    registrationBean.addUrlPatterns("/sep38/quote/*");
    if (sep38Config.isAuthEnforced()) {
      registrationBean.addUrlPatterns("/sep38/info");
      registrationBean.addUrlPatterns("/sep38/price");
      registrationBean.addUrlPatterns("/sep38/prices");
    }
    return registrationBean;
  }

  @Bean
  @OnAllSepsEnabled(seps = {"sep1"})
  Sep1Service sep1Service(Sep1Config sep1Config) {
    return new Sep1Service(sep1Config);
  }

  @Bean
  @OnAnySepsEnabled(seps = {"sep6", "sep10", "sep24", "sep31", "sep45"})
  ClientFinder clientFinder(Sep10Config sep10Config, ClientService clientService) {
    return new ClientFinder(sep10Config, clientService);
  }

  @Bean
  @OnAnySepsEnabled(seps = {"sep6", "sep24"})
  SepRequestValidator sepRequestValidator(AssetService assetService, ClientService clientService) {
    return new SepRequestValidator(assetService, clientService);
  }

  @Bean
  Clock systemClock() {
    return Clock.systemUTC();
  }

  @Bean
  @OnAnySepsEnabled(seps = {"sep10", "sep45"})
  NonceManager nonceService(NonceStore nonceStore, Clock clock) {
    return new NonceManager(nonceStore, clock);
  }

  @Bean
  @OnAllSepsEnabled(seps = {"sep6"})
  Sep6Service sep6Service(
      LanguageConfig languageConfig,
      Sep6Config sep6Config,
      AssetService assetService,
      SepRequestValidator requestValidator,
      Sep6TransactionStore txnStore,
      EventService eventService,
      Clock clock,
      Sep38QuoteStore sep38QuoteStore,
      @Qualifier("sep6MoreInfoUrlConstructor") MoreInfoUrlConstructor sep6MoreInfoUrlConstructor) {
    return new Sep6Service(
        languageConfig,
        sep6Config,
        assetService,
        requestValidator,
        txnStore,
        exchangeAmountsCalculator(sep38QuoteStore, clock),
        eventService,
        sep6MoreInfoUrlConstructor);
  }

  @Bean
  @OnAllSepsEnabled(seps = {"sep10"})
  Sep10Service sep10Service(
      StellarNetworkConfig stellarNetworkConfig,
      SecretConfig secretConfig,
      Sep10Config sep10Config,
      LedgerClient ledgerClient,
      JwtService jwtService,
      ClientFinder clientFinder,
      NonceManager nonceManager) {
    return new Sep10Service(
        stellarNetworkConfig,
        secretConfig,
        sep10Config,
        ledgerClient,
        jwtService,
        clientFinder,
        nonceManager);
  }

  @Bean
  @OnAllSepsEnabled(seps = {"sep12"})
  Sep12Service sep12Service(
      CustomerIntegration customerIntegration,
      PlatformApiClient platformApiClient,
      EventService eventService,
      Sep31CustomerIdOwnerStore sep31CustomerIdOwnerStore,
      ClientService clientService) {
    return new Sep12Service(
        customerIntegration,
        platformApiClient,
        eventService,
        sep31CustomerIdOwnerStore,
        clientService);
  }

  @Bean
  @OnAnySepsEnabled(seps = {"sep6", "sep24", "sep31"})
  ExchangeAmountsCalculator exchangeAmountsCalculator(
      Sep38QuoteStore sep38QuoteStore, Clock clock) {
    return new ExchangeAmountsCalculator(sep38QuoteStore, clock);
  }

  @Bean
  @OnAllSepsEnabled(seps = {"sep24"})
  Sep24Service sep24Service(
      LanguageConfig languageConfig,
      StellarNetworkConfig stellarNetworkConfig,
      Sep24Config sep24Config,
      AssetService assetService,
      SepRequestValidator requestValidator,
      JwtService jwtService,
      Sep24TransactionStore sep24TransactionStore,
      EventService eventService,
      Clock clock,
      InteractiveUrlConstructor interactiveUrlConstructor,
      @Qualifier("sep24MoreInfoUrlConstructor") MoreInfoUrlConstructor sep24MoreInfoUrlConstructor,
      Sep38QuoteStore sep38QuoteStore) {
    return new Sep24Service(
        languageConfig,
        stellarNetworkConfig,
        sep24Config,
        assetService,
        requestValidator,
        jwtService,
        sep24TransactionStore,
        eventService,
        interactiveUrlConstructor,
        sep24MoreInfoUrlConstructor,
        exchangeAmountsCalculator(sep38QuoteStore, clock));
  }

  @Bean
  InteractiveUrlConstructor interactiveUrlConstructor(
      AssetService assetService,
      ClientService clientService,
      PropertySep24Config sep24Config,
      CustomerIntegration customerIntegration,
      JwtService jwtService,
      Sep31CustomerIdOwnerStore sep31CustomerIdOwnerStore) {
    return new SimpleInteractiveUrlConstructor(
        assetService,
        clientService,
        sep24Config,
        customerIntegration,
        jwtService,
        sep31CustomerIdOwnerStore);
  }

  @Bean
  @OnAllSepsEnabled(seps = {"sep31"})
  Sep31Service sep31Service(
      LanguageConfig languageConfig,
      Sep31Config sep31Config,
      Sep31TransactionStore sep31TransactionStore,
      Sep38QuoteStore sep38QuoteStore,
      AssetService assetService,
      RateIntegration rateIntegration,
      Clock clock,
      EventService eventService,
      Sep31CustomerIdOwnerStore sep31CustomerIdOwnerStore,
      CustomerIntegration customerIntegration,
      ClientService clientService) {
    return new Sep31Service(
        languageConfig,
        sep31Config,
        sep31TransactionStore,
        sep38QuoteStore,
        assetService,
        rateIntegration,
        eventService,
        clock,
        exchangeAmountsCalculator(sep38QuoteStore, clock),
        sep31CustomerIdOwnerStore,
        customerIntegration,
        clientService);
  }

  @Bean
  @OnAllSepsEnabled(seps = {"sep38"})
  Sep38Service sep38Service(
      Sep38Config sep38Config,
      AssetService assetService,
      RateIntegration rateIntegration,
      Sep38QuoteStore sep38QuoteStore,
      EventService eventService) {
    return new Sep38Service(
        sep38Config, assetService, rateIntegration, sep38QuoteStore, eventService);
  }

  @Bean
  @OnAnySepsEnabled(seps = {"sep45"})
  Sep45Service sep45Service(
      StellarNetworkConfig stellarNetworkConfig,
      SecretConfig secretConfig,
      Sep45Config sep45Config,
      LedgerClient ledgerClient,
      NonceManager nonceManager,
      JwtService jwtService,
      ClientFinder clientFinder) {
    assert (ledgerClient instanceof StellarRpc);
    return new Sep45Service(
        stellarNetworkConfig,
        secretConfig,
        sep45Config,
        (StellarRpc) ledgerClient,
        nonceManager,
        jwtService,
        clientFinder);
  }
}
