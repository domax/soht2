/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2User;
import net.soht2.server.config.Soht2ServerConfig;
import net.soht2.server.dto.ActivePage;
import net.soht2.server.dto.ActiveQuery;
import net.soht2.server.entity.UserEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.LinkedMultiValueMap;

/** Active connections paging in {@link Soht2Service}, using synthetic connections only. */
@SuppressWarnings("resource")
class Soht2ServiceActiveTest {

  static final LocalDateTime BASE = LocalDateTime.parse("2026-01-01T00:00");

  Soht2UserService soht2UserService;
  Soht2Service soht2Service;
  Map<UUID, ServerConnection> connections;

  static Authentication auth(String name, String role) {
    val principal = User.withUsername(name).password("x").authorities(role).build();
    return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
  }

  static ActiveQuery query(String... kv) {
    val map = new LinkedMultiValueMap<String, String>();
    for (int i = 0; i < kv.length; i += 2) map.add(kv[i], kv[i + 1]);
    return ActiveQuery.fromRequest(map);
  }

  static UUID uuid(long i) {
    return new UUID(0x0000000000007000L, 0x8000000000000000L | i);
  }

  @SuppressWarnings("unchecked")
  @BeforeEach
  void beforeEach() {
    soht2UserService = mock(Soht2UserService.class);
    when(soht2UserService.listUsers(anyCollection()))
        .thenAnswer(inv ->
            ((Collection<String>) inv.getArgument(0))
                .stream()
                    .map(n -> Soht2User.builder().username(n).role(UserEntity.ROLE_USER).build())
                    .toList());
    soht2Service =
        new Soht2Service(
            new Soht2ServerConfig(),
            soht2UserService,
            mock(Soht2HistoryWriter.class),
            mock(ConnectionChangeNotifier.class));
    connections =
        (Map<UUID, ServerConnection>) ReflectionTestUtils.getField(soht2Service, "connections");
  }

  ServerConnection add(long i, String username, long bytesRead) {
    val soht2 =
        Soht2Connection.builder()
            .id(uuid(i))
            .user(Soht2User.builder().username(username).build())
            .clientHost("10.0.0." + (i % 250))
            .targetHost("squid.local")
            .targetPort(i % 2 == 0 ? 3128 : 8080)
            .openedAt(BASE.plusSeconds(i))
            .build();
    val sc = mock(ServerConnection.class, withSettings().stubOnly());
    when(sc.soht2()).thenReturn(soht2);
    when(sc.bytesRead()).thenReturn(bytesRead);
    when(sc.bytesWritten()).thenReturn(i);
    connections.put(soht2.id(), sc);
    return sc;
  }

  @Test
  void adminSeesAllAndUserSeesOwn() {
    for (int i = 0; i < 10; i++) add(i, i < 4 ? "Alice" : "bob", i);

    val admin = soht2Service.listActive(query(), auth("root", UserEntity.ROLE_ADMIN));
    assertThat(admin.totalItems()).isEqualTo(10);

    val alice = soht2Service.listActive(query(), auth("alice", UserEntity.ROLE_USER));
    assertThat(alice.totalItems()).isEqualTo(4);
    assertThat(alice.data()).allMatch(c -> c.user().username().equalsIgnoreCase("alice"));

    val carol = soht2Service.listActive(query(), auth("carol", UserEntity.ROLE_USER));
    assertThat(carol.totalItems()).isZero();
    assertThat(carol.data()).isEmpty();
    assertThat(carol.totalPages()).isZero();
  }

  @Test
  void authorizationIsAppliedBeforeFilteringAndTotals() {
    for (int i = 0; i < 10; i++) add(i, i < 4 ? "alice" : "bob", i);
    val page =
        soht2Service.listActive(
            query("filterField", "targetPort", "filterOperator", "=", "filterValue", "3128"),
            auth("alice", UserEntity.ROLE_USER));
    assertThat(page.totalItems()).isEqualTo(2);
    assertThat(page.data()).extracting(Soht2Connection::id).containsExactly(uuid(2), uuid(0));
  }

  @Test
  void anonymousSeesNothing() {
    add(1, "alice", 0);
    val anonymous = new UsernamePasswordAuthenticationToken("anonymous", null, List.of());
    assertThat(soht2Service.listActive(query(), anonymous).totalItems()).isZero();
    verify(soht2UserService, never()).listUsers(anyCollection());
  }

  @Test
  void stableAdjacentPagesAndOutOfRange() {
    for (int i = 0; i < 25; i++) add(i, "alice", 25 - i);
    val admin = auth("root", UserEntity.ROLE_ADMIN);
    val ids = new ArrayList<UUID>();
    for (int pg = 0; pg < 3; pg++) {
      val page = soht2Service.listActive(query("pg", "" + pg, "sz", "10"), admin);
      assertThat(page.totalItems()).isEqualTo(25);
      assertThat(page.totalPages()).isEqualTo(3);
      page.data().forEach(c -> ids.add(c.id()));
    }
    assertThat(ids).hasSize(25).doesNotHaveDuplicates();
    assertThat(ids.getFirst()).isEqualTo(uuid(24));

    val beyond = soht2Service.listActive(query("pg", "3", "sz", "10"), admin);
    assertThat(beyond.data()).isEmpty();
    assertThat(beyond.totalItems()).isEqualTo(25);

    val huge = soht2Service.listActive(query("pg", "" + Integer.MAX_VALUE, "sz", "1000"), admin);
    assertThat(huge.data()).isEmpty();
    assertThat(huge.totalItems()).isEqualTo(25);
    assertThat(huge.paging().pageNumber()).isEqualTo(Integer.MAX_VALUE);
  }

  @Test
  void byteCountersAreReturnedAndSortable() {
    for (int i = 0; i < 5; i++) add(i, "alice", i * 10L);
    val page =
        soht2Service.listActive(
            query("sort", "bytesRead:desc"), auth("root", UserEntity.ROLE_ADMIN));
    assertThat(page.data())
        .extracting(Soht2Connection::bytesRead)
        .containsExactly(40L, 30L, 20L, 10L, 0L);
    assertThat(page.data())
        .extracting(Soht2Connection::bytesWritten)
        .containsExactly(4L, 3L, 2L, 1L, 0L);
  }

  @Test
  void selectedPageUsersAreEnrichedWithoutMutatingConnections() {
    val sc = add(1, "Alice", 0);
    val page = soht2Service.listActive(query(), auth("root", UserEntity.ROLE_ADMIN));
    assertThat(page.data().getFirst().user().role()).isEqualTo(UserEntity.ROLE_USER);
    assertThat(sc.soht2().user().role()).isNull();
  }

  // --- synthetic high-cardinality regression

  ActivePage tenThousand(String... kv) {
    for (int i = 0; i < 10_000; i++) add(i, "user" + i, i);
    return soht2Service.listActive(query(kv), auth("root", UserEntity.ROLE_ADMIN));
  }

  @SuppressWarnings("unchecked")
  @Test
  void tenThousandConnections_defaultPage() {
    val page = tenThousand();
    assertThat(page.totalItems()).isEqualTo(10_000);
    assertThat(page.totalPages()).isEqualTo(200);
    assertThat(page.data()).hasSize(50);
    assertThat(page.data().getFirst().id()).isEqualTo(uuid(9_999));

    val captor = ArgumentCaptor.forClass(Collection.class);
    verify(soht2UserService).listUsers(captor.capture());
    val expected = new HashSet<String>();
    page.data().forEach(c -> expected.add(c.user().username()));
    assertThat((Collection<String>) captor.getValue())
        .hasSize(50)
        .containsExactlyInAnyOrderElementsOf(expected);
  }

  @Test
  void tenThousandConnections_maxPage() {
    val page = tenThousand("sz", "1000", "pg", "9");
    assertThat(page.totalItems()).isEqualTo(10_000);
    assertThat(page.data()).hasSize(1000);
    val last = tenThousand("sz", "1000", "pg", "10");
    assertThat(last.data()).isEmpty();
  }

  @Test
  void concurrentChurnAndCounterChangesDoNotBreakQueries() throws Exception {
    for (int i = 0; i < 2_000; i++) {
      val sc = add(i, "user" + (i % 50), 0);
      val counter = new AtomicLong((i * 7919L) % 10_000);
      // counters change on every read, as live traffic would
      when(sc.bytesRead()).thenAnswer(inv -> counter.getAndAdd(13) % 10_000);
    }
    val stop = new AtomicBoolean();
    val churn =
        CompletableFuture.runAsync(() -> {
          long n = 10_000;
          while (!stop.get()) {
            add(n, "user" + (n % 50), n);
            connections.remove(uuid(n - 500));
            n++;
          }
        });
    val admin = auth("root", UserEntity.ROLE_ADMIN);
    try {
      for (int r = 0; r < 50; r++) {
        val page =
            soht2Service.listActive(
                query("sort", "bytesRead:asc", "sz", "100", "pg", "" + (r % 5)), admin);
        assertThat(page.data()).hasSizeLessThanOrEqualTo(100);
        assertThat(page.data()).extracting(Soht2Connection::bytesRead).isSorted();
        assertThat(Set.copyOf(page.data().stream().map(Soht2Connection::id).toList()))
            .hasSize(page.data().size());
      }
    } finally {
      stop.set(true);
      churn.get();
    }
  }
}
