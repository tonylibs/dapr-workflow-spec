package io.dws.controller.compile.jq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.experimental.UtilityClass;

/**
 * Rewrites a DSL field containing jq expression parts into one deterministic jq expression (ADR
 * 0014 Decision 9 O-2; design §D4).
 */
@UtilityClass
class TemplateRewriter {

  /** Order-preserving compact JSON mapper for constants and object keys. */
  private static final ObjectMapper ORDERED_JSON = JsonMapper.builder().build();

  /** What a field rewrites to: nothing ({@link Absent}) or one expression ({@link Rewritten}). */
  sealed interface Result permits Absent, Rewritten {
    /** The rewritten expression text, or empty when the field holds no expression. */
    default Optional<String> expression() {
      return switch (this) {
        case Absent absent -> Optional.empty();
        case Rewritten rewritten -> Optional.of(rewritten.text());
      };
    }

    /** True when an expression exists but it, or one of its parts, is empty. */
    default boolean hasEmptyExpression() {
      return this instanceof Rewritten rewritten && rewritten.hasEmptyPart();
    }
  }

  /** The field is absent, or holds only constants. */
  enum Absent implements Result {
    INSTANCE
  }

  /**
   * The field's expression.
   *
   * @param text final jq expression text
   * @param hasEmptyPart true when the expression, or one of its parts, is empty
   */
  record Rewritten(String text, boolean hasEmptyPart) implements Result {}

  static Result rewrite(JsonNode field, FieldRule rule) {
    if (field == null || field.isNull() || field.isMissingNode()) {
      return Absent.INSTANCE;
    }
    if (field.isTextual()) {
      return rule.detectRootString(field.textValue())
          .<Result>map(expression -> new Rewritten(expression, expression.isEmpty()))
          .orElse(Absent.INSTANCE);
    }
    boolean isTemplateRoot =
        (field.isObject() && rule.allowsObjectAtRoot())
            || (field.isArray() && rule.allowsArrayAtRoot());
    if (!isTemplateRoot) {
      return Absent.INSTANCE;
    }
    Node analyzed = field.isObject() ? analyzeObject(field, rule, true) : analyzeArray(field, rule);
    return analyzed.hasParts()
        ? new Rewritten(render(analyzed), analyzed.hasEmptyPart())
        : Absent.INSTANCE;
  }

  private static Node analyzeObject(JsonNode object, FieldRule rule, boolean atRoot) {
    List<Entry> entries = new ArrayList<>();
    for (Map.Entry<String, JsonNode> property : object.properties()) {
      String key = property.getKey();
      JsonNode value = property.getValue();
      Node child =
          atRoot ? analyzeTopLevelProperty(key, value, rule) : analyzeNestedValue(value, rule);
      entries.add(new Entry(key, child));
    }
    boolean hasParts = entries.stream().anyMatch(entry -> entry.value().hasParts());
    return hasParts ? new ObjectTemplate(List.copyOf(entries)) : new Constant(object);
  }

  private static Node analyzeTopLevelProperty(String key, JsonNode value, FieldRule rule) {
    if (value.isTextual()) {
      return rule.detectTopLevelProperty(key, value.textValue())
          .<Node>map(Part::new)
          .orElseGet(() -> new Constant(value));
    }
    if (rule.descendsIntoNested()) {
      return analyzeNestedValue(value, rule);
    }
    return new Constant(value);
  }

  private static Node analyzeNestedValue(JsonNode value, FieldRule rule) {
    if (value.isTextual()) {
      return rule.detectNestedString(value.textValue())
          .<Node>map(Part::new)
          .orElseGet(() -> new Constant(value));
    }
    if (value.isObject()) {
      return analyzeObject(value, rule, false);
    }
    if (value.isArray()) {
      return analyzeArray(value, rule);
    }
    return new Constant(value);
  }

  private static Node analyzeArray(JsonNode array, FieldRule rule) {
    List<Node> elements = new ArrayList<>(array.size());
    for (JsonNode element : array) {
      elements.add(analyzeNestedValue(element, rule));
    }
    boolean hasParts = elements.stream().anyMatch(Node::hasParts);
    return hasParts ? new ArrayTemplate(List.copyOf(elements)) : new Constant(array);
  }

  private static String render(Node node) {
    StringBuilder out = new StringBuilder();
    append(node, out);
    return out.toString();
  }

  /**
   * Templates are only built when they hold at least one part, so they are never empty and always
   * render with their surrounding spaces ({@code { ... }} / {@code [ ... ]}).
   */
  private static void append(Node node, StringBuilder out) {
    switch (node) {
      case Constant constant -> out.append(compactJson(constant.value()));
      case Part part -> appendPart(part.expression(), out);
      case ObjectTemplate object -> {
        out.append("{ ");
        for (int i = 0; i < object.entries().size(); i++) {
          if (i > 0) {
            out.append(", ");
          }
          Entry entry = object.entries().get(i);
          out.append(compactJson(entry.key())).append(": ");
          append(entry.value(), out);
        }
        out.append(" }");
      }
      case ArrayTemplate array -> {
        out.append("[ ");
        for (int i = 0; i < array.elements().size(); i++) {
          if (i > 0) {
            out.append(", ");
          }
          append(array.elements().get(i), out);
        }
        out.append(" ]");
      }
    }
  }

  private static void appendPart(String expression, StringBuilder out) {
    out.append("([ ").append(expression);
    if (JqLexer.lex(expression).endsInComment()) {
      out.append('\n');
    }
    out.append(" ] | .[0])");
  }

  private static String compactJson(Object value) {
    try {
      return ORDERED_JSON.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Failed to serialize JSON constant", e);
    }
  }

  private sealed interface Node permits Constant, Part, ObjectTemplate, ArrayTemplate {
    boolean hasParts();

    boolean hasEmptyPart();
  }

  private record Constant(JsonNode value) implements Node {
    @Override
    public boolean hasParts() {
      return false;
    }

    @Override
    public boolean hasEmptyPart() {
      return false;
    }
  }

  private record Part(String expression) implements Node {
    @Override
    public boolean hasParts() {
      return true;
    }

    @Override
    public boolean hasEmptyPart() {
      return expression.isEmpty();
    }
  }

  private record Entry(String key, Node value) {}

  private record ObjectTemplate(List<Entry> entries) implements Node {
    @Override
    public boolean hasParts() {
      return true;
    }

    @Override
    public boolean hasEmptyPart() {
      return entries.stream().anyMatch(entry -> entry.value().hasEmptyPart());
    }
  }

  private record ArrayTemplate(List<Node> elements) implements Node {
    @Override
    public boolean hasParts() {
      return true;
    }

    @Override
    public boolean hasEmptyPart() {
      return elements.stream().anyMatch(Node::hasEmptyPart);
    }
  }
}
