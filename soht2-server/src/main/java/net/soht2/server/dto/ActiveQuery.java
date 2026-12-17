/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import static net.soht2.server.service.ExceptionHelper.badRequest;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import org.jspecify.annotations.Nullable;
import org.springframework.util.MultiValueMap;

/**
 * A validated active connections query: one-page request with a single sort criterion and an
 * optional single filter criterion.
 *
 * @param paging the requested page, its size, and the effective sort order
 * @param filter the optional filter criterion
 */
public record ActiveQuery(ActivePaging paging, @Nullable ActiveFilter filter) {

  public static final String PARAM_PAGE = "pg";
  public static final String PARAM_SIZE = "sz";
  public static final String PARAM_SORT = "sort";
  public static final String PARAM_FILTER_FIELD = "filterField";
  public static final String PARAM_FILTER_OPERATOR = "filterOperator";
  public static final String PARAM_FILTER_VALUE = "filterValue";

  public static final int DEFAULT_PAGE_SIZE = 50;
  public static final int MAX_PAGE_SIZE = 1000;
  public static final ActiveOrder DEFAULT_ORDER =
      ActiveOrder.builder().field(ActiveSorting.openedAt).direction(SortingDir.DESC).build();

  /** The result of applying a query to captured connections. */
  public record Selection(long totalItems, List<Soht2Connection> data) {}

  /**
   * Parses and validates the active query from raw request parameters. Unknown parameters are
   * ignored.
   *
   * @param params all request query parameters
   * @return the validated query
   * @throws org.springframework.web.server.ResponseStatusException with HTTP 400 when invalid
   */
  public static ActiveQuery fromRequest(MultiValueMap<String, String> params) {
    val pageNumber = parseInt(params, PARAM_PAGE, 0);
    if (pageNumber < 0) throw badRequest("Parameter pg must be greater than or equal to 0");
    val pageSize = parseInt(params, PARAM_SIZE, DEFAULT_PAGE_SIZE);
    if (pageSize < 1 || pageSize > MAX_PAGE_SIZE)
      throw badRequest("Parameter sz must be between 1 and " + MAX_PAGE_SIZE);

    val sort = scalar(params, PARAM_SORT);
    val order = sort == null ? DEFAULT_ORDER : parseOrder(sort);

    val filterField = scalar(params, PARAM_FILTER_FIELD);
    val filterOperator = scalar(params, PARAM_FILTER_OPERATOR);
    val filterValues = params.get(PARAM_FILTER_VALUE);
    val filter =
        filterField == null && filterOperator == null && filterValues == null
            ? null
            : ActiveFilter.fromRequest(filterField, filterOperator, filterValues);

    return new ActiveQuery(
        ActivePaging.builder()
            .pageNumber(pageNumber)
            .pageSize(pageSize)
            .sorting(List.of(order))
            .build(),
        filter);
  }

  private static @Nullable String scalar(MultiValueMap<String, String> params, String name) {
    val values = params.get(name);
    if (values == null || values.isEmpty()) return null;
    if (values.size() > 1) throw badRequest("Parameter " + name + " must not be repeated");
    val value = values.getFirst();
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static int parseInt(MultiValueMap<String, String> params, String name, int def) {
    val value = scalar(params, name);
    if (value == null) return def;
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw badRequest("Parameter " + name + " must be an integer: " + value);
    }
  }

  private static ActiveOrder parseOrder(String sort) {
    if (sort.contains(",")) throw badRequest("Only one sort criterion is supported: " + sort);
    val parts = sort.split(":", -1);
    if (parts.length > 2) throw badRequest("Invalid sort criterion: " + sort);
    val field = ActiveSorting.fromName(parts[0]);
    if (field == null) throw badRequest("Unsupported sort field: " + parts[0]);
    final SortingDir direction;
    try {
      direction =
          parts.length > 1 ? SortingDir.valueOf(parts[1].toUpperCase(Locale.ROOT)) : SortingDir.ASC;
    } catch (IllegalArgumentException e) {
      throw badRequest("Unsupported sort direction: " + parts[1]);
    }
    return ActiveOrder.builder().field(field).direction(direction).build();
  }

  /** The effective sort order of this query. */
  public ActiveOrder order() {
    val orders = paging.sortingOrder();
    return orders == null || orders.isEmpty() ? DEFAULT_ORDER : orders.getFirst();
  }

  /**
   * Builds the comparator of this query: the selected field in the selected direction, with missing
   * values last, followed by an ascending connection ID tie-breaker.
   */
  public Comparator<Soht2Connection> comparator() {
    val order = order();
    val primary = order.field().comparator(order.direction());
    return order.field() == ActiveSorting.id
        ? primary
        : primary.thenComparing(ActiveSorting.id.comparator(SortingDir.ASC));
  }

  /**
   * Filters, sorts, counts, and slices the captured connections. The input must be a request-local
   * view whose values do not change during the query.
   *
   * @param captured the captured, already authorized connections
   * @return the total number of matching connections and the selected page
   */
  public Selection select(List<Soht2Connection> captured) {
    val matching =
        (filter == null ? captured.stream() : captured.stream().filter(filter))
            .sorted(comparator())
            .toList();
    val total = (long) matching.size();
    val offset = (long) paging.pageNumber() * paging.pageSize();
    if (offset >= total) return new Selection(total, List.of());
    val end = Math.min(total, offset + paging.pageSize());
    return new Selection(total, matching.subList((int) offset, (int) end));
  }
}
