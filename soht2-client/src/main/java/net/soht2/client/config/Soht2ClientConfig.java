/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.client.config;

import static java.util.Optional.ofNullable;
import static org.springframework.http.HttpHeaders.*;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;
import static org.springframework.http.MediaType.APPLICATION_OCTET_STREAM_VALUE;

import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.client.service.ConstantPollStrategy;
import net.soht2.client.service.ExponentPollStrategy;
import net.soht2.client.service.LinearPollStrategy;
import net.soht2.client.service.PollStrategy;
import org.apache.logging.log4j.util.Strings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

/**
 * Configuration class for the SOHT2 client.
 *
 * <p>This class is responsible for configuring and instantiating beans required for the SOHT2
 * client. It includes the setup for the REST client and defines the polling strategy based on
 * application properties. The configuration depends on {@link Soht2ClientProperties} for
 * client-specific settings.
 */
@Slf4j
@Data
@Configuration
@EnableConfigurationProperties(Soht2ClientProperties.class)
public class Soht2ClientConfig {

  /** The request header that identifies the non-browser SOHT2 client to the server. */
  public static final String CLIENT_HEADER = "X-SOHT2-Client";

  /** The value of {@link #CLIENT_HEADER}. */
  public static final String CLIENT_VALUE = "soht2-client";

  /**
   * Builds the {@code Authorization} header value from the configured server credentials.
   *
   * @param properties the client properties
   * @return the {@code Basic} header value, or empty when the username or password is not set
   */
  public static Optional<String> basicAuthorization(Soht2ClientProperties properties) {
    return Optional.of(
            Stream.of(properties.getUsername(), properties.getPassword())
                .filter(StringUtils::hasLength)
                .toList())
        .filter(creds -> creds.size() == 2)
        .map(creds -> Strings.join(creds, ':'))
        .map(creds -> "Basic " + Base64.getEncoder().encodeToString(creds.getBytes()));
  }

  @Bean
  RestClient restClient(
      Soht2ClientProperties properties,
      RestClient.Builder restClientBuilder,
      @Autowired(required = false) ClientHttpRequestFactory clientHttpRequestFactory) {
    ofNullable(clientHttpRequestFactory).ifPresent(restClientBuilder::requestFactory);
    restClientBuilder
        .baseUrl(properties.getUrl().toString())
        .defaultHeader(ACCEPT, APPLICATION_JSON_VALUE, APPLICATION_OCTET_STREAM_VALUE)
        .defaultHeader(CLIENT_HEADER, CLIENT_VALUE);
    basicAuthorization(properties)
        .ifPresent(auth -> restClientBuilder.defaultHeader(AUTHORIZATION, auth));

    return restClientBuilder.build();
  }

  @Bean
  PollStrategy pollStrategy(Soht2ClientProperties properties) {
    val poll = properties.getPoll();
    return switch (poll.getStrategy()) {
      case CONSTANT -> ConstantPollStrategy.builder().delay(poll.getMaxDelay()).build();
      case LINEAR ->
          LinearPollStrategy.builder()
              .initialDelay(poll.getInitialDelay())
              .maxDelay(poll.getMaxDelay())
              .build();
      case EXPONENT ->
          ExponentPollStrategy.builder()
              .initialDelay(poll.getInitialDelay())
              .maxDelay(poll.getMaxDelay())
              .factor(poll.getFactor())
              .build();
    };
  }

  @Bean
  ExecutorService threadExecutor(
      @Value("${spring.threads.virtual.enabled:false}") boolean isVirtualThreadsEnabled) {
    log.info("threadExecutor: isVirtualThreadsEnabled={}", isVirtualThreadsEnabled);
    return new TimeoutAwareExecutorService(
        isVirtualThreadsEnabled
            ? Executors.newVirtualThreadPerTaskExecutor()
            : Executors.newCachedThreadPool());
  }
}
