package io.dws.controller.compile.jq;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Per-field expression detection rules, each matching the evaluator that handles that field today
 * (ADR 0015 Decision 1; design §D3).
 */
enum FieldRule {
  /**
   * Always a jq expression (wrapped or bare). Null, missing or whitespace-only means absent; {@code
   * ${}} after trimming is a present empty expression.
   */
  WHOLE("whole", false, false, false),

  /**
   * String form is always a jq expression like {@link #WHOLE}, except that a whitespace-only string
   * is a present empty expression, not absent: v1's {@code DataFlowPipeline} hands it to jq, which
   * refuses it. Object/array form uses {@link #TEMPLATE}.
   */
  DATA_FLOW("data-flow", true, true, true),

  /**
   * Recursive walk over objects and arrays (keys never evaluated); a string leaf is a part when
   * {@code trim()} starts with {@code ${} and ends with {@code }} (v1 {@code JqEvaluator}).
   */
  TEMPLATE("template", true, true, true),

  /**
   * String form uses {@link #WHOLE}; in an object, each top-level string value is a part (wrapped
   * or bare) and all nested values stay constant (v1 {@code EvaluateSetActivity}, {@code
   * dws-call-openapi}).
   */
  TOP_LEVEL("top-level", true, false, false),

  /**
   * String form uses {@link #WHOLE}; object/array form walks recursively using {@code
   * dws-call-a2a}'s brace-balanced whole-string wrapper (untrimmed).
   */
  BALANCED("balanced", true, true, true),

  /**
   * {@code raise.error} object: {@code type}, {@code title}, {@code instance} and {@code detail}
   * match the SDK's non-DOTALL regex {@code ^\s*\$\{.+\}\s*$}; {@code status} and all other fields
   * stay constant.
   */
  RAISE("raise", true, false, false);

  private static final Set<String> RAISE_EXPRESSION_FIELDS =
      Set.of("type", "title", "instance", "detail");
  private static final Pattern RAISE_PATTERN = Pattern.compile("^\\s*\\$\\{.+}\\s*$");

  private final String wireName;
  private final boolean allowsObjectAtRoot;
  private final boolean allowsArrayAtRoot;
  private final boolean descendsIntoNested;

  FieldRule(
      String wireName,
      boolean allowsObjectAtRoot,
      boolean allowsArrayAtRoot,
      boolean descendsIntoNested) {
    this.wireName = wireName;
    this.allowsObjectAtRoot = allowsObjectAtRoot;
    this.allowsArrayAtRoot = allowsArrayAtRoot;
    this.descendsIntoNested = descendsIntoNested;
  }

  static FieldRule fromWireName(String name) {
    for (FieldRule rule : values()) {
      if (rule.wireName.equals(name)) {
        return rule;
      }
    }
    throw new IllegalArgumentException("Unknown field rule: " + name);
  }

  boolean allowsObjectAtRoot() {
    return allowsObjectAtRoot;
  }

  boolean allowsArrayAtRoot() {
    return allowsArrayAtRoot;
  }

  boolean descendsIntoNested() {
    return descendsIntoNested;
  }

  /** Detects an expression when the field's root value is a string. */
  Optional<String> detectRootString(String value) {
    if (value == null) {
      return Optional.empty();
    }
    return switch (this) {
      case WHOLE, TOP_LEVEL, BALANCED -> detectWhole(value);
      case DATA_FLOW -> Optional.of(unwrapV1(value));
      case TEMPLATE -> detectWrappedV1(value);
      case RAISE -> Optional.empty();
    };
  }

  /** Detects an expression for a top-level property of a root object. */
  Optional<String> detectTopLevelProperty(String key, String value) {
    if (value == null) {
      return Optional.empty();
    }
    return switch (this) {
      case WHOLE -> Optional.empty();
      case DATA_FLOW, TEMPLATE -> detectWrappedV1(value);
      case TOP_LEVEL -> Optional.of(unwrapV1(value));
      case BALANCED -> detectBalancedWrapped(value);
      case RAISE ->
          RAISE_EXPRESSION_FIELDS.contains(key) && RAISE_PATTERN.matcher(value).matches()
              ? Optional.of(unwrapV1(value))
              : Optional.empty();
    };
  }

  /** Detects an expression for a string leaf nested inside an object or array. */
  Optional<String> detectNestedString(String value) {
    if (value == null) {
      return Optional.empty();
    }
    return switch (this) {
      case WHOLE, TOP_LEVEL, RAISE -> Optional.empty();
      case DATA_FLOW, TEMPLATE -> detectWrappedV1(value);
      case BALANCED -> detectBalancedWrapped(value);
    };
  }

  private static Optional<String> detectWhole(String value) {
    String trimmed = value.trim();
    if (trimmed.isEmpty()) {
      return Optional.empty();
    }
    if (trimmed.startsWith("${") && trimmed.endsWith("}")) {
      return Optional.of(trimmed.substring(2, trimmed.length() - 1).trim());
    }
    return Optional.of(trimmed);
  }

  /** Reproduces {@code dws-orchestrator}'s {@code JqEvaluator.isWrapped}/{@code unwrap}. */
  private static Optional<String> detectWrappedV1(String value) {
    String trimmed = value.trim();
    if (trimmed.startsWith("${") && trimmed.endsWith("}")) {
      return Optional.of(trimmed.substring(2, trimmed.length() - 1).trim());
    }
    return Optional.empty();
  }

  private static String unwrapV1(String value) {
    String trimmed = value.trim();
    if (trimmed.startsWith("${") && trimmed.endsWith("}")) {
      return trimmed.substring(2, trimmed.length() - 1).trim();
    }
    return trimmed;
  }

  /**
   * Reproduces {@code dws-call-a2a}'s {@code _match_wrapped_expression}: untrimmed whole-string
   * {@code ${...}} where the opening brace closes at the final character, ignoring braces inside
   * double-quoted strings with {@code \"} escapes.
   */
  private static Optional<String> detectBalancedWrapped(String value) {
    if (value.length() < 3 || !value.startsWith("${") || !value.endsWith("}")) {
      return Optional.empty();
    }
    int depth = 0;
    boolean inString = false;
    boolean escaped = false;
    for (int i = 1; i < value.length(); i++) {
      char c = value.charAt(i);
      if (inString) {
        if (escaped) {
          escaped = false;
        } else if (c == '\\') {
          escaped = true;
        } else if (c == '"') {
          inString = false;
        }
        continue;
      }
      if (c == '"') {
        inString = true;
      } else if (c == '{') {
        depth++;
      } else if (c == '}') {
        depth--;
        if (depth == 0) {
          return i == value.length() - 1
              ? Optional.of(value.substring(2, i).trim())
              : Optional.empty();
        }
      }
    }
    return Optional.empty();
  }
}
