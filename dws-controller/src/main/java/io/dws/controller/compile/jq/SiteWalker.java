package io.dws.controller.compile.jq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dws.controller.compile.jq.SiteVariables.Binding;
import io.dws.controller.compile.jq.SiteVariables.ScopeKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

  /** Catch and retry condition fields, in emission order. */
  private static final List<String> CONDITION_FIELDS = List.of("when", "exceptWhen");

  /** {@code run.shell} / {@code run.script} fields, in emission order. */
  private static final List<String> RUN_FIELDS = List.of("arguments", "environment");

  /**
   * {@code with} fields per {@code call} kind, in emission order (spec field table). Call kinds not
   * listed have no expression sites.
   */
  private static final Map<String, List<CallSite>> CALL_SITES =
      Map.of(
          "http",
          List.of(
              new CallSite("headers", FieldRule.TEMPLATE),
              new CallSite("query", FieldRule.TEMPLATE),
              new CallSite("body", FieldRule.TEMPLATE)),
          "openapi",
          List.of(new CallSite("parameters", FieldRule.TOP_LEVEL)),
          "grpc",
          List.of(new CallSite("arguments", FieldRule.TEMPLATE)),
          "asyncapi",
          List.of(new CallSite("message", FieldRule.TEMPLATE)),
          "a2a",
          List.of(new CallSite("parameters", FieldRule.BALANCED)));

  record Candidate(
      String owner,
      String site,
      JsonNode field,
      FieldRule rule,
      ScopeKind scopeKind,
      List<Binding> enclosingScope,
      List<Binding> ownBindings) {}

  /**
   * The candidates in source order, plus the errors the walk itself found: a {@code catch.retry} or
   * {@code raise.error} naming an entry missing from {@code use.retries} / {@code use.errors}.
   */
  record Walked(List<Candidate> candidates, List<String> errors) {}

  static Walked walk(JsonNode rawSpec, String workflow) {
    if (rawSpec == null || !rawSpec.isObject()) {
      return new Walked(List.of(), List.of());
    }
    Walk walk = new Walk(rawSpec);
    walk.workflow(new Owner(workflow, List.of()));
    return new Walked(List.copyOf(walk.out), List.copyOf(walk.errors));
  }

  /** One {@code with} field of a {@code call} task; its site name is {@code with.<field>}. */
  private record CallSite(String field, FieldRule rule) {}

  /** An owner path plus the enclosing scope variables every site under it inherits. */
  private record Owner(String name, List<Binding> scope) {
    Owner child(String segment) {
      return new Owner(name + "." + segment, scope);
    }
  }

  /** One walk over one definition: holds the root (for {@code use.*} lookups) and the output. */
  private static final class Walk {
    private final JsonNode root;
    private final List<Candidate> out = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();

    private Walk(JsonNode root) {
      this.root = root;
    }

    private void workflow(Owner owner) {
      dataFlow(owner, "input.from", root.path("input").get("from"));
      taskList(root.get("do"), owner.scope());
      dataFlow(owner, "output.as", root.path("output").get("as"));
      eventStrategy(root.path("schedule").get("on"), owner.child("on"), owner, true);
    }

    private void taskList(JsonNode list, List<Binding> scope) {
      if (list == null || !list.isArray()) {
        return;
      }
      for (JsonNode entry : list) {
        singleEntry(entry)
            .filter(task -> task.getValue().isObject())
            .ifPresent(task -> task(new Owner(task.getKey(), scope), task.getValue()));
      }
    }

    private void task(Owner owner, JsonNode body) {
      dataFlow(owner, "input.from", body.path("input").get("from"));

      if (body.has("for")) {
        forTask(owner, body);
      } else if (body.has("try")) {
        tryTask(owner, body);
      } else if (body.has("fork")) {
        taskList(body.path("fork").get("branches"), owner.scope());
      } else if (body.has("do")) {
        taskList(body.get("do"), owner.scope());
      } else if (body.has("set")) {
        step(owner, "set", body.get("set"), FieldRule.TOP_LEVEL);
      } else if (body.has("switch")) {
        switchTask(owner, body.get("switch"));
      } else if (body.has("raise")) {
        raiseTask(owner, body.get("raise"));
      } else if (body.has("emit")) {
        step(owner, "emit", body.path("emit").path("event").get("with"), FieldRule.TEMPLATE);
      } else if (body.has("call")) {
        callTask(owner, body);
      } else if (body.has("run")) {
        runTask(owner, body.get("run"));
      } else if (body.has("listen")) {
        eventStrategy(body.path("listen").get("to"), owner.child("to"), owner, false);
      }

      dataFlow(owner, "output.as", body.path("output").get("as"));
      dataFlow(owner, "export.as", body.path("export").get("as"));
    }

    private void forTask(Owner owner, JsonNode body) {
      JsonNode forCfg = body.get("for");
      List<Binding> loopBindings =
          List.of(
              new Binding(textOrDefault(forCfg, "each", DEFAULT_FOR_EACH), owner.name()),
              new Binding(textOrDefault(forCfg, "at", DEFAULT_FOR_AT), owner.name()));

      site(owner, "in", body.path("for").get("in"), FieldRule.WHOLE, ScopeKind.WITH_CONTEXT);
      site(owner, "while", body.get("while"), FieldRule.WHOLE, ScopeKind.FOR_WHILE, loopBindings);

      taskList(body.get("do"), append(owner.scope(), loopBindings));
    }

    private void tryTask(Owner owner, JsonNode body) {
      taskList(body.get("try"), owner.scope());

      JsonNode catchNode = body.get("catch");
      if (catchNode == null || !catchNode.isObject()) {
        return;
      }

      Owner catchOwner = owner.child("catch");
      List<Binding> errorBinding =
          List.of(new Binding(textOrDefault(catchNode, "as", DEFAULT_CATCH_AS), owner.name()));

      conditions(catchOwner, "", catchNode, errorBinding);
      JsonNode retryNode =
          resolveUseRef(catchNode.get("retry"), "retries", "retry policy", catchOwner, "retry");
      if (retryNode != null && retryNode.isObject()) {
        conditions(catchOwner, "retry.", retryNode, errorBinding);
      }

      taskList(catchNode.get("do"), append(owner.scope(), errorBinding));
    }

    private void conditions(
        Owner catchOwner, String sitePrefix, JsonNode parent, List<Binding> errorBinding) {
      for (String field : CONDITION_FIELDS) {
        site(
            catchOwner,
            sitePrefix + field,
            parent.get(field),
            FieldRule.WHOLE,
            ScopeKind.CATCH_CONDITION,
            errorBinding);
      }
    }

    private void switchTask(Owner owner, JsonNode cases) {
      if (cases == null || !cases.isArray()) {
        return;
      }
      for (int i = 0; i < cases.size(); i++) {
        String site = "switch." + i + ".when";
        singleEntry(cases.get(i))
            .map(Map.Entry::getValue)
            .filter(JsonNode::isObject)
            .ifPresent(caseBody -> step(owner, site, caseBody.get("when"), FieldRule.WHOLE));
      }
    }

    private void raiseTask(Owner owner, JsonNode raiseNode) {
      if (raiseNode == null || !raiseNode.isObject()) {
        return;
      }
      JsonNode errorNode = resolveUseRef(raiseNode.get("error"), "errors", "error", owner, "raise");
      if (errorNode != null && errorNode.isObject()) {
        step(owner, "raise", errorNode, FieldRule.RAISE);
      }
    }

    private void callTask(Owner owner, JsonNode body) {
      JsonNode callNode = body.get("call");
      JsonNode with = body.get("with");
      if (callNode == null || !callNode.isTextual() || with == null || !with.isObject()) {
        return;
      }
      for (CallSite callSite : CALL_SITES.getOrDefault(callNode.textValue(), List.of())) {
        step(owner, "with." + callSite.field(), with.get(callSite.field()), callSite.rule());
      }
    }

    private void runTask(Owner owner, JsonNode runNode) {
      if (runNode == null || !runNode.isObject()) {
        return;
      }
      JsonNode target = runNode.has("shell") ? runNode.get("shell") : runNode.get("script");
      if (target == null || !target.isObject()) {
        return;
      }
      for (String field : RUN_FIELDS) {
        step(owner, "run." + field, target.get(field), FieldRule.TEMPLATE);
      }
    }

    /**
     * Walks a consumption strategy whose filters and string {@code until} belong to {@code
     * strategyOwner}. A nested {@code until} strategy hangs off {@code untilBase}: the task or
     * workflow for {@code to}/{@code on} ({@code <task>.until}), then the enclosing {@code until}
     * for each deeper level ({@code <task>.until.until}), so no two levels share an owner.
     */
    private void eventStrategy(
        JsonNode strategy, Owner strategyOwner, Owner untilBase, boolean isTrigger) {
      if (strategy == null || !strategy.isObject()) {
        return;
      }
      if (strategy.has("one")) {
        eventFilter(strategy.get("one"), strategyOwner.child("0"), isTrigger);
      } else if (strategy.has("all")) {
        eventFilters(strategy.get("all"), strategyOwner, isTrigger);
      } else if (strategy.has("any")) {
        eventFilters(strategy.get("any"), strategyOwner, isTrigger);
        JsonNode until = strategy.get("until");
        if (until != null && until.isTextual()) {
          site(
              strategyOwner,
              "until",
              until,
              FieldRule.WHOLE,
              isTrigger ? ScopeKind.NONE : ScopeKind.WITH_CONTEXT);
        } else if (until != null && until.isObject()) {
          Owner untilOwner = untilBase.child("until");
          eventStrategy(until, untilOwner, untilOwner, isTrigger);
        }
      }
    }

    private void eventFilters(JsonNode filters, Owner strategyOwner, boolean isTrigger) {
      if (filters == null || !filters.isArray()) {
        return;
      }
      for (int i = 0; i < filters.size(); i++) {
        eventFilter(filters.get(i), strategyOwner.child(String.valueOf(i)), isTrigger);
      }
    }

    /**
     * A trigger ({@code schedule.on}) filter has no workflow context, so only its event-bound
     * {@code data} and {@code correlate.from} sites exist; a {@code listen} filter also gets the
     * context-bound {@code with} (minus {@code data}) and {@code correlate.expect} sites.
     */
    private void eventFilter(JsonNode filter, Owner filterOwner, boolean isTrigger) {
      if (filter == null || !filter.isObject()) {
        return;
      }
      JsonNode with = filter.get("with");
      if (with != null && with.isObject()) {
        if (!isTrigger) {
          ObjectNode withoutData = ((ObjectNode) with).deepCopy();
          withoutData.remove("data");
          site(filterOwner, "with", withoutData, FieldRule.TEMPLATE, ScopeKind.WITH_CONTEXT);
        }
        site(filterOwner, "data", with.get("data"), FieldRule.TEMPLATE, ScopeKind.NONE);
      }

      JsonNode correlate = filter.get("correlate");
      if (correlate == null || !correlate.isObject()) {
        return;
      }
      for (Map.Entry<String, JsonNode> entry : correlate.properties()) {
        String prefix = "correlate." + entry.getKey();
        JsonNode corr = entry.getValue();
        if (!corr.isObject()) {
          continue;
        }
        if (!isTrigger) {
          site(
              filterOwner,
              prefix + ".expect",
              corr.get("expect"),
              FieldRule.TEMPLATE,
              ScopeKind.WITH_CONTEXT);
        }
        site(filterOwner, prefix + ".from", corr.get("from"), FieldRule.WHOLE, ScopeKind.NONE);
      }
    }

    /**
     * An inline definition, or the entry a name refers to in {@code use.<useSection>}. A name with
     * no entry is an error, worded as the orchestrator's {@code CatchPolicy} / {@code
     * RaiseErrorActivity} word it when v1 reaches it at run time; the walk then has no sites for
     * it.
     */
    private JsonNode resolveUseRef(
        JsonNode value, String useSection, String what, Owner owner, String site) {
      if (value == null || value.isNull() || !value.isTextual()) {
        return value;
      }
      String name = value.textValue();
      JsonNode named = root.path("use").path(useSection).get(name);
      if (named == null) {
        errors.add(
            "owner '"
                + owner.name()
                + "', site '"
                + site
                + "': "
                + what
                + " '"
                + name
                + "' is not defined in the document's use."
                + useSection);
      }
      return named;
    }

    /** A data-flow site: {@code input.from}, {@code output.as} or {@code export.as}. */
    private void dataFlow(Owner owner, String site, JsonNode field) {
      site(owner, site, field, FieldRule.DATA_FLOW, ScopeKind.WITH_CONTEXT);
    }

    /** A step site (set, switch, raise, emit, call, run): enclosing scope variables only. */
    private void step(Owner owner, String site, JsonNode field, FieldRule rule) {
      site(owner, site, field, rule, ScopeKind.SCOPE_ONLY);
    }

    private void site(Owner owner, String site, JsonNode field, FieldRule rule, ScopeKind kind) {
      site(owner, site, field, rule, kind, List.of());
    }

    private void site(
        Owner owner,
        String site,
        JsonNode field,
        FieldRule rule,
        ScopeKind kind,
        List<Binding> ownBindings) {
      if (field == null || field.isNull() || field.isMissingNode()) {
        return;
      }
      out.add(new Candidate(owner.name(), site, field, rule, kind, owner.scope(), ownBindings));
    }
  }

  /** The single {@code name: body} entry of a task-list or switch-case item, if it is one. */
  private static Optional<Map.Entry<String, JsonNode>> singleEntry(JsonNode item) {
    if (item == null || !item.isObject() || item.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(item.properties().iterator().next());
  }

  private static String textOrDefault(JsonNode parent, String field, String defaultValue) {
    return Optional.ofNullable(parent)
        .map(node -> node.get(field))
        .filter(JsonNode::isTextual)
        .map(JsonNode::textValue)
        .orElse(defaultValue);
  }

  private static List<Binding> append(List<Binding> base, List<Binding> extra) {
    List<Binding> combined = new ArrayList<>(base.size() + extra.size());
    combined.addAll(base);
    combined.addAll(extra);
    return List.copyOf(combined);
  }
}
