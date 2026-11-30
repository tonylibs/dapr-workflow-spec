package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class FieldRuleTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void givenWholeRule_whenDetectingRootStrings_thenHandlesWrappedBareBlankAndEmptyWrapper()
      throws Exception {
    assertThat(FieldRule.WHOLE.detectRootString("${ .x }")).contains(".x");
    assertThat(FieldRule.WHOLE.detectRootString("  ${  .x + 1  }  ")).contains(".x + 1");
    assertThat(FieldRule.WHOLE.detectRootString(".x")).contains(".x");
    assertThat(FieldRule.WHOLE.detectRootString("  .x  ")).contains(".x");
    assertThat(FieldRule.WHOLE.detectRootString("")).isEmpty();
    assertThat(FieldRule.WHOLE.detectRootString("   \t\n  ")).isEmpty();
    // `${}` and `${   }` are present empty expressions (not absent), so the finder rejects them.
    assertThat(FieldRule.WHOLE.detectRootString("${}")).contains("");
    assertThat(FieldRule.WHOLE.detectRootString("  ${   }  ")).contains("");
  }

  @Test
  void givenDataFlowRule_whenDetectingStrings_thenDistinguishesRootFormFromNestedForm()
      throws Exception {
    // String form: bare or wrapped string is always an expression (whole rule)
    assertThat(FieldRule.DATA_FLOW.detectRootString(".order")).contains(".order");
    assertThat(FieldRule.DATA_FLOW.detectRootString("${ .order }")).contains(".order");
    assertThat(FieldRule.DATA_FLOW.detectRootString("${}")).contains("");
    // ...but a blank string is a present empty expression, not absent: v1's DataFlowPipeline
    // hands it to jq, which refuses it, so the task always fails today.
    assertThat(FieldRule.DATA_FLOW.detectRootString("")).contains("");
    assertThat(FieldRule.DATA_FLOW.detectRootString("   ")).contains("");

    // Object/array form: delegates leaf detection to template rule (only wrapped leaves)
    assertThat(FieldRule.DATA_FLOW.detectNestedString("${ .id }")).contains(".id");
    assertThat(FieldRule.DATA_FLOW.detectNestedString("literal")).isEmpty();
    assertThat(FieldRule.DATA_FLOW.detectNestedString("cost ${ .x }")).isEmpty();
  }

  @Test
  void givenTemplateRule_whenDetectingNestedStrings_thenMatchesV1WrapperWithoutBraceBalancing() {
    assertThat(FieldRule.TEMPLATE.detectNestedString("${ .a }")).contains(".a");
    assertThat(FieldRule.TEMPLATE.detectNestedString("  ${ .a }  ")).contains(".a");
    assertThat(FieldRule.TEMPLATE.detectNestedString("${}")).contains("");
    assertThat(FieldRule.TEMPLATE.detectNestedString("plain")).isEmpty();
    assertThat(FieldRule.TEMPLATE.detectNestedString("prefix ${ .a }")).isEmpty();
    assertThat(FieldRule.TEMPLATE.detectNestedString("${ .a } suffix")).isEmpty();
    assertThat(FieldRule.TEMPLATE.detectNestedString("${ .a")).isEmpty();
    // v1 quirk preserved: no interpolation or brace balancing
    assertThat(FieldRule.TEMPLATE.detectNestedString("${ .a } and ${ .b }"))
        .contains(".a } and ${ .b");
  }

  @Test
  void givenTemplateRuleObject_whenRewriting_thenSkipsKeysAndRewritesNestedLeaves()
      throws Exception {
    JsonNode field =
        JSON.readTree("{\"${ .key }\": \"literal\", \"nested\": [\"${ .v }\", \"plain\"]}");
    TemplateRewriter.Result result = TemplateRewriter.rewrite(field, FieldRule.TEMPLATE);

    assertThat(result.expression())
        .contains("{ \"${ .key }\": \"literal\", \"nested\": [ ([ .v ] | .[0]), \"plain\" ] }");
  }

  @Test
  void givenTopLevelRule_whenRewritingObject_thenEvaluatesOnlyTopLevelStrings() throws Exception {
    assertThat(FieldRule.TOP_LEVEL.detectRootString("${ .x }")).contains(".x");
    assertThat(FieldRule.TOP_LEVEL.detectRootString(".y")).contains(".y");
    assertThat(FieldRule.TOP_LEVEL.detectRootString("   ")).isEmpty();

    assertThat(FieldRule.TOP_LEVEL.detectTopLevelProperty("a", "${ .x }")).contains(".x");
    assertThat(FieldRule.TOP_LEVEL.detectTopLevelProperty("b", ".y")).contains(".y");
    assertThat(FieldRule.TOP_LEVEL.detectTopLevelProperty("c", "${}")).contains("");

    JsonNode field =
        JSON.readTree("{\"a\": \"${ .x }\", \"b\": \".y\", \"c\": {\"d\": \"${ .z }\"}, \"e\": 1}");
    TemplateRewriter.Result result = TemplateRewriter.rewrite(field, FieldRule.TOP_LEVEL);
    assertThat(result.expression())
        .contains(
            "{ \"a\": ([ .x ] | .[0]), \"b\": ([ .y ] | .[0]), \"c\": {\"d\":\"${ .z }\"}, \"e\": 1 }");
  }

  @Test
  void givenBalancedRule_whenDetectingStrings_thenReproducesA2aBraceBalancedWrapper() {
    assertThat(FieldRule.BALANCED.detectRootString(".payload")).contains(".payload");
    assertThat(FieldRule.BALANCED.detectRootString("${ .payload }")).contains(".payload");

    assertThat(FieldRule.BALANCED.detectNestedString("${ .q }")).contains(".q");
    assertThat(FieldRule.BALANCED.detectNestedString("${ {role: \"user\", text: .msg} }"))
        .contains("{role: \"user\", text: .msg}");
    assertThat(FieldRule.BALANCED.detectNestedString("${ {a: \"}\"} }")).contains("{a: \"}\"}");
    assertThat(FieldRule.BALANCED.detectNestedString("${ {a: \"\\\"}\\\"\"} }"))
        .contains("{a: \"\\\"}\\\"\"}");
    assertThat(FieldRule.BALANCED.detectNestedString("${}")).contains("");

    // Multi-placeholder literal closes early -> literal, not wrapped
    assertThat(FieldRule.BALANCED.detectNestedString("${a} ${b}")).isEmpty();
    // Untrimmed in dws-call-a2a -> leading/trailing whitespace is literal
    assertThat(FieldRule.BALANCED.detectNestedString(" ${ .q } ")).isEmpty();
    assertThat(FieldRule.BALANCED.detectNestedString("cost is ${.price} dollars")).isEmpty();
  }

  @Test
  void givenRaiseRule_whenRewritingErrorObject_thenAppliesNonDotallSdkRegexAndKeepsStatusConstant()
      throws Exception {
    assertThat(FieldRule.RAISE.detectTopLevelProperty("title", "${ .reason }")).contains(".reason");
    assertThat(FieldRule.RAISE.detectTopLevelProperty("type", "  ${ .type }  ")).contains(".type");
    assertThat(FieldRule.RAISE.detectTopLevelProperty("instance", "${ .id }")).contains(".id");
    assertThat(FieldRule.RAISE.detectTopLevelProperty("detail", "${ .msg }")).contains(".msg");

    // Multi-line string does not match ^\s*\$\{.+\}\s*$ without DOTALL -> literal
    assertThat(FieldRule.RAISE.detectTopLevelProperty("detail", "${ .a\n + .b }")).isEmpty();
    // Empty ${} does not match `.+` -> literal
    assertThat(FieldRule.RAISE.detectTopLevelProperty("detail", "${}")).isEmpty();
    // Whitespace inside ${   } matches `.+`, then unwraps to empty -> empty expression error
    assertThat(FieldRule.RAISE.detectTopLevelProperty("detail", "${   }")).contains("");
    // status is never evaluated as jq even if given as a string
    assertThat(FieldRule.RAISE.detectTopLevelProperty("status", "${ .code }")).isEmpty();

    JsonNode raiseError =
        JSON.readTree(
            "{\"type\":\"https://example.com/err\",\"status\":400,\"title\":\"${ .reason }\","
                + "\"detail\":\"${ .a\\n + .b }\"}");
    TemplateRewriter.Result result = TemplateRewriter.rewrite(raiseError, FieldRule.RAISE);
    assertThat(result.expression())
        .contains(
            "{ \"type\": \"https://example.com/err\", \"status\": 400,"
                + " \"title\": ([ .reason ] | .[0]), \"detail\": \"${ .a\\n + .b }\" }");
  }
}
