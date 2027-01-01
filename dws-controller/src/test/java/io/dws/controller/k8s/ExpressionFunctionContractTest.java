package io.dws.controller.k8s;

import static io.dws.controller.k8s.ExpressionFunctionFixtures.function;
import static io.dws.controller.k8s.ExpressionFunctionFixtures.plan;
import static io.dws.controller.k8s.ExpressionFunctionFixtures.site;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Cross-package contract guard with {@code dws-jq} (root RULES.md): the controller stamps the env
 * that {@code dws-jq} reads, pinned by the sibling's {@code testdata/contract/} fixtures. A drifted
 * name is not a compile error; the function fails to start or silently ignores the knob.
 */
class ExpressionFunctionContractTest {

  private static final Path FIXTURES = Path.of("..", "dws-jq", "testdata", "contract");
  private static final Path CHART_DEPLOYMENT =
      Path.of("..", "charts", "dws", "templates", "controller", "deployment.yaml");
  private static final ObjectMapper JSON = new ObjectMapper();

  private final ExpressionFunctionSynthesizer synthesizer =
      new ExpressionFunctionSynthesizer(ExpressionFunctionFixtures.config());

  private static Map<String, String> fixture(Path file) {
    try {
      return JSON.readValue(Files.readString(file), new TypeReference<>() {});
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  /** The site a fixture describes; {@code env-minimal} names no site, so one is made up. */
  private Map<String, String> render(Map<String, String> fixture) throws IOException {
    List<String> variables =
        JSON.readValue(
            fixture.getOrDefault("JQ_VARIABLES", "[]"), new TypeReference<List<String>>() {});
    String[] id = fixture.getOrDefault("JQ_SITE", "unnamed.jq.if").split("\\.jq\\.");
    Set<String> secrets = fixture.containsKey("JQ_SECRET_STORE") ? Set.of("api-token") : Set.of();
    return ExpressionFunctionFixtures.env(
        synthesizer
            .services(
                plan(
                    function(
                        site(
                            id[0],
                            id[1],
                            "a-site",
                            fixture.get("JQ_EXPRESSION"),
                            variables,
                            secrets),
                        "caller")),
                "default")
            .getFirst());
  }

  private static boolean contractName(String name) {
    return name.startsWith("JQ_") || name.startsWith("DWS_") || name.equals("APP_API_TOKEN");
  }

  @Test
  @DisplayName("the app token setting reads the variable the chart sets")
  void appTokenSettingReadsTheChartsVariable() throws IOException {
    assumeTrue(
        Files.isRegularFile(CHART_DEPLOYMENT),
        "charts/dws not alongside dws-controller; contract not checkable here");

    assertThat(Files.readString(CHART_DEPLOYMENT)).contains("- name: DWS_JQ_APP_TOKEN_SECRET");
    assertThat(Files.readString(Path.of("src", "main", "resources", "application.yaml")))
        .contains("app-token-secret: ${DWS_JQ_APP_TOKEN_SECRET:}");
  }

  @Test
  @DisplayName("rendered env names and values agree with dws-jq's contract fixtures")
  void renderedEnvMatchesTheFixtures() throws IOException {
    assumeTrue(
        Files.isDirectory(FIXTURES),
        "dws-jq sources not alongside dws-controller; contract not checkable here");
    List<Map<String, String>> fixtures;
    try (var files = Files.list(FIXTURES)) {
      fixtures =
          files
              .filter(file -> file.getFileName().toString().startsWith("env-"))
              .map(ExpressionFunctionContractTest::fixture)
              .toList();
    }
    Set<String> fixtureNames =
        fixtures.stream()
            .flatMap(f -> f.keySet().stream())
            .filter(ExpressionFunctionContractTest::contractName)
            .collect(Collectors.toSet());
    Set<String> renderedNames = new HashSet<>();

    for (Map<String, String> fixture : fixtures) {
      Map<String, String> rendered = render(fixture);
      renderedNames.addAll(rendered.keySet());

      assertThat(rendered).containsEntry("JQ_EXPRESSION", fixture.get("JQ_EXPRESSION"));
      assertThat(rendered.get("JQ_VARIABLES")).isEqualTo(fixture.get("JQ_VARIABLES"));
      if (fixture.containsKey("JQ_SITE")) {
        assertThat(rendered).containsEntry("JQ_SITE", fixture.get("JQ_SITE"));
      }
      assertThat(rendered)
          .containsEntry(
              "APP_API_TOKEN",
              "secretKeyRef:" + ExpressionFunctionFixtures.APP_TOKEN_SECRET + "/token");
      assertThat(rendered.get("JQ_TIMEOUT")).matches("\\d+(ms|s|m)");
      assertThat(rendered).doesNotContainKeys("PORT", "DAPR_HTTP_PORT", "DAPR_API_TOKEN");
    }

    assertThat(fixtures).isNotEmpty();
    assertThat(renderedNames).containsExactlyInAnyOrderElementsOf(fixtureNames);
  }
}
