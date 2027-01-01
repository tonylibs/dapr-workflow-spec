package io.dws.controller.k8s;

import static io.dws.controller.k8s.ExpressionFunctionFixtures.function;
import static io.dws.controller.k8s.ExpressionFunctionFixtures.plan;
import static io.dws.controller.k8s.ExpressionFunctionFixtures.site;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dws.controller.config.DwsConfig;
import io.dws.controller.model.ExpressionFunction;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Deploying expression functions when no app API token Secret is configured. */
@EnableKubernetesMockClient(crud = true)
class ExpressionFunctionDeployerTest {

  private static final String NAMESPACE = "default";

  KubernetesClient client;

  private final FakeDeployClock clock = new FakeDeployClock();
  private final ExpressionFunction plain =
      function(site("checkStock", "if", "checkstock-jq-if"), "check-stock");
  private final ExpressionFunction secret =
      function(
          site(
              "fulfill", "from", "fulfill-jq-from", "$secrets.region", List.of(), Set.of("region")),
          "fulfill");

  private ExpressionFunctionDeployer withoutToken() {
    DwsConfig config = ExpressionFunctionFixtures.config(Optional.empty());
    return new ExpressionFunctionDeployer(
        client, new ExpressionFunctionSynthesizer(config), clock, config);
  }

  private List<GenericKubernetesResource> list(ResourceDefinitionContext context) {
    return client.genericKubernetesResources(context).inNamespace(NAMESPACE).list().getItems();
  }

  private void reportReady(GenericKubernetesResource service) {
    service.getMetadata().setGeneration(1L);
    service.setAdditionalProperty(
        "status",
        Map.of(
            "observedGeneration",
            1L,
            "conditions",
            List.of(Map.of("type", "Ready", "status", "True"))));
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .resource(service)
        .update();
  }

  @Test
  @DisplayName("a site that reads secrets is refused before anything is applied")
  void refusesSecretReadersWithoutAToken() {
    assertThatThrownBy(() -> withoutToken().deploy(plan(plain, secret)))
        .isInstanceOfSatisfying(
            ExpressionFunctionNotReadyException.class,
            failure -> assertThat(failure.isTimedOut()).isFalse())
        .hasMessage(
            "Expression functions that read $secrets need an app API token; set"
                + " DWS_JQ_APP_TOKEN_SECRET to the name of a Secret that holds it: expression site"
                + " 'fulfill.jq.from' (owner 'fulfill', site 'from')");

    assertThat(list(ResourceContexts.KNATIVE_SERVICE)).isEmpty();
    assertThat(list(ResourceContexts.DAPR_CONFIGURATION)).isEmpty();
    assertThat(list(ResourceContexts.DAPR_COMPONENT)).isEmpty();
  }

  @Test
  @DisplayName("sites that read no secret are deployed without a token")
  void deploysPlainSitesWithoutAToken() {
    clock.onSleep(() -> list(ResourceContexts.KNATIVE_SERVICE).forEach(this::reportReady));

    withoutToken().deploy(plan(plain));

    assertThat(list(ResourceContexts.KNATIVE_SERVICE))
        .extracting(service -> service.getMetadata().getName())
        .containsExactly("checkstock-jq-if");
  }
}
