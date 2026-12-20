/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.client.config;

import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.util.concurrent.Executors;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.client.config.Soht2ClientProperties.ProxyProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * Configures the JDK {@code java.net.http} client used only for stream-transport WebSockets.
 *
 * <p>It mirrors the connectivity settings of {@link HttpClientConfig}: it routes through {@code
 * soht2.client.proxy.host} (answering only proxy authentication requests with Basic credentials)
 * and trusts any server certificate and host name when {@code
 * soht2.client.disable-ssl-verification} is set.
 *
 * <p>The JDK client reads two JVM-wide system properties once, when it initializes, so they are set
 * before the client is built and only when the matching feature is configured:
 *
 * <ul>
 *   <li>{@value #TUNNELING_DISABLED_SCHEMES} is cleared, because the JDK disables Basic
 *       authentication for proxy {@code CONNECT} tunneling by default;
 *   <li>{@value #DISABLE_HOSTNAME_VERIFICATION} is set to {@code true}, because a trust-all {@code
 *       SSLContext} alone does not skip host name verification.
 * </ul>
 */
@Slf4j
@Configuration
public class WebSocketClientConfig {

  static final String TUNNELING_DISABLED_SCHEMES = "jdk.http.auth.tunneling.disabledSchemes";
  static final String DISABLE_HOSTNAME_VERIFICATION =
      "jdk.internal.httpclient.disableHostnameVerification";

  @Bean(destroyMethod = "shutdownNow")
  HttpClient soht2StreamHttpClient(Soht2ClientProperties properties) {
    val proxy = properties.getProxy();
    val proxyHost = StringUtils.hasText(proxy.getHost()) ? proxy.getHost() : null;
    val basicAuth = proxyHost != null && StringUtils.hasText(proxy.getUsername());
    log.info(
        "soht2StreamHttpClient: proxy={}, proxyAuth={}, disableSslVerification={}",
        proxyHost != null ? proxyHost + ":" + proxy.getPort() : "none",
        basicAuth ? "basic" : "none",
        properties.isDisableSslVerification());

    if (basicAuth) System.setProperty(TUNNELING_DISABLED_SCHEMES, "");
    if (properties.isDisableSslVerification())
      System.setProperty(DISABLE_HOSTNAME_VERIFICATION, "true");

    val builder =
        HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(properties.getStream().getHandshakeTimeout());
    if (proxyHost != null) {
      builder.proxy(
          ProxySelector.of(InetSocketAddress.createUnresolved(proxyHost, proxy.getPort())));
      if (basicAuth) builder.authenticator(proxyAuthenticator(proxy));
    }
    if (properties.isDisableSslVerification())
      builder.sslContext(HttpClientConfig.trustAllSslContext());
    return builder.build();
  }

  static Authenticator proxyAuthenticator(ProxyProperties proxy) {
    val username = proxy.getUsername();
    val password = proxy.getPassword() != null ? proxy.getPassword() : "";
    return new Authenticator() {
      @Override
      protected PasswordAuthentication getPasswordAuthentication() {
        return getRequestorType() == RequestorType.PROXY
            ? new PasswordAuthentication(username, password.toCharArray())
            : null;
      }
    };
  }
}
