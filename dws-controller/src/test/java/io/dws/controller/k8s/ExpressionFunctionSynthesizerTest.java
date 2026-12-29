package io.dws.controller.k8s;

import static io.dws.controller.k8s.ExpressionFunctionFixtures.function;
import static io.dws.controller.k8s.ExpressionFunctionFixtures.plan;
import static io.dws.controller.k8s.ExpressionFunctionFixtures.site;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.ExpressionCaller;
import io.dws.controller.model.ExpressionFunction;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Golden renderings of a version's expression-function resources. Regenerate after an intended
 * change with {@code -Dtest=ExpressionFunctionSynthesizerTest -Ddws.writeJqFunctionGoldens=true};
 * run it alone, because Quarkus tests reject unknown {@code dws.*} system properties.
 */
class ExpressionFunctionSynthesizerTest {

  private static final Path FIXTURES = Path.of("src", "test", "resources", "jq-functions");
  private static final boolean WRITE_GOLDENS = Boolean.getBoolean("dws.writeJqFunctionGoldens");
  private static final ObjectMapper JSON = new ObjectMapper();

  private final ExpressionFunctionSynthesizer synthesizer =
      new ExpressionFunctionSynthesizer(ExpressionFunctionFixtures.config());

  private static DeploymentPlan scenario(String name) {
    ExpressionFunction plain =
        function(site("checkStock", "if", "checkstock-jq-if"), "check-stock");
    ExpressionFunction variables =
        function(
            site(
                "processItems",
                "while",
                "processitems-jq-while",
                "$item < 3",
                List.of("context", "item", "index"),
                Set.of()),
            "process-items");
    ExpressionFunction secrets =
        function(
            site(
                "fulfillOrder",
                "from",
                "fulfillorder-jq-from",
                "$secrets[\"api-token\"] + $secrets.region",
                List.of(),
                Set.of("region", "api-token")),
            "fulfill-order");
    return switch (name) {
      case "plain" -> plan(plain);
      case "variables" -> plan(variables);
      case "secret-reading" -> plan(secrets);
      case "several-sites" -> plan(plain, variables, secrets);
      case "callers" ->
          plan(
              new ExpressionFunction(
                  site("order-flow.on.0", "data", "order-flow-on-0-jq-data"),
                  new ExpressionCaller("dws-schedule-time", "dws-system")),
              function(site("guard.catch", "when", "guard-catch-jq-when"), "guard"));
      default -> throw new IllegalArgumentException(name);
    };
  }

  private List<GenericKubernetesResource> render(DeploymentPlan plan) {
    List<GenericKubernetesResource> resources =
        new ArrayList<>(synthesizer.configurations(plan, "flows"));
    synthesizer.secretStore(plan, "flows").ifPresent(resources::add);
    resources.addAll(synthesizer.services(plan, "flows"));
    return resources;
  }

  @ParameterizedTest
  @ValueSource(strings = {"plain", "variables", "secret-reading", "several-sites", "callers"})
  @DisplayName("rendered resources match the golden file")
  void matchesGolden(String name) throws IOException {
    JsonNode actual = Serialization.jsonMapper().valueToTree(render(scenario(name)));
    Path golden = FIXTURES.resolve(name + ".json");
    if (WRITE_GOLDENS) {
      Files.createDirectories(FIXTURES);
      DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
      String text =
          JSON.writer(
                  new DefaultPrettyPrinter()
                      .withObjectIndenter(indenter)
                      .withArrayIndenter(indenter))
              .writeValueAsString(actual);
      Files.writeString(golden, text + "\n", StandardCharsets.UTF_8);
    }

    assertThat(actual).isEqualTo(JSON.readTree(Files.readString(golden, StandardCharsets.UTF_8)));
  }

  @Test
  @DisplayName("a plain site has neither JQ_VARIABLES nor JQ_SECRET_STORE, and no injected names")
  void plainSiteEnv() {
    Map<String, String> env =
        ExpressionFunctionFixtures.env(synthesizer.services(scenario("plain"), "flows").getFirst());

    assertThat(env)
        .containsOnlyKeys(
            "JQ_EXPRESSION", "JQ_TIMEOUT", "JQ_SITE", "DWS_LOG_FORMAT", "APP_API_TOKEN")
        .containsEntry("JQ_TIMEOUT", "5s");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  "})
  @DisplayName("without an app token Secret neither the annotation nor the variable is rendered")
  void noAppTokenConfigured(String configured) {
    ExpressionFunctionSynthesizer withoutToken =
        new ExpressionFunctionSynthesizer(
            ExpressionFunctionFixtures.config(Optional.of(configured)));

    GenericKubernetesResource service =
        withoutToken.services(scenario("plain"), "flows").getFirst();

    assertThat(ExpressionFunctionFixtures.env(service)).doesNotContainKey("APP_API_TOKEN");
    assertThat(
            Serialization.jsonMapper()
                .<JsonNode>valueToTree(service)
                .at("/spec/template/metadata/annotations")
                .has("dapr.io/app-token-secret"))
        .isFalse();
  }

  @Test
  @DisplayName("the Service is cluster-local, the label on its own metadata only")
  void serviceIsClusterLocal() {
    JsonNode service =
        Serialization.jsonMapper()
            .valueToTree(synthesizer.services(scenario("plain"), "flows").getFirst());

    assertThat(service.at("/metadata/labels/networking.knative.dev~1visibility").asText())
        .isEqualTo("cluster-local");
    assertThat(
            service.at("/spec/template/metadata/labels").has("networking.knative.dev/visibility"))
        .isFalse();
  }

  @Test
  @DisplayName("the interim min-scale floor is 1 for any site")
  void minScaleIsOne() {
    assertThat(ExpressionFunctionSynthesizer.minScale(site("a", "if", "a-jq-if"))).isOne();
  }

  @Test
  @DisplayName("no secret store is rendered when no site reads a secret")
  void noSecretStoreWithoutSecretReaders() {
    assertThat(synthesizer.secretStore(scenario("variables"), "flows")).isEmpty();
  }

  @Test
  @DisplayName("text the kubelet would expand in an env value is escaped")
  void escapesKubernetesExpansionSyntax() {
    DeploymentPlan plan =
        plan(
            function(
                site("a", "if", "a-jq-if", "\"$(HOME) $$ $x\"", List.of(), Set.of()), "caller"));

    assertThat(ExpressionFunctionFixtures.env(synthesizer.services(plan, "flows").getFirst()))
        .containsEntry("JQ_EXPRESSION", "\"$$(HOME) $$$ $x\"");
  }
}
