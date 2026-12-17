/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import static java.util.Optional.ofNullable;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import lombok.Builder;

public final class ActivePaging extends Paging<ActiveSorting> {

  @Builder
  @JsonCreator
  ActivePaging(
      @JsonProperty("pageNumber") int pageNumber,
      @JsonProperty("pageSize") int pageSize,
      @JsonProperty("sorting") List<ActiveOrder> sorting) {
    super(
        pageNumber,
        pageSize,
        ofNullable(sorting)
            .map(o -> o.stream().map(v -> (SortingOrder<ActiveSorting>) v).toList())
            .orElse(null));
  }

  @JsonProperty("sorting")
  public List<ActiveOrder> sortingOrder() {
    return sortingOrder(sorting());
  }

  static List<ActiveOrder> sortingOrder(List<SortingOrder<ActiveSorting>> sorting) {
    return ofNullable(sorting)
        .map(orders ->
            orders.stream()
                .map(order ->
                    order instanceof ActiveOrder activeOrder
                        ? activeOrder
                        : ActiveOrder.builder()
                            .field(order.field())
                            .direction(order.direction())
                            .build())
                .toList())
        .orElse(null);
  }
}
