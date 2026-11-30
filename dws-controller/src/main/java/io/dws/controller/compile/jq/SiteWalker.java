package io.dws.controller.compile.jq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dws.controller.compile.jq.SiteVariables.Binding;
import io.dws.controller.compile.jq.SiteVariables.ScopeKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.experimental.UtilityClass;

/**
 * Depth-first walker over a workflow definition's raw JSON tree that emits every candidate
 * expression site in source order (design §D2, ADR 0015).
 */
@UtilityClass
class SiteWalker {

  private static final String DEFAULT_FOR_EACH = "item";
  private static final String DEFAULT_FOR_AT = "index";
  private static final String DEFAULT_CATCH_AS = "error";

  record Candidate(
      String owner,
      String site,
      JsonNode field,
      FieldRule rule,
      ScopeKind scopeKind,
      List<Binding> enclosingScope,
      List<Binding> ownBindings) {}

  static List<Candidate> walk(JsonNode rawSpec, String workflow) {
    List<Candidate> candidates = new ArrayList<>();
    if (rawSpec == null || !rawSpec.isObject()) {
      return List.of();
    }

    emit(
        candidates,
        workflow,
        "input.from",
        rawSpec.path("input").get("from"),
        FieldRule.DATA_FLOW,
        ScopeKind.WITH_CONTEXT,
        List.of(),
        List.of());

    walkTaskList(rawSpec.get("do"), List.of(), rawSpec, candidates);

    emit(
        candidates,
        workflow,
        "output.as",
        rawSpec.path("output").get("as"),
        FieldRule.DATA_FLOW,
        ScopeKind.WITH_CONTEXT,
        List.of(),
        List.of());

    walkEventStrategy(
        rawSpec.path("schedule").get("on"), workflow, "on", true, List.of(), candidates);

    return List.copyOf(candidates);
  }

  private static void walkTaskList(
      JsonNode list, List<Binding> scope, JsonNode root, List<Candidate> out) {
    if (list == null || !list.isArray()) {
      return;
    }
    for (JsonNode entry : list) {
      if (entry == null || !entry.isObject() || entry.isEmpty()) {
        continue;
      }
      Map.Entry<String, JsonNode> taskEntry = entry.properties().iterator().next();
      String taskName = taskEntry.getKey();
      JsonNode body = taskEntry.getValue();
      if (body == null || !body.isObject()) {
        continue;
      }
      walkTask(taskName, body, scope, root, out);
    }
  }

  private static void walkTask(
      String taskName, JsonNode body, List<Binding> scope, JsonNode root, List<Candidate> out) {
    emit(
        out,
        taskName,
        "input.from",
        body.path("input").get("from"),
        FieldRule.DATA_FLOW,
        ScopeKind.WITH_CONTEXT,
        scope,
        List.of());

    if (body.has("for")) {
      walkFor(taskName, body, scope, root, out);
    } else if (body.has("try")) {
      walkTry(taskName, body, scope, root, out);
    } else if (body.has("fork")) {
      walkTaskList(body.path("fork").get("branches"), scope, root, out);
    } else if (body.has("do")) {
      walkTaskList(body.get("do"), scope, root, out);
    } else if (body.has("set")) {
      emit(
          out,
          taskName,
          "set",
          body.get("set"),
          FieldRule.TOP_LEVEL,
          ScopeKind.SCOPE_ONLY,
          scope,
          List.of());
    } else if (body.has("switch")) {
      walkSwitch(taskName, body.get("switch"), scope, out);
    } else if (body.has("raise")) {
      walkRaise(taskName, body.get("raise"), scope, root, out);
    } else if (body.has("emit")) {
      emit(
          out,
          taskName,
          "emit",
          body.path("emit").path("event").get("with"),
          FieldRule.TEMPLATE,
          ScopeKind.SCOPE_ONLY,
          scope,
          List.of());
    } else if (body.has("call")) {
      walkCall(taskName, body, scope, out);
    } else if (body.has("run")) {
      walkRun(taskName, body.get("run"), scope, out);
    } else if (body.has("listen")) {
      walkEventStrategy(body.path("listen").get("to"), taskName, "to", false, scope, out);
    }

    emit(
        out,
        taskName,
        "output.as",
        body.path("output").get("as"),
        FieldRule.DATA_FLOW,
        ScopeKind.WITH_CONTEXT,
        scope,
        List.of());
    emit(
        out,
        taskName,
        "export.as",
        body.path("export").get("as"),
        FieldRule.DATA_FLOW,
        ScopeKind.WITH_CONTEXT,
        scope,
        List.of());
  }

  private static void walkFor(
      String taskName, JsonNode body, List<Binding> scope, JsonNode root, List<Candidate> out) {
    JsonNode forCfg = body.get("for");
    String eachName = textOrDefault(forCfg, "each", DEFAULT_FOR_EACH);
    String atName = textOrDefault(forCfg, "at", DEFAULT_FOR_AT);
    List<Binding> ownBindings =
        List.of(new Binding(eachName, taskName), new Binding(atName, taskName));

    if (forCfg != null && forCfg.isObject()) {
      emit(
          out,
          taskName,
          "in",
          forCfg.get("in"),
          FieldRule.WHOLE,
          ScopeKind.WITH_CONTEXT,
          scope,
          List.of());
    }
    emit(
        out,
        taskName,
        "while",
        body.get("while"),
        FieldRule.WHOLE,
        ScopeKind.FOR_WHILE,
        scope,
        ownBindings);

    walkTaskList(body.get("do"), append(scope, ownBindings), root, out);
  }

  private static void walkTry(
      String taskName, JsonNode body, List<Binding> scope, JsonNode root, List<Candidate> out) {
    walkTaskList(body.get("try"), scope, root, out);

    JsonNode catchNode = body.get("catch");
    if (catchNode == null || !catchNode.isObject()) {
      return;
    }

    String catchOwner = taskName + ".catch";
    String asName = textOrDefault(catchNode, "as", DEFAULT_CATCH_AS);
    List<Binding> catchOwn = List.of(new Binding(asName, taskName));

    emit(
        out,
        catchOwner,
        "when",
        catchNode.get("when"),
        FieldRule.WHOLE,
        ScopeKind.CATCH_CONDITION,
        scope,
        catchOwn);
    emit(
        out,
        catchOwner,
        "exceptWhen",
        catchNode.get("exceptWhen"),
        FieldRule.WHOLE,
        ScopeKind.CATCH_CONDITION,
        scope,
        catchOwn);

    JsonNode retryNode = resolveUseRef(catchNode.get("retry"), root, "retries");
    if (retryNode != null && retryNode.isObject()) {
      emit(
          out,
          catchOwner,
          "retry.when",
          retryNode.get("when"),
          FieldRule.WHOLE,
          ScopeKind.CATCH_CONDITION,
          scope,
          catchOwn);
      emit(
          out,
          catchOwner,
          "retry.exceptWhen",
          retryNode.get("exceptWhen"),
          FieldRule.WHOLE,
          ScopeKind.CATCH_CONDITION,
          scope,
          catchOwn);
    }

    walkTaskList(catchNode.get("do"), append(scope, catchOwn), root, out);
  }

  private static void walkSwitch(
      String taskName, JsonNode cases, List<Binding> scope, List<Candidate> out) {
    if (cases == null || !cases.isArray()) {
      return;
    }
    for (int i = 0; i < cases.size(); i++) {
      JsonNode item = cases.get(i);
      if (item == null || !item.isObject() || item.isEmpty()) {
        continue;
      }
      JsonNode caseBody = item.properties().iterator().next().getValue();
      if (caseBody != null && caseBody.isObject()) {
        emit(
            out,
            taskName,
            "switch." + i + ".when",
            caseBody.get("when"),
            FieldRule.WHOLE,
            ScopeKind.SCOPE_ONLY,
            scope,
            List.of());
      }
    }
  }

  private static void walkRaise(
      String taskName,
      JsonNode raiseNode,
      List<Binding> scope,
      JsonNode root,
      List<Candidate> out) {
    if (raiseNode == null || !raiseNode.isObject()) {
      return;
    }
    JsonNode errorNode = resolveUseRef(raiseNode.get("error"), root, "errors");
    if (errorNode != null && errorNode.isObject()) {
      emit(
          out,
          taskName,
          "raise",
          errorNode,
          FieldRule.RAISE,
          ScopeKind.SCOPE_ONLY,
          scope,
          List.of());
    }
  }

  private static void walkCall(
      String taskName, JsonNode body, List<Binding> scope, List<Candidate> out) {
    JsonNode callNode = body.get("call");
    JsonNode with = body.get("with");
    if (callNode == null || !callNode.isTextual() || with == null || !with.isObject()) {
      return;
    }
    switch (callNode.textValue()) {
      case "http" -> {
        emit(
            out,
            taskName,
            "with.headers",
            with.get("headers"),
            FieldRule.TEMPLATE,
            ScopeKind.SCOPE_ONLY,
            scope,
            List.of());
        emit(
            out,
            taskName,
            "with.query",
            with.get("query"),
            FieldRule.TEMPLATE,
            ScopeKind.SCOPE_ONLY,
            scope,
            List.of());
        emit(
            out,
            taskName,
            "with.body",
            with.get("body"),
            FieldRule.TEMPLATE,
            ScopeKind.SCOPE_ONLY,
            scope,
            List.of());
      }
      case "openapi" ->
          emit(
              out,
              taskName,
              "with.parameters",
              with.get("parameters"),
              FieldRule.TOP_LEVEL,
              ScopeKind.SCOPE_ONLY,
              scope,
              List.of());
      case "grpc" ->
          emit(
              out,
              taskName,
              "with.arguments",
              with.get("arguments"),
              FieldRule.TEMPLATE,
              ScopeKind.SCOPE_ONLY,
              scope,
              List.of());
      case "asyncapi" ->
          emit(
              out,
              taskName,
              "with.message",
              with.get("message"),
              FieldRule.TEMPLATE,
              ScopeKind.SCOPE_ONLY,
              scope,
              List.of());
      case "a2a" ->
          emit(
              out,
              taskName,
              "with.parameters",
              with.get("parameters"),
              FieldRule.BALANCED,
              ScopeKind.SCOPE_ONLY,
              scope,
              List.of());
      default -> {
        // Other call kinds have no registered expression sites.
      }
    }
  }

  private static void walkRun(
      String taskName, JsonNode runNode, List<Binding> scope, List<Candidate> out) {
    if (runNode == null || !runNode.isObject()) {
      return;
    }
    JsonNode target = runNode.has("shell") ? runNode.get("shell") : runNode.get("script");
    if (target == null || !target.isObject()) {
      return;
    }
    emit(
        out,
        taskName,
        "run.arguments",
        target.get("arguments"),
        FieldRule.TEMPLATE,
        ScopeKind.SCOPE_ONLY,
        scope,
        List.of());
    emit(
        out,
        taskName,
        "run.environment",
        target.get("environment"),
        FieldRule.TEMPLATE,
        ScopeKind.SCOPE_ONLY,
        scope,
        List.of());
  }

  private static void walkEventStrategy(
      JsonNode strategy,
      String ownerBase,
      String segment,
      boolean isTrigger,
      List<Binding> scope,
      List<Candidate> out) {
    if (strategy == null || !strategy.isObject()) {
      return;
    }
    if (strategy.has("one")) {
      walkEventFilter(strategy.get("one"), ownerBase + "." + segment + ".0", isTrigger, scope, out);
    } else if (strategy.has("all")) {
      walkEventFilters(strategy.get("all"), ownerBase + "." + segment, isTrigger, scope, out);
    } else if (strategy.has("any")) {
      walkEventFilters(strategy.get("any"), ownerBase + "." + segment, isTrigger, scope, out);
      JsonNode until = strategy.get("until");
      if (until != null && !until.isNull()) {
        if (until.isTextual()) {
          emit(
              out,
              ownerBase + "." + segment,
              "until",
              until,
              FieldRule.WHOLE,
              isTrigger ? ScopeKind.NONE : ScopeKind.WITH_CONTEXT,
              scope,
              List.of());
        } else if (until.isObject()) {
          walkEventStrategy(until, ownerBase, "until", isTrigger, scope, out);
        }
      }
    }
  }

  private static void walkEventFilters(
      JsonNode filters,
      String ownerPrefix,
      boolean isTrigger,
      List<Binding> scope,
      List<Candidate> out) {
    if (filters == null || !filters.isArray()) {
      return;
    }
    for (int i = 0; i < filters.size(); i++) {
      walkEventFilter(filters.get(i), ownerPrefix + "." + i, isTrigger, scope, out);
    }
  }

  private static void walkEventFilter(
      JsonNode filter,
      String filterOwner,
      boolean isTrigger,
      List<Binding> scope,
      List<Candidate> out) {
    if (filter == null || !filter.isObject()) {
      return;
    }
    JsonNode with = filter.get("with");
    if (with != null && with.isObject()) {
      if (!isTrigger) {
        ObjectNode withoutData = ((ObjectNode) with).deepCopy();
        withoutData.remove("data");
        emit(
            out,
            filterOwner,
            "with",
            withoutData,
            FieldRule.TEMPLATE,
            ScopeKind.WITH_CONTEXT,
            scope,
            List.of());
      }
      emit(
          out,
          filterOwner,
          "data",
          with.get("data"),
          FieldRule.TEMPLATE,
          ScopeKind.NONE,
          scope,
          List.of());
    }

    JsonNode correlate = filter.get("correlate");
    if (correlate != null && correlate.isObject()) {
      for (Map.Entry<String, JsonNode> entry : correlate.properties()) {
        String key = entry.getKey();
        JsonNode corr = entry.getValue();
        if (corr == null || !corr.isObject()) {
          continue;
        }
        if (!isTrigger) {
          emit(
              out,
              filterOwner,
              "correlate." + key + ".expect",
              corr.get("expect"),
              FieldRule.TEMPLATE,
              ScopeKind.WITH_CONTEXT,
              scope,
              List.of());
        }
        emit(
            out,
            filterOwner,
            "correlate." + key + ".from",
            corr.get("from"),
            FieldRule.WHOLE,
            ScopeKind.NONE,
            scope,
            List.of());
      }
    }
  }

  private static JsonNode resolveUseRef(JsonNode value, JsonNode root, String useSection) {
    if (value == null || value.isNull()) {
      return null;
    }
    if (value.isTextual()) {
      return root.path("use").path(useSection).get(value.textValue());
    }
    return value;
  }

  private static String textOrDefault(JsonNode parent, String field, String defaultValue) {
    if (parent == null || !parent.isObject()) {
      return defaultValue;
    }
    JsonNode value = parent.get(field);
    if (value == null || value.isNull()) {
      return defaultValue;
    }
    return value.isTextual() ? value.textValue() : defaultValue;
  }

  private static List<Binding> append(List<Binding> base, List<Binding> extra) {
    List<Binding> combined = new ArrayList<>(base.size() + extra.size());
    combined.addAll(base);
    combined.addAll(extra);
    return List.copyOf(combined);
  }

  private static void emit(
      List<Candidate> out,
      String owner,
      String site,
      JsonNode field,
      FieldRule rule,
      ScopeKind scopeKind,
      List<Binding> enclosingScope,
      List<Binding> ownBindings) {
    if (field == null || field.isNull() || field.isMissingNode()) {
      return;
    }
    out.add(new Candidate(owner, site, field, rule, scopeKind, enclosingScope, ownBindings));
  }
}
