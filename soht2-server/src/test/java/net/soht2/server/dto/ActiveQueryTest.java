/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import lombok.val;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.ResponseStatusException;

class ActiveQueryTest {

  static MultiValueMap<String, String> params(String... kv) {
    val map = new LinkedMultiValueMap<String, String>();
    for (int i = 0; i < kv.length; i += 2) map.add(kv[i], kv[i + 1]);
    return map;
  }

  static void assertBadRequest(MultiValueMap<String, String> params) {
    assertThatThrownBy(() -> ActiveQuery.fromRequest(params))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
  }

  @Test
  void defaults() {
    val query = ActiveQuery.fromRequest(params());
    assertThat(query.paging().pageNumber()).isZero();
    assertThat(query.paging().pageSize()).isEqualTo(50);
    assertThat(query.order().field()).isEqualTo(ActiveSorting.openedAt);
    assertThat(query.order().direction()).isEqualTo(SortingDir.DESC);
    assertThat(query.filter()).isNull();
  }

  @Test
  void blankValuesUseDefaults() {
    val query = ActiveQuery.fromRequest(params("pg", "", "sz", " ", "sort", ""));
    assertThat(query.paging().pageNumber()).isZero();
    assertThat(query.paging().pageSize()).isEqualTo(50);
    assertThat(query.order()).isEqualTo(ActiveQuery.DEFAULT_ORDER);
  }

  @ParameterizedTest
  @CsvSource({"1,1", "20,20", "100,100", "1000,1000"})
  void pageSizeBoundaries(String size, int expected) {
    assertThat(ActiveQuery.fromRequest(params("sz", size)).paging().pageSize()).isEqualTo(expected);
  }

  @Test
  void largePageNumber() {
    val query = ActiveQuery.fromRequest(params("pg", String.valueOf(Integer.MAX_VALUE)));
    assertThat(query.paging().pageNumber()).isEqualTo(Integer.MAX_VALUE);
  }

  @ParameterizedTest
  @CsvSource({
    "pg,-1",
    "pg,abc",
    "pg,1.5",
    "pg,99999999999",
    "sz,0",
    "sz,1001",
    "sz,-5",
    "sz,ten",
    "sort,unknown:asc",
    "sort,closedAt:desc",
    "sort,openedAt:sideways",
    "sort,openedAt:desc:x",
    "sort,'username:asc,openedAt:desc'",
  })
  void invalidScalarValues(String name, String value) {
    assertBadRequest(params(name, value));
  }

  @ParameterizedTest
  @ValueSource(strings = {"pg", "sz", "sort"})
  void duplicatePagingParameters(String name) {
    val value = "sort".equals(name) ? "username" : "1";
    assertBadRequest(params(name, value, name, value));
  }

  @ParameterizedTest
  @ValueSource(strings = {"filterField", "filterOperator"})
  void duplicateFilterParameters(String name) {
    val p = params("filterField", "username", "filterOperator", "contains", "filterValue", "x");
    p.add(name, p.getFirst(name));
    assertBadRequest(p);
  }

  @ParameterizedTest
  @CsvSource({
    "id,ASC",
    "username:asc,ASC",
    "clientHost:DESC,DESC",
    "targetHost:Asc,ASC",
    "targetPort:desc,DESC",
    "openedAt:asc,ASC",
    "bytesRead:desc,DESC",
    "bytesWritten:asc,ASC",
    "transport:desc,DESC"
  })
  void sortFields(String sort, SortingDir direction) {
    val order = ActiveQuery.fromRequest(params("sort", sort)).order();
    assertThat(order.field().name()).isEqualTo(sort.split(":")[0]);
    assertThat(order.direction()).isEqualTo(direction);
  }

  @Test
  void textFilterIsTrimmedAndCaseFolded() {
    val filter =
        ActiveQuery.fromRequest(
                params(
                    "filterField", "username", "filterOperator", "contains", "filterValue", " Ad "))
            .filter();
    assertThat(filter).isNotNull();
    assertThat(filter.field()).isEqualTo(ActiveSorting.username);
    assertThat(filter.operator()).isEqualTo(ActiveFilterOperator.CONTAINS);
    assertThat(filter.values()).containsExactly("ad");
  }

  @Test
  void repeatedValuesFilter() {
    val filter =
        ActiveQuery.fromRequest(
                params(
                    "filterField", "targetPort",
                    "filterOperator", "isAnyOf",
                    "filterValue", "22",
                    "filterValue", "0",
                    "filterValue", "3128"))
            .filter();
    assertThat(filter).isNotNull();
    assertThat(filter.values()).hasSize(3);
  }

  @Test
  void dateFilterIsTruncatedToMinutes() {
    val filter =
        ActiveQuery.fromRequest(
                params(
                    "filterField", "openedAt",
                    "filterOperator", "onOrAfter",
                    "filterValue", "2026-01-02T03:04:59.999"))
            .filter();
    assertThat(filter).isNotNull();
    assertThat(filter.values()).containsExactly(LocalDateTime.parse("2026-01-02T03:04"));
  }

  @Test
  void emptyOperatorWithoutValue() {
    val filter =
        ActiveQuery.fromRequest(params("filterField", "clientHost", "filterOperator", "isEmpty"))
            .filter();
    assertThat(filter).isNotNull();
    assertThat(filter.values()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource(
      nullValues = "NULL",
      value = {
        // partial criteria
        "username,NULL,x",
        "NULL,contains,x",
        "NULL,NULL,x",
        "username,contains,NULL",
        // unsupported fields, operators, and field-operator combinations
        "closedAt,is,2026-01-01T00:00",
        "user,contains,x",
        "username,like,x",
        "username,>,1",
        "targetPort,contains,1",
        "openedAt,isAnyOf,2026-01-01T00:00",
        "openedAt,=,2026-01-01T00:00",
        "bytesRead,after,1",
        // malformed typed values
        "targetPort,=,abc",
        "bytesRead,>,NaN",
        "bytesRead,>,Infinity",
        "openedAt,is,2026-01-01",
        "openedAt,is,2026-01-01T00:00Z",
        "openedAt,is,yesterday",
        "username,equals,' '",
        // a value supplied to operators without a value
        "username,isEmpty,x",
        "bytesRead,isNotEmpty,1"
      })
  void invalidFilters(String field, String operator, String value) {
    val p = new LinkedMultiValueMap<String, String>();
    if (field != null) p.add("filterField", field);
    if (operator != null) p.add("filterOperator", operator);
    if (value != null) p.add("filterValue", value);
    assertBadRequest(p);
  }

  @Test
  void scalarOperatorRejectsRepeatedValues() {
    assertBadRequest(
        params(
            "filterField", "targetHost",
            "filterOperator", "equals",
            "filterValue", "a",
            "filterValue", "b"));
  }

  @Test
  void anyOfRejectsBlankMember() {
    assertBadRequest(
        params(
            "filterField", "targetHost",
            "filterOperator", "isAnyOf",
            "filterValue", "a",
            "filterValue", ""));
  }

  @Test
  void anyOfRejectsTooManyValues() {
    val p = params("filterField", "targetHost", "filterOperator", "isAnyOf");
    for (int i = 0; i <= ActiveFilter.MAX_VALUES; i++) p.add("filterValue", "h" + i);
    assertBadRequest(p);
  }

  @Test
  void unknownParametersAreIgnored() {
    assertThat(ActiveQuery.fromRequest(params("_", "123", "foo", "bar")).filter()).isNull();
  }

  @Test
  void pagingEchoesEffectiveSort() {
    val paging = ActiveQuery.fromRequest(params("pg", "2", "sz", "20")).paging();
    assertThat(paging.sortingOrder()).containsExactly(ActiveQuery.DEFAULT_ORDER);
    assertThat(List.of(paging.pageNumber(), paging.pageSize())).containsExactly(2, 20);
  }
}
