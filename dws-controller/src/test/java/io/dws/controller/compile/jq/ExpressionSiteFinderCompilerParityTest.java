package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.dws.controller.compile.SpecParser;
import io.dws.controller.compile.V1OrchestratorCompiler;
import io.dws.controller.compile.V2StructuralCompiler;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.ImageCatalog;
import io.serverlessworkflow.api.WorkflowFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExpressionSiteFinderCompilerParityTest {

  private static final ImageCatalog IMAGES =
      new ImageCatalog(
          "dws-orchestrator:1.0",
          "dws-call-http:1.0",
          "dws-call-openapi:1.0",
          "dws-call-grpc:1.0",
          "dws-call-asyncapi:1.0",
          "dws-call-a2a:1.0",
          "dws-run-shell:1.0",
          "dws-run-script-js:1.0",
          "dws-run-script-python:1.0");

  private final V1OrchestratorCompiler v1Compiler =
      new V1OrchestratorCompiler(IMAGES, url -> new byte[0]);
  private final V2StructuralCompiler v2Compiler = new V2StructuralCompiler();

  @Test
  void
      givenDefinitionAcceptedByBothCompilers_whenFindingSitesWithV1AndV2Claims_thenReturnsIdenticalSites() {
    String definition =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: parity-flow
          version: '1.0.0'
        input:
          from: '${ .order }'
        do:
          - prepare:
              set:
                total: '${ .price * .qty }'
          - processItems:
              for:
                each: item
                in: '${ .items }'
              while: '${ $index < 10 }'
              do:
                - notify:
                    call: http
                    with:
                      method: post
                      endpoint: https://api.example.com/notify
                      body:
                        item: '${ $item }'
        """;

    DeploymentPlan v1Plan = v1Compiler.compile(definition);
    DeploymentPlan v2Plan = v2Compiler.compile(definition);
    JsonNode rawSpec = SpecParser.readRawOrThrow(definition, WorkflowFormat.YAML);

    List<ExpressionSite> fromV1 =
        ExpressionSiteFinder.find(rawSpec, v1Plan.workflow(), ClaimedAppIds.of(v1Plan));
    List<ExpressionSite> fromV2 =
        ExpressionSiteFinder.find(rawSpec, v2Plan.workflow(), ClaimedAppIds.of(v2Plan));

    assertThat(fromV1).isEqualTo(fromV2);
    assertThat(fromV1)
        .extracting(ExpressionSite::id)
        .containsExactly(
            "parity-flow.jq.input.from",
            "prepare.jq.set",
            "processItems.jq.in",
            "processItems.jq.while",
            "notify.jq.with.body");
  }

  @Test
  void givenDynamicSecretsDefinition_whenCompilingWithV1AndV2_thenBothStillCompileUnchanged() {
    String definitionWithDynamicSecrets =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: legacy-dynamic-secret
          version: '1.0.0'
        do:
          - lookup:
              set:
                val: '$secrets[.key]'
        """;

    DeploymentPlan v1Plan = v1Compiler.compile(definitionWithDynamicSecrets);
    DeploymentPlan v2Plan = v2Compiler.compile(definitionWithDynamicSecrets);

    assertThat(v1Plan.workflow()).isEqualTo("legacy-dynamic-secret");
    assertThat(v2Plan.workflow()).isEqualTo("legacy-dynamic-secret");
  }
}
