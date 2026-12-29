package io.dws.controller.k8s;

import io.dws.controller.compile.jq.ExpressionSite;
import io.dws.controller.config.DwsConfig;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.ExpressionCaller;
import io.dws.controller.model.ExpressionFunction;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.experimental.UtilityClass;
import org.mockito.Mockito;

/** Shared builders for the expression-function tests. */
@UtilityClass
class ExpressionFunctionFixtures {

  static ExpressionSite site(String owner, String name, String appId) {
    return site(owner, name, appId, ".x", List.of(), Set.of());
  }

  static ExpressionSite site(
      String owner,
      String name,
      String appId,
      String expression,
      List<String> variables,
      Set<String> secrets) {
    return new ExpressionSite(
        owner, name, owner + ".jq." + name, appId, expression, variables, secrets);
  }

  static ExpressionFunction function(ExpressionSite site, String callerAppId) {
    return new ExpressionFunction(site, new ExpressionCaller(callerAppId, null));
  }

  static DeploymentPlan plan(ExpressionFunction... functions) {
    return new DeploymentPlan(
            "order",
            "vabc1234",
            "order@vabc1234",
            "dws-def-order-vabc1234",
            "spec: text",
            List.of(),
            List.of(),
            null)
        .withExpressionFunctions(List.of(functions));
  }

  static final String APP_TOKEN_SECRET = "dws-jq-app-api-token";

  static DwsConfig config() {
    return config(Optional.of(APP_TOKEN_SECRET));
  }

  static DwsConfig config(Optional<String> appTokenSecret) {
    DwsConfig config = Mockito.mock(DwsConfig.class);
    DwsConfig.Images images = Mockito.mock(DwsConfig.Images.class);
    DwsConfig.Jq jq = Mockito.mock(DwsConfig.Jq.class);
    DwsConfig.Log log = Mockito.mock(DwsConfig.Log.class);
    Mockito.when(config.images()).thenReturn(images);
    Mockito.when(config.jq()).thenReturn(jq);
    Mockito.when(config.log()).thenReturn(log);
    Mockito.when(images.jq()).thenReturn("ghcr.io/tonylibs/dws-jq:test");
    Mockito.when(jq.serviceAccount()).thenReturn("dws-jq");
    Mockito.when(jq.readyTimeout()).thenReturn(Duration.ofSeconds(90));
    Mockito.when(jq.appTokenSecret()).thenReturn(appTokenSecret);
    Mockito.when(config.namespace()).thenReturn("default");
    Mockito.when(log.format()).thenReturn("text");
    return config;
  }

  /**
   * Env of a rendered function Service's only container, in order. A Secret reference reads {@code
   * secretKeyRef:<name>/<key>}.
   */
  static Map<String, String> env(
      io.fabric8.kubernetes.api.model.GenericKubernetesResource service) {
    com.fasterxml.jackson.databind.JsonNode json =
        io.fabric8.kubernetes.client.utils.Serialization.jsonMapper().valueToTree(service);
    Map<String, String> env = new java.util.LinkedHashMap<>();
    json.at("/spec/template/spec/containers/0/env")
        .forEach(var -> env.put(var.get("name").asText(), envValue(var)));
    return env;
  }

  private static String envValue(com.fasterxml.jackson.databind.JsonNode var) {
    com.fasterxml.jackson.databind.JsonNode ref = var.at("/valueFrom/secretKeyRef");
    return ref.isMissingNode()
        ? var.get("value").asText()
        : "secretKeyRef:" + ref.get("name").asText() + "/" + ref.get("key").asText();
  }
}
