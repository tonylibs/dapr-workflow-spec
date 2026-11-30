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
import java.util.Set;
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
    Map<String, String> seenAppIds = new LinkedHashMap<>(claimed.claimants());
    List<ExpressionSite> sites = new ArrayList<>();
    List<String> errors = new ArrayList<>(walked.errors());
    Set<SiteVariables.Binding> refusedBindings = new HashSet<>();

    for (SiteWalker.Candidate candidate : walked.candidates()) {
      if (!(TemplateRewriter.rewrite(candidate.field(), candidate.rule())
          instanceof TemplateRewriter.Rewritten rewritten)) {
        continue;
      }

      String id = candidate.owner() + ".jq." + candidate.site();
      String subject =
          "expression site '"
              + id
              + "' (owner '"
              + candidate.owner()
              + "', site '"
              + candidate.site()
              + "')";

      String appId = null;
      try {
        appId = AppIds.derive(id, subject, SITE_NAME_RULE);
      } catch (CompilationException e) {
        errors.addAll(e.errors());
      }

      if (appId != null) {
        String previous = seenAppIds.putIfAbsent(appId, subject);
        if (previous != null) {
          errors.add(subject + " and " + previous + " both derive the app ID '" + appId + "'");
        }
      }

      if (rewritten.hasEmptyPart()) {
        errors.add(subject + " has an empty jq expression");
      }

      String expression = rewritten.text();
      SiteVariables.Result variableResult =
          SiteVariables.resolve(
              candidate.scopeKind(), candidate.enclosingScope(), candidate.ownBindings());
      for (SiteVariables.Refusal refusal : variableResult.refusals()) {
        // Nested sites inherit the declaring task's binding: report it once, at the first site.
        if (refusedBindings.add(refusal.binding())) {
          errors.add(subject + ": " + refusal.message());
        }
      }

      SecretScanner.Result secretResult = SecretScanner.scan(expression);
      for (String secretError : secretResult.errors()) {
        errors.add(subject + ": " + secretError);
      }

      if (errors.isEmpty() && appId != null) {
        sites.add(
            new ExpressionSite(
                candidate.owner(),
                candidate.site(),
                id,
                appId,
                expression,
                variableResult.variables(),
                secretResult.secrets()));
      }
    }

    if (!errors.isEmpty()) {
      throw new CompilationException(errors);
    }
    return List.copyOf(sites);
  }
}
