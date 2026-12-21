/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import lombok.SneakyThrows;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2User;
import net.soht2.server.service.ServerConnection;
import net.soht2.server.service.Soht2Service;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full-context coverage of the active connections endpoint: generated OpenAPI deprecation flags and
 * bounded serialization of the real query over a synthetic high-cardinality fixture.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ActiveConnectionsApiTest {

  static final HttpClient HTTP = HttpClient.newHttpClient();
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final String ADMIN =
      "Basic " + Base64.getEncoder().encodeToString("admin:test".getBytes(StandardCharsets.UTF_8));
  static final String[] TRANSPORTS = {"simple", "duplex", "stream", null};

  @LocalServerPort int port;
  @Autowired Soht2Service soht2Service;

  @SneakyThrows
  HttpResponse<String> get(String path, boolean authenticated) {
    val builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    if (authenticated) builder.header("Authorization", ADMIN);
    return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  @SuppressWarnings("unchecked")
  Map<UUID, ServerConnection> connections() {
    return (Map<UUID, ServerConnection>) ReflectionTestUtils.getField(soht2Service, "connections");
  }

  @AfterEach
  void afterEach() {
    connections().clear();
  }

  void addSynthetic(int count) {
    val base = LocalDateTime.parse("2026-01-01T00:00");
    for (int i = 0; i < count; i++) {
      val soht2 =
          Soht2Connection.builder()
              .id(new UUID(0x0000000000007000L, 0x8000000000000000L | i))
              .user(Soht2User.builder().username("proxy" + (i % 10)).build())
              .clientHost("10.1.0." + (i % 200))
              .targetHost("squid.internal")
              .targetPort(3128)
              .openedAt(base.plusSeconds(i))
              .build();
      val sc = mock(ServerConnection.class, withSettings().stubOnly());
      when(sc.soht2()).thenReturn(soht2);
      when(sc.bytesRead()).thenReturn((long) i);
      when(sc.bytesWritten()).thenReturn(0L);
      when(sc.transportName()).thenReturn(TRANSPORTS[i % TRANSPORTS.length]);
      connections().put(soht2.id(), sc);
    }
  }

  JsonNode operation(JsonNode docs, String path, String method) {
    val op = docs.path("paths").path(path).path(method);
    assertThat(op.isMissingNode()).as(method + " " + path).isFalse();
    return op;
  }

  @Test
  void openApi_legacyListIsDeprecatedAndOthersAreNot() {
    val response = get("/v3/api-docs", false);
    assertThat(response.statusCode()).isEqualTo(200);
    val docs = JSON.readTree(response.body());

    val legacy = operation(docs, "/api/connection", "get");
    assertThat(legacy.path("deprecated").asBoolean(false)).isTrue();
    assertThat(legacy.path("description").asString()).contains("/api/connection/active");

    val active = operation(docs, "/api/connection/active", "get");
    assertThat(active.path("deprecated").asBoolean(false)).isFalse();
    val names = new java.util.ArrayList<String>();
    active.path("parameters").forEach(p -> names.add(p.path("name").asString()));
    assertThat(names)
        .containsExactlyInAnyOrder(
            "pg", "sz", "sort", "filterField", "filterOperator", "filterValue");
    active
        .path("parameters")
        .forEach(p -> {
          if ("filterField".equals(p.path("name").asString()))
            assertThat(p.path("schema").path("enum").toString()).contains("\"transport\"");
          if ("sort".equals(p.path("name").asString()))
            assertThat(p.path("description").asString()).contains("transport");
        });

    for (val op :
        new String[][] {
          {"/api/connection/history", "get"},
          {"/api/connection", "post"},
          {"/api/connection/{id}", "post"},
          {"/api/connection/{id}", "delete"},
          {"/api/connection/{id}/upload", "post"},
          {"/api/connection/{id}/download", "get"}
        })
      assertThat(operation(docs, op[0], op[1]).path("deprecated").asBoolean(false))
          .as(op[1] + " " + op[0])
          .isFalse();
  }

  @ParameterizedTest
  @CsvSource({"'',50", "?sz=20,20", "?sz=100,100", "?sz=1000,1000"})
  void active_boundedPageOfTenThousand(String query, int expected) {
    addSynthetic(10_000);
    val response = get("/api/connection/active" + query, true);
    assertThat(response.statusCode()).isEqualTo(200);
    val body = JSON.readTree(response.body());
    assertThat(body.path("totalItems").asLong()).isEqualTo(10_000);
    assertThat(body.path("data").size()).isEqualTo(expected);
    assertThat(body.path("totalPages").asInt()).isEqualTo(10_000 / expected);
    assertThat(body.path("paging").path("pageSize").asInt()).isEqualTo(expected);
    assertThat(body.path("paging").path("pageNumber").asInt()).isZero();
    assertThat(body.path("data").get(0).path("bytesRead").asLong()).isEqualTo(9_999);
  }

  @Test
  void active_oversizedPageIsRejected() {
    addSynthetic(10);
    assertThat(get("/api/connection/active?sz=1001", true).statusCode()).isEqualTo(400);
  }

  @Test
  void active_filteredTotals() {
    addSynthetic(10_000);
    val response =
        get(
            "/api/connection/active?sz=20&filterField=username&filterOperator=isAnyOf"
                + "&filterValue=proxy1&filterValue=PROXY2",
            true);
    assertThat(response.statusCode()).isEqualTo(200);
    val body = JSON.readTree(response.body());
    assertThat(body.path("totalItems").asLong()).isEqualTo(2_000);
    assertThat(body.path("data").size()).isEqualTo(20);
  }

  @Test
  void active_transportSortFilterAndField() {
    addSynthetic(8);
    val response =
        get(
            "/api/connection/active?sort=transport:asc&filterField=transport"
                + "&filterOperator=isAnyOf&filterValue=simple&filterValue=STREAM",
            true);
    assertThat(response.statusCode()).isEqualTo(200);
    val body = JSON.readTree(response.body());
    assertThat(body.path("totalItems").asLong()).isEqualTo(4);
    val modes = new java.util.ArrayList<String>();
    body.path("data").forEach(c -> modes.add(c.path("transport").asString()));
    assertThat(modes).containsExactly("simple", "simple", "stream", "stream");

    val legacy = JSON.readTree(get("/api/connection", true).body());
    val legacyModes = new java.util.ArrayList<String>();
    legacy.forEach(c -> legacyModes.add(c.path("transport").asString(null)));
    assertThat(legacyModes).containsOnly("simple", "duplex", "stream", null).hasSize(8);
  }

  @Test
  void active_anonymousIsUnauthorized() {
    assertThat(get("/api/connection/active", false).statusCode()).isEqualTo(401);
  }
}
