package io.dws.controller.model;

import io.dws.controller.compile.jq.ExpressionSite;
import java.util.Objects;

/**
 * One {@code dws-jq} function of a workflow version: the site it evaluates and its only caller.
 *
 * @param site the compile-time expression site
 * @param caller the app admitted to invoke it
 */
public record ExpressionFunction(ExpressionSite site, ExpressionCaller caller) {

  public ExpressionFunction {
    Objects.requireNonNull(site, "site");
    Objects.requireNonNull(caller, "caller");
  }
}
