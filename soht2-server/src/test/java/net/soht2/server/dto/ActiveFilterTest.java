/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.util.LinkedMultiValueMap;

class ActiveFilterTest {

  static final LocalDateTime OPENED = LocalDateTime.parse("2026-03-04T10:15:30.500");

  static final Soht2Connection SAMPLE =
      conn(
          "00000000-0000-7000-8000-00000000000a",
          "Alice",
          "192.168.1.10",
          "Proxy.Example.com",
          3128,
          OPENED,
          1500L,
          0L);

  static final Soht2Connection MISSING =
      new Soht2Connection(
          UUID.fromString("00000000-0000-7000-8000-00000000000b"),
          null,
          null,
          null,
          null,
          OPENED,
          null,
          0L,
          0L,
          null);

  static Soht2Connection conn(
      String id,
      String username,
      String clientHost,
      String targetHost,
      Integer targetPort,
      LocalDateTime openedAt,
      Long bytesRead,
      Long bytesWritten) {
    return Soht2Connection.builder()
        .id(UUID.fromString(id))
        .user(username == null ? null : Soht2User.builder().username(username).build())
        .clientHost(clientHost)
        .targetHost(targetHost)
        .targetPort(targetPort)
        .openedAt(openedAt)
        .bytesRead(bytesRead)
        .bytesWritten(bytesWritten)
        .build();
  }

  static ActiveFilter filter(String field, String operator, String... values) {
    return ActiveFilter.fromRequest(field, operator, values.length == 0 ? null : List.of(values));
  }

  @ParameterizedTest(name = "{0} {1} {2} -> {3}")
  @CsvSource(
      delimiter = '|',
      value = {
        // text: contains / doesNotContain, literal and case-insensitive
        "targetHost|contains|example|true",
        "targetHost|contains|EXAMPLE.COM|true",
        "targetHost|contains|exa%|false",
        "targetHost|contains|.*|false",
        "targetHost|doesNotContain|example|false",
        "targetHost|doesNotContain|squid|true",
        // equals / doesNotEqual
        "username|equals|alice|true",
        "username|equals|ALICE|true",
        "username|equals|ali|false",
        "username|doesNotEqual|bob|true",
        "username|doesNotEqual|Alice|false",
        // startsWith / endsWith
        "clientHost|startsWith|192.168|true",
        "clientHost|startsWith|168|false",
        "clientHost|endsWith|.10|true",
        "clientHost|endsWith|.1|false",
        // isAnyOf
        "targetHost|isAnyOf|proxy.example.com|true",
        "targetHost|isAnyOf|proxy|false",
        // id as text
        "id|contains|-00000000000A|true",
        "id|startsWith|00000000-0000-7|true",
        "id|equals|00000000-0000-7000-8000-00000000000a|true",
        // numeric: comparisons, including decimal thresholds
        "targetPort|=|3128|true",
        "targetPort|=|3128.0|true",
        "targetPort|=|3128.5|false",
        "targetPort|!=|3128|false",
        "targetPort|!=|80|true",
        "bytesRead|>|1499.99|true",
        "bytesRead|>|1500|false",
        "bytesRead|>=|1500|true",
        "bytesRead|>=|1500.01|false",
        "bytesRead|<|1500.01|true",
        "bytesRead|<|1500|false",
        "bytesRead|<=|1500|true",
        "bytesRead|<=|1499.5|false",
        "bytesWritten|=|0|true",
        "bytesWritten|>|0|false",
        "bytesRead|<|9223372036854775808|true",
        "bytesRead|>|-9223372036854775809|true",
        "bytesRead|>|1.5e3|false",
        "bytesRead|=|1.5e3|true",
        // dates at minute precision
        "openedAt|is|2026-03-04T10:15|true",
        "openedAt|is|2026-03-04T10:15:59|true",
        "openedAt|is|2026-03-04T10:16|false",
        "openedAt|not|2026-03-04T10:15|false",
        "openedAt|not|2026-03-04T10:14|true",
        "openedAt|after|2026-03-04T10:15|false",
        "openedAt|after|2026-03-04T10:14|true",
        "openedAt|onOrAfter|2026-03-04T10:15|true",
        "openedAt|onOrAfter|2026-03-04T10:16|false",
        "openedAt|before|2026-03-04T10:15|false",
        "openedAt|before|2026-03-04T10:16|true",
        "openedAt|onOrBefore|2026-03-04T10:15|true",
        "openedAt|onOrBefore|2026-03-04T10:14|false",
      })
  void scalarOperators(String field, String operator, String value, boolean expected) {
    assertThat(filter(field, operator, value).test(SAMPLE)).isEqualTo(expected);
  }

  @ParameterizedTest(name = "{0} {1} on present/missing")
  @CsvSource({
    "username,isEmpty,false,true",
    "username,isNotEmpty,true,false",
    "clientHost,isEmpty,false,true",
    "targetHost,isNotEmpty,true,false",
    "targetPort,isEmpty,false,true",
    "targetPort,isNotEmpty,true,false",
    "bytesRead,isEmpty,false,false",
    "openedAt,isEmpty,false,false",
    "openedAt,isNotEmpty,true,true",
  })
  void emptyOperators(String field, String operator, boolean onSample, boolean onMissing) {
    val f = filter(field, operator);
    assertThat(f.test(SAMPLE)).isEqualTo(onSample);
    assertThat(f.test(MISSING)).isEqualTo(onMissing);
  }

  @Test
  void missingTextIsTreatedAsEmpty() {
    assertThat(filter("targetHost", "contains", "x").test(MISSING)).isFalse();
    assertThat(filter("targetHost", "doesNotContain", "x").test(MISSING)).isTrue();
    assertThat(filter("username", "doesNotEqual", "x").test(MISSING)).isTrue();
    assertThat(filter("username", "isAnyOf", "x").test(MISSING)).isFalse();
  }

  @Test
  void missingNumberMatchesOnlyNotEqual() {
    assertThat(filter("targetPort", "=", "0").test(MISSING)).isFalse();
    assertThat(filter("targetPort", "!=", "0").test(MISSING)).isTrue();
    assertThat(filter("targetPort", ">", "-1").test(MISSING)).isFalse();
    assertThat(filter("targetPort", "isAnyOf", "0").test(MISSING)).isFalse();
  }

  @Test
  void repeatedValues() {
    assertThat(filter("targetPort", "isAnyOf", "22", "3128", "8080").test(SAMPLE)).isTrue();
    assertThat(filter("targetPort", "isAnyOf", "22", "80").test(SAMPLE)).isFalse();
    assertThat(filter("targetPort", "isAnyOf", "3128.00").test(SAMPLE)).isTrue();
    assertThat(filter("username", "isAnyOf", "bob", "ALICE").test(SAMPLE)).isTrue();
    assertThat(filter("username", "isAnyOf", "bob", "carol").test(SAMPLE)).isFalse();
  }

  @Test
  void textValueIsTrimmed() {
    assertThat(filter("username", "equals", "  alice ").test(SAMPLE)).isTrue();
  }

  // --- sorting and selection

  static List<Soht2Connection> fixture() {
    val base = LocalDateTime.parse("2026-01-01T00:00");
    val list = new ArrayList<Soht2Connection>();
    for (int i = 0; i < 30; i++)
      list.add(
          conn(
              String.format("00000000-0000-7000-8000-%012d", i),
              i % 3 == 0 ? "Bob" : i % 3 == 1 ? "alice" : "Carol",
              "10.0.0." + (i % 4),
              i % 5 == 0 ? null : "host" + (i % 5),
              i % 2 == 0 ? 3128 : 22,
              base.plusMinutes(i % 7),
              (long) (i * 100),
              (long) (1000 - i)));
    return list;
  }

  static ActiveQuery query(String... kv) {
    return ActiveQuery.fromRequest(ActiveQueryTest.params(kv));
  }

  @Test
  void defaultOrderIsOpenedAtDescThenIdAsc() {
    val data = new ArrayList<>(fixture());
    Collections.shuffle(data, new Random(42));
    val selected = query("sz", "1000").select(data).data();
    for (int i = 1; i < selected.size(); i++) {
      val a = selected.get(i - 1);
      val b = selected.get(i);
      val byDate = b.openedAt().compareTo(a.openedAt());
      assertThat(byDate).isLessThanOrEqualTo(0);
      if (byDate == 0) assertThat(a.id().toString()).isLessThan(b.id().toString());
    }
  }

  @Test
  void textSortIsCaseInsensitiveWithIdTieBreak() {
    val selected = query("sort", "username:asc", "sz", "1000").select(fixture()).data();
    val names = selected.stream().map(c -> c.user().username()).toList();
    assertThat(names.subList(0, 10)).containsOnly("alice");
    assertThat(names.subList(10, 20)).containsOnly("Bob");
    assertThat(names.subList(20, 30)).containsOnly("Carol");
    val ids = selected.subList(0, 10).stream().map(c -> c.id().toString()).toList();
    assertThat(ids).isSorted();
  }

  @Test
  void nullsSortLastInBothDirections() {
    for (val dir : List.of("asc", "desc")) {
      val selected = query("sort", "targetHost:" + dir, "sz", "1000").select(fixture()).data();
      assertThat(selected.subList(24, 30)).allMatch(c -> c.targetHost() == null);
      assertThat(selected.subList(0, 24)).allMatch(c -> c.targetHost() != null);
    }
  }

  static List<Soht2Connection> transportFixture() {
    val transports = new String[] {"stream", null, "simple", "duplex", "simple"};
    val list = new ArrayList<Soht2Connection>();
    for (int i = 0; i < transports.length; i++)
      list.add(
          conn(
                  String.format("00000000-0000-7000-8000-%012d", i),
                  "alice",
                  "10.0.0.1",
                  "host",
                  22,
                  OPENED,
                  0L,
                  0L)
              .withTransport(transports[i]));
    return list;
  }

  @Test
  void transportFilter() {
    val data = transportFixture();
    assertThat(data.stream().filter(filter("transport", "isAnyOf", "simple", "stream")))
        .extracting(Soht2Connection::transport)
        .containsExactly("stream", "simple", "simple");
    assertThat(data.stream().filter(filter("transport", "equals", "DUPLEX")))
        .extracting(Soht2Connection::transport)
        .containsExactly("duplex");
    assertThat(data.stream().filter(filter("transport", "isEmpty")))
        .extracting(Soht2Connection::transport)
        .containsExactly((String) null);
  }

  @Test
  void transportSortPutsMissingLast() {
    val selected = query("sort", "transport:asc", "sz", "1000").select(transportFixture()).data();
    assertThat(selected)
        .extracting(Soht2Connection::transport)
        .containsExactly("duplex", "simple", "simple", "stream", null);
  }

  @Test
  void numericSortIsNumeric() {
    val selected = query("sort", "bytesRead:desc", "sz", "1000").select(fixture()).data();
    assertThat(selected.stream().map(Soht2Connection::bytesRead).toList())
        .isSortedAccordingTo(Collections.reverseOrder());
    assertThat(selected.getFirst().bytesRead()).isEqualTo(2900L);
  }

  @Test
  void idSortHasNoSecondaryKey() {
    val selected = query("sort", "id:desc", "sz", "1000").select(fixture()).data();
    assertThat(selected.stream().map(c -> c.id().toString()).toList())
        .isSortedAccordingTo(Collections.reverseOrder());
  }

  @Test
  void totalsAreCountedAfterFiltering() {
    val selection =
        query("filterField", "targetPort", "filterOperator", "=", "filterValue", "3128", "sz", "4")
            .select(fixture());
    assertThat(selection.totalItems()).isEqualTo(15);
    assertThat(selection.data()).hasSize(4).allMatch(c -> c.targetPort() == 3128);
  }

  @Test
  void adjacentPagesAreDisjointAndComplete() {
    val all = query("sz", "1000").select(fixture()).data();
    val seen = new ArrayList<Soht2Connection>();
    for (int pg = 0; pg < 4; pg++)
      seen.addAll(query("pg", String.valueOf(pg), "sz", "8").select(fixture()).data());
    assertThat(seen).containsExactlyElementsOf(all);
  }

  @Test
  void outOfRangePagesAreEmpty() {
    assertThat(query("pg", "4", "sz", "10").select(fixture()).data()).isEmpty();
    val huge = query("pg", String.valueOf(Integer.MAX_VALUE), "sz", "1000").select(fixture());
    assertThat(huge.totalItems()).isEqualTo(30);
    assertThat(huge.data()).isEmpty();
  }

  @Test
  void emptyInput() {
    val selection = query().select(List.of());
    assertThat(selection.totalItems()).isZero();
    assertThat(selection.data()).isEmpty();
  }

  @Test
  void requestMapWithoutFilterHasNoFilter() {
    assertThat(ActiveQuery.fromRequest(new LinkedMultiValueMap<>()).filter()).isNull();
  }
}
