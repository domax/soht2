/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.client.config;

import static net.soht2.client.config.WebSocketClientConfig.DISABLE_HOSTNAME_VERIFICATION;
import static net.soht2.client.config.WebSocketClientConfig.TUNNELING_DISABLED_SCHEMES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.FileInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import lombok.val;
import net.soht2.client.test.ConnectProxyStub;
import net.soht2.client.test.UTHelper;
import net.soht2.client.test.WsStubServer;
import net.soht2.client.test.WsStubServer.Message;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Verifies the JDK WebSocket client in direct, Basic-auth proxy, and trust-all TLS modes.
 *
 * <p>The JDK client reads its JVM-wide system properties once, so this class runs in its own JVM
 * (the {@code jdkHttpClientTest} Gradle task) where no other test touched {@code java.net.http},
 * and the first test configures both proxy authentication and trust-all TLS.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WebSocketClientConfigTest {

  private static final String STORE_PASSWORD = "changeit";

  @TempDir static Path tempDir;
  private static WsStubServer wsServer;
  private static WsStubServer wssServer;

  @BeforeAll
  static void startServers() throws Exception {
    val keyStorePath = tempDir.resolve("self-signed.p12");
    val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
    val process =
        new ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias",
                "stub",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "1",
                "-dname",
                "CN=self-signed.invalid",
                "-storetype",
                "PKCS12",
                "-keystore",
                keyStorePath.toString(),
                "-storepass",
                STORE_PASSWORD)
            .redirectErrorStream(true)
            .start();
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).isZero();
    val keyStore = KeyStore.getInstance("PKCS12");
    try (val in = new FileInputStream(keyStorePath.toFile())) {
      keyStore.load(in, STORE_PASSWORD.toCharArray());
    }
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(keyStore, STORE_PASSWORD.toCharArray());
    val sslContext = SSLContext.getInstance("TLS");
    sslContext.init(kmf.getKeyManagers(), null, null);

    WsStubServer.Handler echo =
        conn -> {
          while (true) {
            val msg = conn.read();
            if (msg.opcode() == Message.CLOSE) {
              conn.sendClose(1000, "");
              return;
            }
            conn.sendBinary(msg.payload());
          }
        };
    wsServer = new WsStubServer(echo);
    wssServer = new WsStubServer(echo, sslContext, true);
  }

  @AfterAll
  static void stopServers() throws Exception {
    if (wsServer != null) wsServer.close();
    if (wssServer != null) wssServer.close();
  }

  private static Soht2ClientProperties properties(Consumer<Soht2ClientProperties> customizer) {
    val host = new Soht2ClientProperties.HostProperties();
    host.setLocalPort(22222);
    host.setRemoteHost("localhost");
    host.setRemotePort(22);
    val props = new Soht2ClientProperties();
    props.setUsername("user");
    props.setPassword("secret");
    props.setConnections(Set.of(host));
    props.getStream().setHandshakeTimeout(Duration.ofSeconds(5));
    customizer.accept(props);
    return props;
  }

  private static ApplicationContextRunner contextRunner(Soht2ClientProperties properties) {
    return new ApplicationContextRunner()
        .withUserConfiguration(WebSocketClientConfig.class)
        .withBean(Soht2ClientProperties.class, () -> properties);
  }

  private static void assertEcho(HttpClient client, String uri) throws Exception {
    val payload = UTHelper.createBinData(300_000);
    val received = new CompletableFuture<byte[]>();
    val buffer = new java.io.ByteArrayOutputStream();
    val ws =
        client
            .newWebSocketBuilder()
            .buildAsync(
                URI.create(uri),
                new WebSocket.Listener() {
                  @Override
                  public CompletionStage<?> onBinary(
                      WebSocket webSocket, ByteBuffer data, boolean last) {
                    val bytes = new byte[data.remaining()];
                    data.get(bytes);
                    buffer.writeBytes(bytes);
                    if (last) received.complete(buffer.toByteArray());
                    webSocket.request(1);
                    return null;
                  }

                  @Override
                  public void onError(WebSocket webSocket, Throwable error) {
                    received.completeExceptionally(error);
                  }
                })
            .get(10, TimeUnit.SECONDS);
    ws.sendBinary(ByteBuffer.wrap(payload), true).get(5, TimeUnit.SECONDS);
    assertThat(received.get(5, TimeUnit.SECONDS)).isEqualTo(payload);
    ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
  }

  private static String wsUrl() {
    return "ws://127.0.0.1:" + wsServer.port() + "/api/connection/x/stream";
  }

  private static String wssUrl() {
    return "wss://127.0.0.1:" + wssServer.port() + "/api/connection/x/stream";
  }

  @Test
  @Order(1)
  void basicAuthProxy_withTrustAll_tunnelsWsAndWss() throws Exception {
    try (val proxy = new ConnectProxyStub("proxy-user", "proxy-secret")) {
      contextRunner(
              properties(p -> {
                p.getProxy().setHost("127.0.0.1");
                p.getProxy().setPort(proxy.port());
                p.getProxy().setUsername("proxy-user");
                p.getProxy().setPassword("proxy-secret");
                p.setDisableSslVerification(true);
              }))
          .run(context -> {
            assertThat(System.getProperty(TUNNELING_DISABLED_SCHEMES)).isEmpty();
            assertThat(System.getProperty(DISABLE_HOSTNAME_VERIFICATION)).isEqualTo("true");
            val client = context.getBean(HttpClient.class);
            assertThat(client.authenticator()).isPresent();
            assertEcho(client, wsUrl());
            assertEcho(client, wssUrl());
          });
      assertThat(proxy.requests()).contains("CONNECT+auth").doesNotContain("GET-noauth");
    }
  }

  @Test
  @Order(2)
  void trustAll_acceptsUntrustedCertificateAndHostName() {
    contextRunner(properties(p -> p.setDisableSslVerification(true)))
        .run(context -> assertEcho(context.getBean(HttpClient.class), wssUrl()));
  }

  @Test
  @Order(3)
  void verification_rejectsUntrustedCertificate() {
    contextRunner(properties(p -> {}))
        .run(context -> {
          val client = context.getBean(HttpClient.class);
          assertThatThrownBy(() -> assertEcho(client, wssUrl()))
              .isInstanceOf(ExecutionException.class)
              .hasCauseInstanceOf(javax.net.ssl.SSLHandshakeException.class);
        });
  }

  @Test
  @Order(4)
  void direct_exchangesMessages_andSetsNoSystemProperties() {
    System.clearProperty(TUNNELING_DISABLED_SCHEMES);
    System.clearProperty(DISABLE_HOSTNAME_VERIFICATION);
    contextRunner(properties(p -> {}))
        .run(context -> {
          val client = context.getBean(HttpClient.class);
          assertThat(client.connectTimeout()).contains(Duration.ofSeconds(5));
          assertThat(client.proxy()).isEmpty();
          assertThat(client.authenticator()).isEmpty();
          assertThat(System.getProperty(TUNNELING_DISABLED_SCHEMES)).isNull();
          assertThat(System.getProperty(DISABLE_HOSTNAME_VERIFICATION)).isNull();
          assertEcho(client, wsUrl());
        });
  }

  @Test
  @Order(5)
  void contextClose_shutsDownClient() throws InterruptedException {
    val holder = new HttpClient[1];
    contextRunner(properties(p -> {}))
        .run(context -> holder[0] = context.getBean(HttpClient.class));
    assertThat(holder[0].awaitTermination(Duration.ofSeconds(5))).isTrue();
  }
}
