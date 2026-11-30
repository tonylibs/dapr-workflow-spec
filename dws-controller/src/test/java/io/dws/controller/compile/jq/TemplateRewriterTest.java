package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class TemplateRewriterTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void givenObjectArrayAndMixedConstants_whenRewriting_thenProducesCombinedJqExpression()
      throws Exception {
    JsonNode field = JSON.readTree("{\"items\": [\"${ .a }\", 2, null], \"meta\": {\"ok\": true}}");

    TemplateRewriter.Result result = TemplateRewriter.rewrite(field, FieldRule.TEMPLATE);

    assertThat(result.hasEmptyExpression()).isFalse();
    assertThat(result.expression())
        .contains("{ \"items\": [ ([ .a ] | .[0]), 2, null ], \"meta\": {\"ok\":true} }");
  }

  @Test
  void givenPartFreeSubtree_whenRewriting_thenSerializesAsCompactJsonInDocumentOrder()
      throws Exception {
    JsonNode field =
        JSON.readTree("{\"z\": \"${ .z }\", \"nested\": {\"b\": 2, \"a\": [1, true, null]}}");

    TemplateRewriter.Result result = TemplateRewriter.rewrite(field, FieldRule.TEMPLATE);

    assertThat(result.expression())
        .contains("{ \"z\": ([ .z ] | .[0]), \"nested\": {\"b\":2,\"a\":[1,true,null]} }");
  }

  @Test
  void givenSingleRootPart_whenRewriting_thenEmitsBareExpressionWithoutWrapper() throws Exception {
    JsonNode wrapped = JSON.readTree("\"${ .result }\"");
    assertThat(TemplateRewriter.rewrite(wrapped, FieldRule.DATA_FLOW).expression())
        .contains(".result");
    assertThat(TemplateRewriter.rewrite(wrapped, FieldRule.TEMPLATE).expression())
        .contains(".result");

    JsonNode bare = JSON.readTree("\".order\"");
    assertThat(TemplateRewriter.rewrite(bare, FieldRule.DATA_FLOW).expression()).contains(".order");
    assertThat(TemplateRewriter.rewrite(bare, FieldRule.WHOLE).expression()).contains(".order");
  }

  @Test
  void givenDefAsEmptyAndMultiResultParts_whenRewriting_thenWrapsEachPartSafely() throws Exception {
    JsonNode field =
        JSON.readTree(
            "{\"a\": \"${ def inc: . + 1; .n | inc }\", \"b\": \"${ .n as $x | $x * $x }\","
                + " \"c\": \"${ empty }\", \"d\": \"${ 1, 2, 3 }\"}");

    TemplateRewriter.Result result = TemplateRewriter.rewrite(field, FieldRule.TEMPLATE);

    assertThat(result.expression())
        .contains(
            "{ \"a\": ([ def inc: . + 1; .n | inc ] | .[0]),"
                + " \"b\": ([ .n as $x | $x * $x ] | .[0]),"
                + " \"c\": ([ empty ] | .[0]),"
                + " \"d\": ([ 1, 2, 3 ] | .[0]) }");
  }

  @Test
  void givenObjectKeysWithSpecialChars_whenRewriting_thenEscapesKeysIncludingInterpolationSequence()
      throws Exception {
    JsonNode field = JSON.readTree("{\"a\\\"b\": \"${ .x }\", \"literal\\\\(.y)\": \"${ .z }\"}");

    TemplateRewriter.Result result = TemplateRewriter.rewrite(field, FieldRule.TEMPLATE);

    assertThat(result.expression())
        .contains("{ \"a\\\"b\": ([ .x ] | .[0]), \"literal\\\\(.y)\": ([ .z ] | .[0]) }");
  }

  @Test
  void givenPartEndingInComment_whenRewriting_thenInsertsNewlineBeforeWrapperClose()
      throws Exception {
    JsonNode field = JSON.readTree("{\"a\": \"${ .a # the id }\"}");

    TemplateRewriter.Result result = TemplateRewriter.rewrite(field, FieldRule.TEMPLATE);

    assertThat(result.expression()).contains("{ \"a\": ([ .a # the id\n ] | .[0]) }");
  }

  @Test
  void givenConstantOnlyField_whenRewriting_thenProducesNoExpression() throws Exception {
    assertThat(
            TemplateRewriter.rewrite(
                    JSON.readTree("{\"source\": \"api\", \"n\": 1}"), FieldRule.DATA_FLOW)
                .expression())
        .isEmpty();
    assertThat(
            TemplateRewriter.rewrite(JSON.readTree("{\"a\": 1}"), FieldRule.TOP_LEVEL).expression())
        .isEmpty();
    assertThat(TemplateRewriter.rewrite(JSON.readTree("{}"), FieldRule.TEMPLATE).expression())
        .isEmpty();
    assertThat(TemplateRewriter.rewrite(JSON.readTree("[]"), FieldRule.TEMPLATE).expression())
        .isEmpty();
  }

  @Test
  void givenEmptyExpressionPart_whenRewriting_thenFlagsEmptyExpression() throws Exception {
    TemplateRewriter.Result wholeEmpty =
        TemplateRewriter.rewrite(JSON.readTree("\"${}\""), FieldRule.WHOLE);
    assertThat(wholeEmpty.hasEmptyExpression()).isTrue();

    TemplateRewriter.Result nestedEmpty =
        TemplateRewriter.rewrite(JSON.readTree("{\"a\": \"${   }\"}"), FieldRule.TEMPLATE);
    assertThat(nestedEmpty.hasEmptyExpression()).isTrue();
  }
}
