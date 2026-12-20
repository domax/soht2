/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.client.config;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import lombok.Data;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import net.soht2.common.compress.CompressionType;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.Assert;
import org.springframework.util.unit.DataSize;

/**
 * Configuration properties for the SOHT2 client.
 *
 * <p>This class holds the properties required to connect to a SOHT2 server, including the server
 * URL, authentication credentials, socket timeout, read buffer size, polling strategy, and host
 * properties for connections.
 */
@Slf4j
@Data
@ConfigurationProperties("soht2.client")
public class Soht2ClientProperties implements InitializingBean {

  /**
   * Properties for each host connection.
   *
   * <p>This class holds the properties for a single host connection, including the local bind
   * address, local port, remote host, and remote port.
   */
  @Data
  public static class HostProperties {
    /**
     * The local address (host name or IP) the local port is bound to. Defaults to the IPv4
     * loopback, so only applications on the same machine can use the tunnel. Use {@code 0.0.0.0} or
     * {@code ::} to accept connections from other hosts.
     */
    private String localHost = "127.0.0.1";

    /** The port number on the local machine to listen on. */
    private int localPort;

    /** The host name or IP address of the remote machine. */
    private String remoteHost;

    /** The port number on the remote machine to connect to. */
    private int remotePort;

    /**
     * Compression of tunnel requests for this connection. Defaults to no compression, which suits
     * encrypted or already compressed traffic (e.g. SSH, TLS).
     */
    private CompressionProperties compression = new CompressionProperties();
  }

  /** Defines the strategy for polling the server for updates. */
  public enum PollStrategyType {
    /** Polling strategy that uses a constant delay between requests. */
    CONSTANT,
    /** Polling strategy that increases the delay linearly with each request. */
    LINEAR,
    /** Polling strategy that increases the delay exponentially with each request. */
    EXPONENT
  }

  /**
   * Properties for request compression of a single connection.
   *
   * <p>This class holds the properties related to request compression, including what is a
   * compression type, and the minimum request size for compression to be applied. They are set per
   * connection in {@code soht2.client.connections[].compression}.
   */
  @Data
  public static class CompressionProperties {

    /**
     * Whether request compression is enabled or, if enabled, which encoding is used.
     *
     * <p>In the case of DEFLATE, only client requests are compressed, while server responses are
     * not. In the case of GZIP, both client requests and server responses are compressed.
     */
    private CompressionType type = CompressionType.NONE;

    /** The threshold size in bytes above which compression is applied. */
    private DataSize minRequestSize = DataSize.ofKilobytes(2);
  }

  /**
   * Properties for polling configuration.
   *
   * <p>This class holds the properties related to polling the server, including initial delay,
   * maximum delay, and factor for exponential backoff.
   */
  @Data
  public static class PollProperties {
    /** The strategy for polling the server for updates. */
    private PollStrategyType strategy = PollStrategyType.EXPONENT;

    /** The initial delay before the first poll request. Used in LINEAR and EXPONENT strategies. */
    private Duration initialDelay = Duration.ofMillis(100);

    /** The maximum delay between poll requests. Used in all supported strategies. */
    private Duration maxDelay = Duration.ofSeconds(1);

    /** The factor by which the delay increases for EXPONENT strategy. */
    private int factor = 5;
  }

  @Data
  public static class ProxyProperties {
    /** The host name or IP address of the proxy server. If omitted, then proxy won't be used. */
    private String host;

    /** The port number of the proxy server. */
    private int port = 3128;

    /**
     * The optional username for Basic authentication with the proxy server. If omitted, then a
     * proxy without authentication will be used.
     */
    private String username;

    /**
     * The optional password for authentication with the proxy server. We don't recommend setting
     * this property in your configuration file, use environment variable
     * SOHT2_CLIENT_PROXY_PASSWORD instead.
     */
    @ToString.Exclude private String password;
  }

  /**
   * Properties of the stream transport ({@code soht2.client.transport: stream}).
   *
   * <p>The stream transport carries both directions of a session over one WebSocket.
   */
  @Data
  public static class StreamProperties {
    /**
     * The interval of WebSocket pings on a stream session that has sent nothing for this long. The
     * session fails when no message arrives from the server for two intervals.
     */
    private Duration pingInterval = Duration.ofSeconds(20);

    /**
     * The maximum time to wait for the WebSocket upgrade; on timeout the session falls back to
     * duplex (or simple) on the same connection.
     */
    private Duration handshakeTimeout = Duration.ofSeconds(10);

    /**
     * The reception window of a stream session: the maximum amount of server data that may be in
     * flight or queued for the local connection.
     */
    private DataSize receiveWindow = DataSize.ofMegabytes(1);
  }

  /** The URL of the SOHT2 server API. */
  private URI url = URI.create("http://localhost:8080/api/connection");

  /** The optional username for basic authentication with the SOHT2 server. */
  private String username;

  /** The optional password for basic authentication with the SOHT2 server. */
  @ToString.Exclude private String password;

  /** The base simple-transport local-read wait; active downloads use a short probe instead. */
  private Duration socketReadTimeout = Duration.ofMillis(100);

  /** The size of the read buffer for incoming data. */
  private DataSize readBufferSize = DataSize.ofMegabytes(1);

  /** The list of host properties for connections to be established. */
  private Set<HostProperties> connections = new HashSet<>();

  /**
   * The transport used to tunnel sessions: {@code duplex} (default), {@code simple}, or {@code
   * stream}.
   */
  private TransportType transport = TransportType.DUPLEX;

  /** Properties of the stream transport. */
  private StreamProperties stream = new StreamProperties();

  /** Properties for polling configuration. Used by the simple transport only. */
  private PollProperties poll = new PollProperties();

  /** Properties for proxy configuration. */
  private ProxyProperties proxy = new ProxyProperties();

  /**
   * Whether to disable SSL verification.
   *
   * <p>This property is used to disable SSL certificate verification for HTTPS connections. It is
   * useful for development and testing purposes but should not be used in production environments.
   */
  private boolean disableSslVerification = false;

  /**
   * The duration after which idle connections will be disconnected. Zero duration means no timeout,
   * and connections will remain open indefinitely.
   */
  private Duration disconnectOnIdleTimeout = Duration.ZERO;

  /**
   * The maximum number of concurrent HTTP connections to the SOHT2 server (both in total and per
   * route). It is applied to the HTTP client in every mode: direct, proxy, and SSL verification
   * disabled.
   */
  private int maxHttpConnections = 100;

  @Override
  public void afterPropertiesSet() {
    log.debug("afterPropertiesSet: {}", this);
    Assert.notNull(url, "SOHT2 server URL must be defined in soht2.client.url");
    Assert.hasText(username, "SOHT2 server username must be defined in soht2.client.username");
    Assert.hasText(password, "SOHT2 server password must be defined in soht2.client.password");
    Assert.notEmpty(
        connections, "At least one connection must be defined in soht2.client.connections");
    Assert.isTrue(
        !disconnectOnIdleTimeout.isNegative(),
        "soht2.client.disconnect-on-idle-timeout must not be negative");
    Assert.isTrue(
        maxHttpConnections >= 1, "soht2.client.max-http-connections must be greater than 0");
    connections.forEach(c -> {
      validateLocalHost(c.getLocalHost());
      validateCompression(c.getCompression());
    });
    validateStream(stream);
  }

  private static void validateStream(StreamProperties stream) {
    Assert.notNull(stream, "soht2.client.stream must not be null");
    Assert.isTrue(
        isPositive(stream.getPingInterval()),
        "soht2.client.stream.ping-interval must be greater than 0");
    Assert.isTrue(
        isPositive(stream.getHandshakeTimeout()),
        "soht2.client.stream.handshake-timeout must be greater than 0");
    Assert.isTrue(
        stream.getReceiveWindow() != null && stream.getReceiveWindow().toBytes() > 0,
        "soht2.client.stream.receive-window must be greater than 0");
  }

  private static boolean isPositive(Duration duration) {
    return duration != null && duration.isPositive();
  }

  private static void validateCompression(CompressionProperties compression) {
    Assert.notNull(compression, "soht2.client.connections[].compression must not be null");
    Assert.notNull(
        compression.getType(), "soht2.client.connections[].compression.type must not be null");
    Assert.notNull(
        compression.getMinRequestSize(),
        "soht2.client.connections[].compression.min-request-size must not be null");
    Assert.isTrue(
        !compression.getMinRequestSize().isNegative(),
        "soht2.client.connections[].compression.min-request-size must not be negative");
  }

  @SuppressWarnings("ResultOfMethodCallIgnored")
  private static void validateLocalHost(String localHost) {
    Assert.hasText(localHost, "soht2.client.connections[].local-host must not be empty");
    try {
      InetAddress.getByName(localHost);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException(
          "soht2.client.connections[].local-host '" + localHost + "' cannot be resolved", e);
    }
  }
}
