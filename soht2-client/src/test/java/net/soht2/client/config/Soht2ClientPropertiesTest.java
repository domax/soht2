/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.client.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import lombok.val;
import net.soht2.client.config.Soht2ClientProperties.CompressionProperties;
import net.soht2.client.config.Soht2ClientProperties.HostProperties;
import net.soht2.common.compress.CompressionType;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.util.unit.DataSize;

class Soht2ClientPropertiesTest {

  private Soht2ClientProperties validProperties() {
    val props = new Soht2ClientProperties();
    props.setUrl(URI.create("http://localhost:8080/api/connection"));
    props.setUsername("user");
    props.setPassword("pass");
    val host = new HostProperties();
    host.setLocalPort(12345);
    host.setRemoteHost("remotehost");
    host.setRemotePort(8080);
    props.getConnections().add(host);
    return props;
  }

  @Test
  void afterPropertiesSet_negative_idle_timeout() {
    val props = validProperties();
    props.setDisconnectOnIdleTimeout(Duration.ofSeconds(-1));
    assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
  }

  @Test
  void afterPropertiesSet_zero_idle_timeout() {
    val props = validProperties();
    assertDoesNotThrow(props::afterPropertiesSet);
  }

  @Test
  void maxHttpConnections_default() {
    assertThat(new Soht2ClientProperties().getMaxHttpConnections()).isEqualTo(100);
  }

  @Test
  void maxHttpConnections_binding() {
    val source =
        new MapConfigurationPropertySource(Map.of("soht2.client.max-http-connections", "4"));
    val props = new Binder(source).bind("soht2.client", Soht2ClientProperties.class).get();
    assertThat(props.getMaxHttpConnections()).isEqualTo(4);
  }

  @Test
  void afterPropertiesSet_zero_max_http_connections() {
    val props = validProperties();
    props.setMaxHttpConnections(0);
    assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
  }

  @Test
  void transport_default() {
    assertThat(new Soht2ClientProperties().getTransport()).isEqualTo(TransportType.DUPLEX);
  }

  @ParameterizedTest
  @CsvSource({"duplex,DUPLEX", "simple,SIMPLE", "SIMPLE,SIMPLE", "stream,STREAM"})
  void transport_binding(String value, TransportType expected) {
    val source = new MapConfigurationPropertySource(Map.of("soht2.client.transport", value));
    val props = new Binder(source).bind("soht2.client", Soht2ClientProperties.class).get();
    assertThat(props.getTransport()).isEqualTo(expected);
  }

  @Test
  void transport_invalid_value() {
    val source = new MapConfigurationPropertySource(Map.of("soht2.client.transport", "legacy"));
    val binder = new Binder(source);
    assertThatThrownBy(() -> binder.bind("soht2.client", Soht2ClientProperties.class))
        .isInstanceOf(BindException.class)
        .hasMessageContaining("soht2.client.transport");
  }

  @Test
  void localHost_default() {
    assertThat(new HostProperties().getLocalHost()).isEqualTo("127.0.0.1");
  }

  @Test
  void localHost_binding() {
    val source =
        new MapConfigurationPropertySource(
            Map.of(
                "soht2.client.connections[0].local-host", "0.0.0.0",
                "soht2.client.connections[0].local-port", "2222"));
    val props = new Binder(source).bind("soht2.client", Soht2ClientProperties.class).get();
    assertThat(props.getConnections())
        .singleElement()
        .extracting(HostProperties::getLocalHost)
        .isEqualTo("0.0.0.0");
  }

  @Test
  void afterPropertiesSet_unresolvable_local_host() {
    val props = validProperties();
    props.getConnections().iterator().next().setLocalHost("no-such-host.invalid");
    assertThatThrownBy(props::afterPropertiesSet)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("local-host")
        .hasMessageContaining("no-such-host.invalid");
  }

  @Test
  void compression_default() {
    val compression = new HostProperties().getCompression();
    assertThat(compression.getType()).isEqualTo(CompressionType.NONE);
    assertThat(compression.getMinRequestSize()).isEqualTo(DataSize.ofKilobytes(2));
  }

  @Test
  void compression_binding() {
    val source =
        new MapConfigurationPropertySource(
            Map.of(
                "soht2.client.connections[0].local-port", "2222",
                "soht2.client.connections[0].compression.type", "gzip",
                "soht2.client.connections[0].compression.min-request-size", "4KB"));
    val props = new Binder(source).bind("soht2.client", Soht2ClientProperties.class).get();
    assertThat(props.getConnections())
        .singleElement()
        .extracting(HostProperties::getCompression)
        .satisfies(c -> {
          assertThat(c.getType()).isEqualTo(CompressionType.GZIP);
          assertThat(c.getMinRequestSize()).isEqualTo(DataSize.ofKilobytes(4));
        });
  }

  @Test
  void compression_partial_binding_keeps_default_min_request_size() {
    val source =
        new MapConfigurationPropertySource(
            Map.of(
                "soht2.client.connections[0].local-port", "2222",
                "soht2.client.connections[0].compression.type", "gzip"));
    val props = new Binder(source).bind("soht2.client", Soht2ClientProperties.class).get();
    assertThat(props.getConnections())
        .singleElement()
        .extracting(HostProperties::getCompression)
        .satisfies(c -> {
          assertThat(c.getType()).isEqualTo(CompressionType.GZIP);
          assertThat(c.getMinRequestSize()).isEqualTo(DataSize.ofKilobytes(2));
        });
  }

  @Test
  void compression_legacy_top_level_key_is_ignored() {
    val source =
        new MapConfigurationPropertySource(
            Map.of(
                "soht2.client.compression.type", "gzip",
                "soht2.client.connections[0].local-port", "2222"));
    val props = new Binder(source).bind("soht2.client", Soht2ClientProperties.class).get();
    assertThat(props.getConnections())
        .singleElement()
        .extracting(h -> h.getCompression().getType())
        .isEqualTo(CompressionType.NONE);
  }

  @Test
  void afterPropertiesSet_null_compression() {
    val props = validProperties();
    props.getConnections().iterator().next().setCompression(null);
    assertThatThrownBy(props::afterPropertiesSet)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("soht2.client.connections[].compression");
  }

  @Test
  void afterPropertiesSet_negative_min_request_size() {
    val props = validProperties();
    val compression = new CompressionProperties();
    compression.setMinRequestSize(DataSize.ofBytes(-1));
    props.getConnections().iterator().next().setCompression(compression);
    assertThatThrownBy(props::afterPropertiesSet)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("soht2.client.connections[].compression.min-request-size");
  }

  @Test
  void stream_defaultsAndBinding() {
    val defaults = new Soht2ClientProperties().getStream();
    assertThat(defaults.getPingInterval()).isEqualTo(Duration.ofSeconds(20));
    assertThat(defaults.getHandshakeTimeout()).isEqualTo(Duration.ofSeconds(10));
    assertThat(defaults.getReceiveWindow()).isEqualTo(DataSize.ofMegabytes(1));

    val source =
        new MapConfigurationPropertySource(
            Map.of(
                "soht2.client.stream.ping-interval", "PT5S",
                "soht2.client.stream.handshake-timeout", "PT2S",
                "soht2.client.stream.receive-window", "256KB"));
    val stream =
        new Binder(source).bind("soht2.client", Soht2ClientProperties.class).get().getStream();
    assertThat(stream.getPingInterval()).isEqualTo(Duration.ofSeconds(5));
    assertThat(stream.getHandshakeTimeout()).isEqualTo(Duration.ofSeconds(2));
    assertThat(stream.getReceiveWindow()).isEqualTo(DataSize.ofKilobytes(256));
  }

  @ParameterizedTest
  @CsvSource({
    "ping-interval,PT0S",
    "ping-interval,-PT1S",
    "handshake-timeout,PT0S",
    "handshake-timeout,-PT1S",
    "receive-window,0B",
    "receive-window,-1B"
  })
  void afterPropertiesSet_non_positive_stream_setting(String property, String value) {
    val props = validProperties();
    val stream = props.getStream();
    switch (property) {
      case "ping-interval" -> stream.setPingInterval(Duration.parse(value));
      case "handshake-timeout" -> stream.setHandshakeTimeout(Duration.parse(value));
      default -> stream.setReceiveWindow(DataSize.parse(value));
    }
    assertThatThrownBy(props::afterPropertiesSet)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("soht2.client.stream." + property);
  }
}
