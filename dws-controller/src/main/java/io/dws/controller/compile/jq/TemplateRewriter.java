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

  record Result(Optional<String> expression, boolean hasEmptyExpression) {
    static final Result ABSENT = new Result(Optional.empty(), false);
  }

  static Result rewrite(JsonNode field, FieldRule rule) {
    if (field == null || field.isNull() || field.isMissingNode()) {
      return Result.ABSENT;
    }
    if (field.isTextual()) {
      return rule.detectRootString(field.textValue())
          .map(expr -> new Result(Optional.of(expr), expr.isEmpty()))
          .orElse(Result.ABSENT);
    }
    if (field.isObject() && rule.allowsObjectAtRoot()) {
      Node analyzed = analyzeObject(field, rule, true);
      if (!analyzed.hasParts()) {
        return Result.ABSENT;
      }
      return new Result(Optional.of(render(analyzed)), analyzed.hasEmptyPart());
    }
    if (field.isArray() && rule.allowsArrayAtRoot()) {
      Node analyzed = analyzeArray(field, rule);
      if (!analyzed.hasParts()) {
        return Result.ABSENT;
      }
      return new Result(Optional.of(render(analyzed)), analyzed.hasEmptyPart());
    }
    return Result.ABSENT;
  }

  private static Node analyzeObject(JsonNode object, FieldRule rule, boolean atRoot) {
    List<Entry> entries = new ArrayList<>();
    boolean hasParts = false;
    boolean hasEmptyPart = false;
    for (Map.Entry<String, JsonNode> property : object.properties()) {
      String key = property.getKey();
      JsonNode value = property.getValue();
      Node child =
          atRoot ? analyzeTopLevelProperty(key, value, rule) : analyzeNestedValue(value, rule);
      if (child.hasParts()) {
        hasParts = true;
      }
      if (child.hasEmptyPart()) {
        hasEmptyPart = true;
      }
      entries.add(new Entry(key, child));
    }
    if (!hasParts) {
      return new Constant(object);
    }
    return new ObjectTemplate(entries, hasEmptyPart);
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
    boolean hasParts = false;
    boolean hasEmptyPart = false;
    for (JsonNode element : array) {
      Node child = analyzeNestedValue(element, rule);
      if (child.hasParts()) {
        hasParts = true;
      }
      if (child.hasEmptyPart()) {
        hasEmptyPart = true;
      }
      elements.add(child);
    }
    if (!hasParts) {
      return new Constant(array);
    }
    return new ArrayTemplate(elements, hasEmptyPart);
  }

  private static String render(Node node) {
    StringBuilder out = new StringBuilder();
    append(node, out);
    return out.toString();
  }

  private static void append(Node node, StringBuilder out) {
    switch (node) {
      case Constant constant -> out.append(compactJson(constant.value()));
      case Part part -> appendPart(part.expression(), out);
      case ObjectTemplate object -> {
        if (object.entries().isEmpty()) {
          out.append("{}");
          return;
        }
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
        if (array.elements().isEmpty()) {
          out.append("[]");
          return;
        }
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

  private record ObjectTemplate(List<Entry> entries, boolean hasEmptyPart) implements Node {
    @Override
    public boolean hasParts() {
      return true;
    }
  }

  private record ArrayTemplate(List<Node> elements, boolean hasEmptyPart) implements Node {
    @Override
    public boolean hasParts() {
      return true;
    }
  }
}
