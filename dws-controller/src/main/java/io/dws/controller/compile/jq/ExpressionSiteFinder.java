package io.dws.controller.compile.jq;

import com.fasterxml.jackson.databind.JsonNode;
import io.dws.controller.compile.AppIds;
import io.dws.controller.compile.CompilationException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import lombok.experimental.UtilityClass;

/**
 * Pure, framework-free compile-time expression-site finder shared by the v1 compiler, the v2
 * compiler and the OWS 6b trigger path (ADR 0014 Decision 7, ADR 0015, design §D1).
 *
 * <p>Given a definition's raw JSON tree, the kebab-cased workflow name and the app IDs already
 * claimed by the compiled version, returns every {@link ExpressionSite} in source order or throws
 * one {@link CompilationException} listing every error found.
 */
@UtilityClass
public class ExpressionSiteFinder {

  /** Appended to a non-DNS-1123 app-ID error: which user-written names form a site ID. */
  private static final String SITE_NAME_RULE =
      "the names that form an expression site's ID (workflow, task and correlation-key names)"
          + " must use only ASCII letters, digits, dashes and dots";

  public static List<ExpressionSite> find(
      JsonNode rawSpec, String workflow, ClaimedAppIds claimed) {
    Objects.requireNonNull(rawSpec, "rawSpec");
    Objects.requireNonNull(workflow, "workflow");
    Objects.requireNonNull(claimed, "claimed");

    SiteWalker.Walked walked = SiteWalker.walk(rawSpec, workflow);
    Collector collector = new Collector(claimed, walked.errors());
    for (SiteWalker.Candidate candidate : walked.candidates()) {
      if (TemplateRewriter.rewrite(candidate.field(), candidate.rule())
          instanceof TemplateRewriter.Rewritten rewritten) {
        collector.add(candidate, rewritten);
      }
    }
    return collector.sitesOrThrow();
  }

  /**
   * One {@link #find} call's state: the sites built so far, every error, the app IDs claimed so far
   * (seeded with the version's own) and the refused bindings already reported. A site is built
   * whenever its app ID is valid; if any error was found the sites are discarded and all errors are
   * thrown together (design §D8).
   */
  private static final class Collector {
    private final Map<String, String> seenAppIds;
    private final Set<SiteVariables.Binding> refusedBindings = new HashSet<>();
    private final List<ExpressionSite> sites = new ArrayList<>();
    private final List<String> errors;

    private Collector(ClaimedAppIds claimed, List<String> walkErrors) {
      this.seenAppIds = new LinkedHashMap<>(claimed.claimants());
      this.errors = new ArrayList<>(walkErrors);
    }

    private void add(SiteWalker.Candidate candidate, TemplateRewriter.Rewritten rewritten) {
      String id = candidate.owner() + ".jq." + candidate.site();
      String subject =
          "expression site '"
              + id
              + "' (owner '"
              + candidate.owner()
              + "', site '"
              + candidate.site()
              + "')";

      Optional<String> appId = claimAppId(id, subject);
      if (rewritten.hasEmptyPart()) {
        errors.add(subject + " has an empty jq expression");
      }
      List<String> variables = declaredVariables(candidate, subject);
      SortedSet<String> secrets = secretNames(rewritten.text(), subject);

      appId.ifPresent(
          valid ->
              sites.add(
                  new ExpressionSite(
                      candidate.owner(),
                      candidate.site(),
                      id,
                      valid,
                      rewritten.text(),
                      variables,
                      secrets)));
    }

    /** Derives the site's app ID and claims it; empty (with an error recorded) if invalid. */
    private Optional<String> claimAppId(String id, String subject) {
      String appId;
      try {
        appId = AppIds.derive(id, subject, SITE_NAME_RULE);
      } catch (CompilationException e) {
        errors.addAll(e.errors());
        return Optional.empty();
      }
      String previous = seenAppIds.putIfAbsent(appId, subject);
      if (previous != null) {
        errors.add(subject + " and " + previous + " both derive the app ID '" + appId + "'");
      }
      return Optional.of(appId);
    }

    private List<String> declaredVariables(SiteWalker.Candidate candidate, String subject) {
      SiteVariables.Result result =
          SiteVariables.resolve(
              candidate.scopeKind(), candidate.enclosingScope(), candidate.ownBindings());
      for (SiteVariables.Refusal refusal : result.refusals()) {
        // Nested sites inherit the declaring task's binding: report it once, at the first site.
        if (refusedBindings.add(refusal.binding())) {
          errors.add(subject + ": " + refusal.message());
        }
      }
      return result.variables();
    }

    private SortedSet<String> secretNames(String expression, String subject) {
      SecretScanner.Result result = SecretScanner.scan(expression);
      for (String error : result.errors()) {
        errors.add(subject + ": " + error);
      }
      return result.secrets();
    }

    private List<ExpressionSite> sitesOrThrow() {
      if (!errors.isEmpty()) {
        throw new CompilationException(errors);
      }
      return List.copyOf(sites);
    }
  }
}
