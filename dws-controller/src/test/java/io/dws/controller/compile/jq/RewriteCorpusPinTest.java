package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.serverlessworkflow.api.WorkflowFormat;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Pins the controller's template rewrite output to the shared expression conformance corpus ({@code
 * ../conformance/expressions/cases/templates/rewrite-*.yaml}), following the {@code
 * SchedulerContractTest} pattern (design §D9).
 */
class RewriteCorpusPinTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Path FIXTURES = Path.of("src", "test", "resources", "jq-sites", "rewrite");
  private static final Path CORPUS_CASES = Path.of("..", "conformance", "expressions", "cases");

  @Test
  void
      givenRewriteCorpusCases_whenRunningFinderOnControllerFixtures_thenEveryCaseMatchesExpression()
          throws IOException {
    Set<String> corpusCases;
    try (Stream<Path> stream = Files.list(CORPUS_CASES.resolve("templates"))) {
      corpusCases =
          stream
              .map(p -> p.getFileName().toString())
              .filter(name -> name.startsWith("rewrite-") && name.endsWith(".yaml"))
              .map(name -> "templates/" + name.substring(0, name.length() - ".yaml".length()))
              .collect(Collectors.toSet());
    }

    List<Path> fixtures;
    try (Stream<Path> stream = Files.list(FIXTURES)) {
      fixtures = stream.filter(p -> p.toString().endsWith(".json")).sorted().toList();
    }
    assertThat(fixtures).isNotEmpty();

    Set<String> pinnedCases =
        fixtures.stream()
            .map(
                fixturePath -> {
                  try {
                    return verifyFixture(fixturePath);
                  } catch (IOException e) {
                    throw new RuntimeException("Failed to verify " + fixturePath, e);
                  }
                })
            .collect(Collectors.toSet());

    assertThat(pinnedCases).containsExactlyInAnyOrderElementsOf(corpusCases);
  }

  private static String verifyFixture(Path fixturePath) throws IOException {
    JsonNode fixture = JSON.readTree(Files.readString(fixturePath));
    String caseName = fixture.path("case").asText();
    FieldRule rule = FieldRule.fromWireName(fixture.path("rule").asText());
    JsonNode field = fixture.get("field");

    Path corpusFile = CORPUS_CASES.resolve(caseName + ".yaml");
    assertThat(corpusFile).as("corpus case for %s", caseName).exists();
    JsonNode corpusCase = WorkflowFormat.YAML.mapper().readTree(Files.readString(corpusFile));
    String expectedExpression = corpusCase.path("expression").asText();

    // Pin through ExpressionSiteFinder end to end so walker + rule + rewriter all stay aligned.
    JsonNode syntheticDefinition = wrapAsDefinition(rule, field);
    List<ExpressionSite> sites =
        ExpressionSiteFinder.find(syntheticDefinition, "pin", ClaimedAppIds.empty());

    assertThat(sites)
        .as("single site for %s", caseName)
        .singleElement()
        .extracting(ExpressionSite::expression)
        .isEqualTo(expectedExpression);

    return caseName;
  }

  private static ObjectNode wrapAsDefinition(FieldRule rule, JsonNode field) {
    ObjectNode root = JSON.createObjectNode();
    ArrayNode tasks = root.putArray("do");
    ObjectNode taskWrapper = tasks.addObject();
    ObjectNode taskBody = taskWrapper.putObject("step");
    switch (rule) {
      case TOP_LEVEL -> taskBody.set("set", field);
      case DATA_FLOW -> taskBody.putObject("output").set("as", field);
      case TEMPLATE -> taskBody.putObject("emit").putObject("event").set("with", field);
      case BALANCED -> {
        taskBody.put("call", "a2a");
        taskBody.putObject("with").set("parameters", field);
      }
      case RAISE -> taskBody.putObject("raise").set("error", field);
      case WHOLE -> taskBody.putObject("for").set("in", field);
    }
    return root;
  }
}
