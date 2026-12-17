/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import static java.util.Optional.ofNullable;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import lombok.Builder;
import net.soht2.common.dto.Soht2Connection;

/** A page of currently active connections. */
public final class ActivePage extends Page<Soht2Connection, ActiveSorting> {

  @Builder
  @JsonCreator
  private ActivePage(
      @JsonProperty("paging") ActivePaging paging,
      @JsonProperty("totalItems") Long totalItems,
      @JsonProperty("data") List<Soht2Connection> data) {
    super(paging, totalItems, data);
  }

  @JsonProperty
  @Override
  public ActivePaging paging() {
    return ofNullable(super.paging())
        .map(p ->
            p instanceof ActivePaging activePaging
                ? activePaging
                : ActivePaging.builder()
                    .pageNumber(p.pageNumber())
                    .pageSize(p.pageSize())
                    .sorting(ActivePaging.sortingOrder(p.sorting()))
                    .build())
        .orElse(null);
  }
}
