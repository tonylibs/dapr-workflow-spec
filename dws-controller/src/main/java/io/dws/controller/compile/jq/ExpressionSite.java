package io.dws.controller.compile.jq;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * One compile-time jq expression site produced by {@link ExpressionSiteFinder} (ADR 0014 Decision 7
 * &amp; ADR 0015).
 *
 * <p>Maps one-to-one onto {@code dws-jq}'s configuration contract: {@code expression} → {@code
 * JQ_EXPRESSION}, {@code variables} → {@code JQ_VARIABLES}, {@code id} → {@code JQ_SITE}, {@code
 * appId} → Knative Service name and Dapr app ID, and a non-empty {@code secrets} → {@code
 * JQ_SECRET_STORE} plus a Dapr secret scope listing exactly those names.
 *
 * @param owner dotted path of what the expression belongs to (e.g. {@code processItems}, {@code
 *     fulfillOrder.catch}, {@code order-flow.on.0})
 * @param site site name within the owner (e.g. {@code while}, {@code when}, {@code data})
 * @param id unsanitized site identifier {@code <owner>.jq.<site>}
 * @param appId DNS-1123 sanitized Dapr app ID derived from {@code id}
 * @param expression final jq expression text
 * @param variables ordered, duplicate-free list of declared variable names without {@code $}
 * @param secrets sorted, duplicate-free set of static {@code $secrets} names read by the expression
 */
public record ExpressionSite(
    String owner,
    String site,
    String id,
    String appId,
    String expression,
    List<String> variables,
    Set<String> secrets) {

  public ExpressionSite {
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(site, "site");
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(appId, "appId");
    Objects.requireNonNull(expression, "expression");
    Objects.requireNonNull(variables, "variables");
    Objects.requireNonNull(secrets, "secrets");
    variables = List.copyOf(variables);
    secrets = Collections.unmodifiableSortedSet(new TreeSet<>(secrets));
  }

  /** How this site is named in error messages. */
  public String subject() {
    return subject(id, owner, site);
  }

  static String subject(String id, String owner, String site) {
    return "expression site '" + id + "' (owner '" + owner + "', site '" + site + "')";
  }
}
