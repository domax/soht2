/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;

public final class ActiveOrder extends SortingOrder<ActiveSorting> {

  @Builder
  @JsonCreator
  ActiveOrder(
      @JsonProperty("field") ActiveSorting field, @JsonProperty("direction") SortingDir direction) {
    super(field, direction);
  }
}
