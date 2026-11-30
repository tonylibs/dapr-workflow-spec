package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dws.controller.compile.Names;
import io.dws.controller.compile.SpecParser;
import io.serverlessworkflow.api.WorkflowFormat;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExpressionSiteFinderGoldenTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final DefaultPrettyPrinter PRETTY_LF =
      new DefaultPrettyPrinter()
          .withArrayIndenter(new DefaultIndenter("  ", "\n"))
          .withObjectIndenter(new DefaultIndenter("  ", "\n"));
  private static final Path FIXTURES = Path.of("src", "test", "resources", "jq-sites");
  private static final boolean WRITE_GOLDENS = Boolean.getBoolean("dws.writeJqSiteGoldens");

  @ParameterizedTest
  @ValueSource(
      strings = {
        "all-sites",
        "templates",
        "set-vs-template",
        "constant-only",
        "secrets",
        "scopes",
        "task-if-ignored",
        "adr-identity-examples"
      })
  void givenGoldenDefinition_whenFindingSites_thenMatchesExpectedSitesJson(String fixtureName)
      throws Exception {
    Path dir = FIXTURES.resolve(fixtureName);
    String yaml = Files.readString(dir.resolve("definition.yaml"));
    JsonNode rawSpec = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);
    String workflow = Names.kebab(rawSpec.path("document").path("name").asText());

    List<ExpressionSite> actual =
        ExpressionSiteFinder.find(rawSpec, workflow, ClaimedAppIds.empty());

    Path goldenPath = dir.resolve("sites.json");
    if (WRITE_GOLDENS) {
      String rendered = JSON.writer(PRETTY_LF).writeValueAsString(actual) + "\n";
      Files.writeString(goldenPath, rendered);
    }

    List<ExpressionSite> expected =
        JSON.readValue(Files.readString(goldenPath), new TypeReference<>() {});
    assertThat(actual).isEqualTo(expected);
  }

  @Test
  void givenWorkflowWithNestedTasks_whenFindingSites_thenListsSitesInDepthFirstSourceOrder() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: order-demo
          version: '1.0.0'
        input:
          from: '${ .in }'
        do:
          - a:
              set:
                x: .x
          - b:
              for:
                in: '${ .items }'
              while: '${ $index < 3 }'
              do:
                - nested:
                    set:
                      y: '$item'
        """;
    JsonNode rawSpec = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    List<ExpressionSite> sites =
        ExpressionSiteFinder.find(rawSpec, "order-demo", ClaimedAppIds.empty());

    assertThat(sites)
        .extracting(ExpressionSite::id)
        .containsExactly(
            "order-demo.jq.input.from", "a.jq.set", "b.jq.in", "b.jq.while", "nested.jq.set");
  }

  @Test
  void givenTwoPlaceholdersInOneString_whenFindingSites_thenEmitsSingleV1PartWithoutSyntaxError() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: quirk
          version: '1.0.0'
        do:
          - step:
              export:
                as:
                  msg: '${ .a } and ${ .b }'
        """;
    JsonNode rawSpec = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    List<ExpressionSite> sites = ExpressionSiteFinder.find(rawSpec, "quirk", ClaimedAppIds.empty());

    assertThat(sites)
        .singleElement()
        .satisfies(
            site -> {
              assertThat(site.site()).isEqualTo("export.as");
              assertThat(site.expression()).isEqualTo("{ \"msg\": ([ .a } and ${ .b ] | .[0]) }");
            });
  }

  @Test
  void givenMultiLineRaiseDetail_whenFindingSites_thenKeepsDetailAsJsonStringConstant() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: raise-multiline
          version: '1.0.0'
        do:
          - fail:
              raise:
                error:
                  type: 'https://example.com/err'
                  status: 400
                  title: '${ .reason }'
                  detail: |
                    ${ .line1
                    + .line2 }
        """;
    JsonNode rawSpec = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    List<ExpressionSite> sites =
        ExpressionSiteFinder.find(rawSpec, "raise-multiline", ClaimedAppIds.empty());

    assertThat(sites)
        .singleElement()
        .satisfies(
            site -> {
              assertThat(site.site()).isEqualTo("raise");
              assertThat(site.expression())
                  .isEqualTo(
                      "{ \"type\": \"https://example.com/err\", \"status\": 400,"
                          + " \"title\": ([ .reason ] | .[0]),"
                          + " \"detail\": \"${ .line1\\n+ .line2 }\\n\" }");
            });
  }

  @Test
  void givenScheduleOnNestedUntilStrategy_whenFindingSites_thenUsesWorkflowUntilOwners() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: trig-until
          version: '1.0.0'
        schedule:
          on:
            any:
              - with:
                  type: com.example.tick
                  data: '${ .tick }'
            until:
              one:
                with:
                  type: com.example.stop
                  data: '${ .stop }'
                correlate:
                  cid:
                    from: '${ .cid }'
        do:
          - noop:
              set:
                ok: true
        """;
    JsonNode rawSpec = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    List<ExpressionSite> sites =
        ExpressionSiteFinder.find(rawSpec, "trig-until", ClaimedAppIds.empty());

    assertThat(sites)
        .extracting(ExpressionSite::id, ExpressionSite::appId, ExpressionSite::variables)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                "trig-until.on.0.jq.data", "trig-until-on-0-jq-data", List.of()),
            org.assertj.core.groups.Tuple.tuple(
                "trig-until.until.0.jq.data", "trig-until-until-0-jq-data", List.of()),
            org.assertj.core.groups.Tuple.tuple(
                "trig-until.until.0.jq.correlate.cid.from",
                "trig-until-until-0-jq-correlate-cid-from",
                List.of()));
  }

  @Test
  void givenUntilNestedInsideUntil_whenFindingSites_thenEachLevelGetsItsOwnOwner() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: deep-until
          version: '1.0.0'
        do:
          - wait:
              listen:
                to:
                  any:
                    - with:
                        type: com.example.tick
                        data: '${ .tick }'
                  until:
                    any:
                      - with:
                          type: com.example.pause
                          data: '${ .pause }'
                    until:
                      one:
                        with:
                          type: com.example.stop
                          data: '${ .stop }'
        """;
    JsonNode rawSpec = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    List<ExpressionSite> sites =
        ExpressionSiteFinder.find(rawSpec, "deep-until", ClaimedAppIds.empty());

    assertThat(sites)
        .extracting(ExpressionSite::id)
        .containsExactly("wait.to.0.jq.data", "wait.until.0.jq.data", "wait.until.until.0.jq.data");
  }

  @Test
  void givenTemplatePartEndingInComment_whenFindingSites_thenPreservesNewlineBeforeWrapperClose() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: comment-demo
          version: '1.0.0'
        do:
          - step:
              output:
                as:
                  a: '${ .a # the id }'
        """;
    JsonNode rawSpec = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    List<ExpressionSite> sites =
        ExpressionSiteFinder.find(rawSpec, "comment-demo", ClaimedAppIds.empty());

    assertThat(sites)
        .singleElement()
        .extracting(ExpressionSite::expression)
        .isEqualTo("{ \"a\": ([ .a # the id\n ] | .[0]) }");
  }
}
