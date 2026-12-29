package io.dws.controller.k8s;

import imports.io.dapr.Configuration;
import imports.io.dapr.ConfigurationProps;
import imports.io.dapr.ConfigurationSpec;
import imports.io.dapr.ConfigurationSpecAccessControl;
import imports.io.dapr.ConfigurationSpecAccessControlPolicies;
import imports.io.dapr.ConfigurationSpecAccessControlPoliciesOperations;
import imports.io.dapr.ConfigurationSpecHttpPipeline;
import imports.io.dapr.ConfigurationSpecHttpPipelineHandlers;
import imports.io.dapr.ConfigurationSpecSecrets;
import imports.io.dapr.ConfigurationSpecSecretsScopes;
import io.dws.controller.model.DeploymentPlan;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.experimental.UtilityClass;
import org.cdk8s.ApiObjectMetadata;
import org.cdk8s.Chart;
import org.cdk8s.Testing;

/** Renders a {@link SidecarConfiguration} into its Dapr Configuration resource. */
@UtilityClass
class DaprConfigurationRenderer {

  private static final String DENY = "deny";
  private static final String TRUST_DOMAIN = "public";

  static GenericKubernetesResource render(
      DeploymentPlan plan, SidecarConfiguration configuration, String namespace) {
    Chart chart = Testing.chart();
    new Configuration(
        chart,
        configuration.name(),
        ConfigurationProps.builder()
            .metadata(
                ApiObjectMetadata.builder()
                    .name(configuration.name())
                    .namespace(namespace)
                    .labels(Labels.forPlan(plan))
                    .build())
            .spec(spec(configuration))
            .build());
    GenericKubernetesResource resource = DynamicResources.fromChart(chart);
    if (!configuration.tracing().isEmpty()) {
      // The tracing block is the chart's own dws-tracing spec.tracing, copied as read rather than
      // rebuilt from typed fields, so the chart stays its single definition.
      Map<String, Object> rendered = new LinkedHashMap<>(specOf(resource));
      rendered.put("tracing", configuration.tracing());
      resource.setAdditionalProperty("spec", rendered);
    }
    return resource;
  }

  private static ConfigurationSpec spec(SidecarConfiguration configuration) {
    ConfigurationSpec.Builder spec = ConfigurationSpec.builder();
    if (!configuration.httpPipeline().isEmpty()) {
      spec.httpPipeline(httpPipeline(configuration.httpPipeline()));
    }
    configuration.accessPolicy().ifPresent(policy -> spec.accessControl(accessControl(policy)));
    if (!configuration.secretScopes().isEmpty()) {
      spec.secrets(secrets(configuration.secretScopes()));
    }
    return spec.build();
  }

  private static ConfigurationSpecHttpPipeline httpPipeline(
      List<SidecarConfiguration.HttpPipelineHandler> handlers) {
    return ConfigurationSpecHttpPipeline.builder()
        .handlers(
            handlers.stream()
                .map(
                    handler ->
                        ConfigurationSpecHttpPipelineHandlers.builder()
                            .name(handler.name())
                            .type(handler.type())
                            .build())
                .toList())
        .build();
  }

  private static ConfigurationSpecAccessControl accessControl(
      SidecarConfiguration.AccessPolicy policy) {
    ConfigurationSpecAccessControlPoliciesOperations invoke =
        ConfigurationSpecAccessControlPoliciesOperations.builder()
            .name("/run")
            .httpVerb(List.of("POST"))
            .action("allow")
            .build();
    return ConfigurationSpecAccessControl.builder()
        .defaultAction(DENY)
        .trustDomain(TRUST_DOMAIN)
        .policies(
            List.of(
                ConfigurationSpecAccessControlPolicies.builder()
                    .appId(policy.callerAppId())
                    .defaultAction(DENY)
                    .trustDomain(TRUST_DOMAIN)
                    .namespace(policy.callerNamespace())
                    .operations(List.of(invoke))
                    .build()))
        .build();
  }

  private static ConfigurationSpecSecrets secrets(List<SidecarConfiguration.SecretScope> scopes) {
    return ConfigurationSpecSecrets.builder()
        .scopes(scopes.stream().map(DaprConfigurationRenderer::secretScope).toList())
        .build();
  }

  private static ConfigurationSpecSecretsScopes secretScope(
      SidecarConfiguration.SecretScope scope) {
    ConfigurationSpecSecretsScopes.Builder builder =
        ConfigurationSpecSecretsScopes.builder().storeName(scope.storeName()).defaultAccess(DENY);
    if (!scope.allowedSecrets().isEmpty()) {
      builder.allowedSecrets(scope.allowedSecrets());
    }
    return builder.build();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> specOf(GenericKubernetesResource resource) {
    Object spec = resource.getAdditionalProperties().get("spec");
    return spec == null ? Map.of() : (Map<String, Object>) spec;
  }
}
