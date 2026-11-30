package io.dws.controller.compile.jq;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.experimental.UtilityClass;

/**
 * Builds and validates a site's declared {@code JQ_VARIABLES} list following v1's scope rules plus
 * the ADR 0014 inventory (design §D6).
 *
 * <p>Mirrors {@code dws-jq}'s variable-name regex and reserved-name set ({@code
 * dws-jq/internal/config/config.go}).
 */
@UtilityClass
class SiteVariables {

  private static final String CONTEXT = "context";
  private static final Pattern VARIABLE_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
  private static final Set<String> RESERVED = Set.of("secrets", "ENV", "__loc__");

  /**
   * Which binding groups a site declares, in declaration order: {@code context}, then the enclosing
   * scope variables, then the site's own bindings.
   */
  enum ScopeKind {
    /** {@code context} + enclosing scope variables (data-flow, {@code for.in}, listen context). */
    WITH_CONTEXT(true, true, false),
    /** {@code context} + enclosing scope variables + loop's own {@code each}/{@code at}. */
    FOR_WHILE(true, true, true),
    /** {@code context} + catch's {@code as} only (no enclosing scope variables). */
    CATCH_CONDITION(true, false, true),
    /** Enclosing scope variables only (step sites: set, switch, raise, emit, call, run). */
    SCOPE_ONLY(false, true, false),
    /**
     * No declared variables (event-bound listen/schedule.on data, correlate.from, trigger until).
     */
    NONE(false, false, false);

    private final boolean includesContext;
    private final boolean includesEnclosing;
    private final boolean includesOwn;

    ScopeKind(boolean includesContext, boolean includesEnclosing, boolean includesOwn) {
      this.includesContext = includesContext;
      this.includesEnclosing = includesEnclosing;
      this.includesOwn = includesOwn;
    }
  }

  /**
   * A declared variable name and what declares it.
   *
   * @param declaredByTask the {@code for} / {@code try} task that binds the name, or {@link
   *     #IMPLICIT} for {@code $context}, which no task declares
   */
  record Binding(String name, String declaredByTask) {
    static final String IMPLICIT = "(implicit)";

    Binding {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(declaredByTask, "declaredByTask");
    }
  }

  /** {@code $context}: always a valid name, so it never reaches a refusal message. */
  private static final Binding CONTEXT_BINDING = new Binding(CONTEXT, Binding.IMPLICIT);

  /** A declared variable {@code dws-jq} would refuse, with the reason. */
  record Refusal(Binding binding, String message) {}

  /**
   * The declared names, plus every refused binding. A binding is inherited by every site nested
   * under its declaring task, so callers report each {@link Refusal#binding()} once.
   */
  record Result(List<String> variables, List<Refusal> refusals) {
    List<String> errors() {
      return refusals.stream().map(Refusal::message).toList();
    }
  }

  static Result resolve(ScopeKind kind, List<Binding> enclosingScope, List<Binding> ownBindings) {
    Map<String, Binding> ordered = new LinkedHashMap<>();
    if (kind.includesContext) {
      ordered.put(CONTEXT, CONTEXT_BINDING);
    }
    if (kind.includesEnclosing) {
      putAllAbsent(ordered, enclosingScope);
    }
    if (kind.includesOwn) {
      putAllAbsent(ordered, ownBindings);
    }

    List<String> variables = new ArrayList<>(ordered.size());
    List<Refusal> refusals = new ArrayList<>();
    for (Binding binding : ordered.values()) {
      String name = binding.name();
      if (!VARIABLE_NAME.matcher(name).matches()) {
        refusals.add(
            new Refusal(
                binding,
                "declared variable '"
                    + name
                    + "' (declared by task '"
                    + binding.declaredByTask()
                    + "') must match "
                    + VARIABLE_NAME.pattern()));
      } else if (RESERVED.contains(name)) {
        refusals.add(
            new Refusal(
                binding,
                "declared variable '"
                    + name
                    + "' (declared by task '"
                    + binding.declaredByTask()
                    + "') is reserved by dws-jq"));
      } else {
        variables.add(name);
      }
    }
    return new Result(List.copyOf(variables), List.copyOf(refusals));
  }

  /** De-duplicates by name, keeping the first occurrence (v1 shadows; dws-jq refuses repeats). */
  private static void putAllAbsent(Map<String, Binding> ordered, List<Binding> bindings) {
    for (Binding binding : bindings) {
      ordered.putIfAbsent(binding.name(), binding);
    }
  }
}
