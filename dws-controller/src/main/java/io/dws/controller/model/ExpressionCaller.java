package io.dws.controller.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Objects;

/**
 * The one app allowed to invoke an expression function (ADR 0016 Decision 1). Supplied by whoever
 * plans the functions, never derived from a site's owner path.
 *
 * @param appId the caller's Dapr app ID
 * @param namespace the caller's namespace, or {@code null} for the workflow version's namespace
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ExpressionCaller(String appId, String namespace) {

  public ExpressionCaller {
    Objects.requireNonNull(appId, "appId");
  }
}
