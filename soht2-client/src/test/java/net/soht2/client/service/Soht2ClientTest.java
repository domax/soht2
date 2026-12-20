/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.client.service;

import static net.soht2.common.compress.Compressor.compressorCache;
import static net.soht2.common.dto.Soht2Protocol.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpHeaders.ACCEPT_ENCODING;
import static org.springframework.http.HttpHeaders.AUTHORIZATION;
import static org.springframework.http.HttpHeaders.CONTENT_ENCODING;
import static org.springframework.http.HttpMethod.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import lombok.val;
import net.soht2.client.config.Soht2ClientConfig;
import net.soht2.client.config.Soht2ClientProperties;
import net.soht2.client.config.Soht2ClientProperties.CompressionProperties;
import net.soht2.client.config.WebSocketClientConfig;
import net.soht2.client.test.UTHelper;
import net.soht2.client.test.WsStubServer;
import net.soht2.common.compress.CompressionType;
import net.soht2.common.dto.Soht2Connection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.restclient.test.autoconfigure.RestClientTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.util.unit.DataSize;
import org.springframework.web.client.HttpClientErrorException;
import tools.jackson.databind.json.JsonMapper;

@RestClientTest(Soht2Client.class)
@Import({Soht2ClientConfig.class, WebSocketClientConfig.class})
@ActiveProfiles("test")
class Soht2ClientTest {

  private static final String CLIENT_HEADER = "X-SOHT2-Client";
  private static final String CLIENT_VALUE = "soht2-client";

  private static final CompressionProperties NO_COMPRESSION = new CompressionProperties();

  @Autowired MockRestServiceServer server;
  @Autowired Soht2ClientProperties soht2ClientProperties;
  @Autowired Soht2Client soht2Client;
  @Autowired JsonMapper jsonMapper;

  @Test
  void open_OK() {
    val connection =
        Soht2Connection.builder()
            .clientHost("localhost")
            .targetHost("targethost")
            .targetPort(12345)
            .build();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "?host=localhost&port=8080"))
        .andExpect(method(POST))
        .andExpect(header(CLIENT_HEADER, CLIENT_VALUE))
        .andExpect(header(AUTHORIZATION, "Basic c3lzdGVtOnRlc3QxMjM0"))
        .andRespond(
            withSuccess(jsonMapper.writeValueAsString(connection), MediaType.APPLICATION_JSON));

    val opened = soht2Client.open("localhost", 8080).get();
    assertThat(opened.connection()).isEqualTo(connection);
    assertThat(opened.duplex()).isFalse();
    assertThat(opened.stream()).isFalse();
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "simple, duplex, stream | true  | true",
        "SIMPLE,DUPLEX,STREAM   | true  | true",
        "Simple, DUPLEX         | true  | false",
        "Stream                 | false | true",
        "simple                 | false | false",
        "streaming, duplexes    | false | false"
      })
  void open_transportsAdvertisement(String transports, boolean duplex, boolean stream) {
    val connection = Soht2Connection.builder().targetHost("targethost").targetPort(1).build();
    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "?host=localhost&port=8080"))
        .andRespond(
            withSuccess(jsonMapper.writeValueAsString(connection), MediaType.APPLICATION_JSON)
                .header(HEADER_TRANSPORTS, transports));

    val opened = soht2Client.open("localhost", 8080).get();
    assertThat(opened.duplex()).isEqualTo(duplex);
    assertThat(opened.stream()).isEqualTo(stream);
  }

  @ParameterizedTest
  @CsvSource({
    "http://host:8080/api/connection, ws://host:8080/api/connection",
    "https://host/ctx/api/connection/, wss://host/ctx/api/connection"
  })
  void streamUri_mapsSchemeAndPath(String url, String expected) {
    val original = soht2ClientProperties.getUrl();
    soht2ClientProperties.setUrl(URI.create(url));
    try {
      val id = UUID.randomUUID();
      assertThat(soht2Client.streamUri(id)).hasToString(expected + "/" + id + "/stream");
    } finally {
      soht2ClientProperties.setUrl(original);
    }
  }

  @ParameterizedTest
  @CsvSource({"GZIP, gzip", "NONE, ''"})
  void stream_upgradeRequestCarriesCredentialsAndEncoding(
      CompressionType encoding, String expectedEncoding) throws Exception {
    val original = soht2ClientProperties.getUrl();
    try (val ws = new WsStubServer(WsStubServer.Conn::read)) {
      soht2ClientProperties.setUrl(URI.create("http://127.0.0.1:" + ws.port() + "/api/connection"));
      val id = UUID.randomUUID();
      val webSocket =
          soht2Client.stream(id, encoding, new WebSocket.Listener() {}).get(5, TimeUnit.SECONDS);
      webSocket.abort();

      val headers = ws.handshakes().peek();
      assertThat(headers)
          .containsEntry(":request", "GET /api/connection/" + id + "/stream HTTP/1.1")
          .containsEntry("authorization", "Basic c3lzdGVtOnRlc3QxMjM0")
          .containsEntry(CLIENT_HEADER.toLowerCase(), CLIENT_VALUE)
          .doesNotContainKey("cookie");
      if (expectedEncoding.isEmpty())
        assertThat(headers).doesNotContainKey(HEADER_STREAM_ENCODING.toLowerCase());
      else
        assertThat(headers).containsEntry(HEADER_STREAM_ENCODING.toLowerCase(), expectedEncoding);
    } finally {
      soht2ClientProperties.setUrl(original);
    }
  }

  @Test
  void stream_upgradeTimeout() throws Exception {
    val original = soht2ClientProperties.getUrl();
    val originalTimeout = soht2ClientProperties.getStream().getHandshakeTimeout();
    val release = new CountDownLatch(1);
    try (val ws =
        new WsStubServer(
            new WsStubServer.Handler() {
              @Override
              public int status(Map<String, String> headers) {
                try {
                  assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                return 101;
              }

              @Override
              public void handle(WsStubServer.Conn conn) throws Exception {
                conn.read();
              }
            })) {
      soht2ClientProperties.setUrl(URI.create("http://127.0.0.1:" + ws.port() + "/api/connection"));
      soht2ClientProperties.getStream().setHandshakeTimeout(Duration.ofMillis(500));
      val started = System.nanoTime();
      val future =
          soht2Client.stream(UUID.randomUUID(), CompressionType.NONE, new WebSocket.Listener() {});
      assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOfAny(java.util.concurrent.TimeoutException.class, HttpTimeoutException.class);
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
    } finally {
      release.countDown();
      soht2ClientProperties.setUrl(original);
      soht2ClientProperties.getStream().setHandshakeTimeout(originalTimeout);
    }
  }

  @Test
  void open_legacyTransportHeaderOnly_usesSimple() {
    val connection =
        Soht2Connection.builder()
            .clientHost("localhost")
            .targetHost("targethost")
            .targetPort(12345)
            .build();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "?host=localhost&port=8080"))
        .andExpect(method(POST))
        .andRespond(
            withSuccess(jsonMapper.writeValueAsString(connection), MediaType.APPLICATION_JSON)
                .header("X-SOHT2-Transport", "duplex"));

    val opened = soht2Client.open("localhost", 8080).get();
    assertThat(opened.connection()).isEqualTo(connection);
    assertThat(opened.duplex()).isFalse();
    assertThat(opened.stream()).isFalse();
  }

  @Test
  void upload_OK() {
    val connectionId = UUID.randomUUID();
    val bytesIn = UTHelper.createBinData(1024);

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/upload"))
        .andExpect(method(POST))
        .andExpect(header(CLIENT_HEADER, CLIENT_VALUE))
        .andExpect(header(AUTHORIZATION, "Basic c3lzdGVtOnRlc3QxMjM0"))
        .andExpect(header(HEADER_SEQ, "7"))
        .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
        .andExpect(content().bytes(bytesIn))
        .andRespond(withNoContent());

    assertThatNoException()
        .isThrownBy(() -> soht2Client.upload(connectionId, 7, NO_COMPRESSION, bytesIn).get());
  }

  private static CompressionProperties gzipCompression() {
    val compression = new CompressionProperties();
    compression.setType(CompressionType.GZIP);
    compression.setMinRequestSize(DataSize.ofKilobytes(2));
    return compression;
  }

  @Test
  void upload_gzip_aboveThreshold_compressesBody() {
    val connectionId = UUID.randomUUID();
    val bytesIn = UTHelper.createBinData(4096);
    val gzip = compressorCache.apply("gzip");

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/upload"))
        .andExpect(header(ACCEPT_ENCODING, "gzip"))
        .andExpect(header(CONTENT_ENCODING, "gzip"))
        .andExpect(request ->
            assertThat(gzip.decompress(((MockClientHttpRequest) request).getBodyAsBytes()))
                .isEqualTo(bytesIn))
        .andRespond(withNoContent());

    assertThatNoException()
        .isThrownBy(() -> soht2Client.upload(connectionId, 1, gzipCompression(), bytesIn).get());
  }

  @Test
  void upload_gzip_belowThreshold_sendsPlainBody() {
    val connectionId = UUID.randomUUID();
    val bytesIn = UTHelper.createBinData(1024);

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/upload"))
        .andExpect(header(ACCEPT_ENCODING, "gzip"))
        .andExpect(headerDoesNotExist(CONTENT_ENCODING))
        .andExpect(content().bytes(bytesIn))
        .andRespond(withNoContent());

    assertThatNoException()
        .isThrownBy(() -> soht2Client.upload(connectionId, 1, gzipCompression(), bytesIn).get());
  }

  @Test
  void download_acceptEncoding_followsPerCallCompression() {
    val connectionId = UUID.randomUUID();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/download"))
        .andExpect(header(ACCEPT_ENCODING, "gzip"))
        .andRespond(withNoContent());
    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/download"))
        .andExpect(header(ACCEPT_ENCODING, "identity"))
        .andRespond(withNoContent());

    assertThat(soht2Client.download(connectionId, 1, gzipCompression()).get())
        .isEqualTo(Soht2Client.Download.EMPTY);
    assertThat(soht2Client.download(connectionId, 2, NO_COMPRESSION).get())
        .isEqualTo(Soht2Client.Download.EMPTY);
  }

  @Test
  void upload_failure() {
    val connectionId = UUID.randomUUID();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/upload"))
        .andRespond(withStatus(HttpStatus.CONFLICT));

    assertThat(soht2Client.upload(connectionId, 1, NO_COMPRESSION, new byte[] {1}).isFailure())
        .isTrue();
  }

  @Test
  void download_data() {
    val connectionId = UUID.randomUUID();
    val bytesOut = UTHelper.createBinData(4096);

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/download"))
        .andExpect(method(GET))
        .andExpect(header(CLIENT_HEADER, CLIENT_VALUE))
        .andExpect(header(AUTHORIZATION, "Basic c3lzdGVtOnRlc3QxMjM0"))
        .andExpect(header(HEADER_SEQ, "3"))
        .andRespond(withSuccess(bytesOut, MediaType.APPLICATION_OCTET_STREAM));

    val download = soht2Client.download(connectionId, 3, NO_COMPRESSION).get();
    assertThat(download.status()).isEqualTo(Soht2Client.DownloadStatus.DATA);
    assertThat(download.data()).isEqualTo(bytesOut);
  }

  @Test
  void download_compressedData() {
    val connectionId = UUID.randomUUID();
    val bytesOut = UTHelper.createBinData(4096);
    val gzip = compressorCache.apply("gzip");

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/download"))
        .andRespond(
            withSuccess(gzip.compress(bytesOut), MediaType.APPLICATION_OCTET_STREAM)
                .header(CONTENT_ENCODING, gzip.getContentEncoding()));

    assertThat(soht2Client.download(connectionId, 1, NO_COMPRESSION).get().data())
        .isEqualTo(bytesOut);
  }

  @Test
  void download_empty() {
    val connectionId = UUID.randomUUID();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/download"))
        .andRespond(withNoContent());

    assertThat(soht2Client.download(connectionId, 1, NO_COMPRESSION).get())
        .isEqualTo(Soht2Client.Download.EMPTY);
  }

  @Test
  void download_endOfStream() {
    val connectionId = UUID.randomUUID();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/download"))
        .andRespond(withStatus(HttpStatus.GONE).header(HEADER_EOS, EOS_VALUE));

    assertThat(soht2Client.download(connectionId, 1, NO_COMPRESSION).get())
        .isEqualTo(Soht2Client.Download.EOS);
  }

  @Test
  void download_gone() {
    val connectionId = UUID.randomUUID();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/download"))
        .andRespond(withStatus(HttpStatus.GONE));

    assertThat(soht2Client.download(connectionId, 1, NO_COMPRESSION).get())
        .isEqualTo(Soht2Client.Download.GONE);
  }

  @Test
  void download_failure() {
    val connectionId = UUID.randomUUID();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId + "/download"))
        .andRespond(withStatus(HttpStatus.FORBIDDEN));

    assertThat(soht2Client.download(connectionId, 1, NO_COMPRESSION).getCause())
        .isInstanceOf(HttpClientErrorException.Forbidden.class);
  }

  @Test
  void exchange_OK() {
    val connectionId = UUID.randomUUID();
    val bufferSize = (int) soht2ClientProperties.getReadBufferSize().toBytes();
    val bytesIn = UTHelper.createBinData(bufferSize * 2 / 3);
    val bytesOut = UTHelper.createBinData(bufferSize * 3 / 2);

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId))
        .andExpect(method(POST))
        .andExpect(header(CLIENT_HEADER, CLIENT_VALUE))
        .andExpect(header(AUTHORIZATION, "Basic c3lzdGVtOnRlc3QxMjM0"))
        .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
        .andExpect(content().bytes(bytesIn))
        .andRespond(withSuccess(bytesOut, MediaType.APPLICATION_OCTET_STREAM));

    assertThat(soht2Client.exchange(connectionId, NO_COMPRESSION, bytesIn).get())
        .isEqualTo(bytesOut);
  }

  @Test
  void close_OK() {
    val connectionId = UUID.randomUUID();

    server
        .expect(requestTo(soht2ClientProperties.getUrl() + "/" + connectionId))
        .andExpect(method(DELETE))
        .andExpect(header(CLIENT_HEADER, CLIENT_VALUE))
        .andExpect(header(AUTHORIZATION, "Basic c3lzdGVtOnRlc3QxMjM0"))
        .andRespond(withSuccess());

    assertThatNoException().isThrownBy(() -> soht2Client.close(connectionId).get());
  }
}
