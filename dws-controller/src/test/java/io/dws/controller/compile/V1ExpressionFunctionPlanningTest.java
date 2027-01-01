package io.dws.controller.compile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.dapr.client.DaprClient;
import io.dws.controller.compile.v1.OpenApiDocumentFetcher;
import io.dws.controller.config.DwsConfig;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.ExpressionCaller;
import io.dws.controller.model.ImageCatalog;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

/** The v1 compiler filling {@code DeploymentPlan.expressionFunctions} (dws.jq.v1-enabled). */
class V1ExpressionFunctionPlanningTest {

  private static final ImageCatalog IMAGES =
      new ImageCatalog(
          "dws-call-http:1.0",
          "dws-call-openapi:1.0",
          "dws-call-grpc:1.0",
          "dws-call-asyncapi:1.0",
          "dws-call-a2a:1.0",
          "dws-run-shell:1.0",
          "dws-run-script-js:1.0",
          "dws-run-script-python:1.0",
          "dws-orchestrator:1.0");

  private static final OpenApiDocumentFetcher FETCHER = url -> new byte[0];

  private static final String HEADER =
      """
      document:
        dsl: '1.0.0'
        namespace: default
        name: order-flow
        version: '1.0.0'
      """;

  private static final String EXPRESSIONS =
      HEADER
          + """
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
                do:
                  - notify:
                      call: http
                      with:
                        method: post
                        endpoint: https://api.example.com/notify
                        body:
                          item: '${ $item }'
            - guard:
                try:
                  - risky:
                      set:
                        done: '${ .ok }'
                catch:
                  when: '${ .retryable }'
          """;

  private static final String SECRETS =
      HEADER
          + """
          use:
            secrets: [token]
          do:
            - first:
                set:
                  auth: '${ $secrets.token }'
            - second:
                set:
                  auth: '${ $secrets.undeclared }'
            - plain:
                set:
                  ok: '${ .ok }'
          """;

  private static final String COMPUTED_SECRET =
      HEADER
          + """
          do:
            - lookup:
                set:
                  val: '$secrets[.key]'
          """;

  private final WorkflowCompiler off = new V1OrchestratorCompiler(IMAGES, FETCHER);
  private final WorkflowCompiler on = new V1OrchestratorCompiler(IMAGES, FETCHER, true);

  @Test
  @DisplayName("without the switch no function is planned")
  void plansNothingByDefault() {
    assertThat(off.compile(EXPRESSIONS).expressionFunctions()).isEmpty();
    assertThat(new V1OrchestratorCompiler(IMAGES, FETCHER, false).compile(EXPRESSIONS))
        .isEqualTo(off.compile(EXPRESSIONS));
  }

  @Test
  @DisplayName("with the switch every expression site is planned, in source order")
  void plansEverySite() {
    assertThat(on.compile(EXPRESSIONS).expressionFunctions())
        .extracting(function -> function.site().id())
        .containsExactly(
            "order-flow.jq.input.from",
            "prepare.jq.set",
            "processItems.jq.in",
            "notify.jq.with.body",
            "risky.jq.set",
            "guard.catch.jq.when");
  }

  @Test
  @DisplayName("the version's orchestrator is the only caller, whatever owns the site")
  void orchestratorIsTheCaller() {
    DeploymentPlan plan = on.compile(EXPRESSIONS);

    assertThat(plan.expressionFunctions())
        .isNotEmpty()
        .allSatisfy(
            function ->
                assertThat(function.caller())
                    .isEqualTo(new ExpressionCaller(plan.orchestrator().appId(), null)));
  }

  @Test
  @DisplayName("the switch changes nothing else in the plan, the version included")
  void leavesTheRestOfThePlanAlone() {
    DeploymentPlan plan = on.compile(EXPRESSIONS);

    assertThat(plan.withExpressionFunctions(List.of())).isEqualTo(off.compile(EXPRESSIONS));
  }

  @Test
  @DisplayName("a definition without expressions plans no function")
  void noExpressionsNoFunctions() {
    String definition = HEADER + "do:\n  - finish:\n      set:\n        done: true\n";

    assertThat(on.compile(definition)).isEqualTo(off.compile(definition));
  }

  @Test
  @DisplayName("every site that reads $secrets is refused, declared or not")
  void refusesSecretSites() {
    CompilationException failure =
        catchThrowableOfType(CompilationException.class, () -> on.compile(SECRETS));

    assertThat(failure.errors())
        .containsExactly(
            "expression site 'first.jq.set' (owner 'first', site 'set') reads $secrets, which a"
                + " dws-jq function may not do yet (ADR 0016)",
            "expression site 'second.jq.set' (owner 'second', site 'set') reads $secrets, which a"
                + " dws-jq function may not do yet (ADR 0016)");
  }

  @ParameterizedTest
  @ValueSource(strings = {SECRETS, COMPUTED_SECRET})
  @DisplayName("without the switch those definitions still compile")
  void secretDefinitionsCompileByDefault(String definition) {
    assertThat(off.compile(definition).expressionFunctions()).isEmpty();
  }

  @Test
  @DisplayName("with the switch an expression dws-jq cannot run is a compile error")
  void finderErrorsReachTheClient() {
    CompilationException failure =
        catchThrowableOfType(CompilationException.class, () -> on.compile(COMPUTED_SECRET));

    assertThat(failure).hasMessageContaining("lookup.jq.set");
  }

  @Test
  @DisplayName("a site whose app ID is already a step's is a compile error")
  void refusesAnAppIdTakenByAStep() {
    String definition =
        HEADER
            + """
            do:
              - prepare:
                  set:
                    total: '${ .price }'
              - prepareJqSet:
                  call: http
                  with:
                    method: get
                    endpoint: https://api.example.com/x
            """;

    CompilationException failure =
        catchThrowableOfType(CompilationException.class, () -> on.compile(definition));

    assertThat(failure)
        .hasMessageContaining("prepare.jq.set")
        .hasMessageContaining("step 'prepare-jq-set'")
        .hasMessageContaining("'prepare-jq-set'");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("the producer hands the setting to the v1 compiler")
  void producerReadsTheSetting(boolean enabled) {
    DwsConfig config = mock(DwsConfig.class);
    DwsConfig.Jq jq = mock(DwsConfig.Jq.class);
    when(config.catalog()).thenReturn(IMAGES);
    when(config.jq()).thenReturn(jq);
    when(jq.v1Enabled()).thenReturn(enabled);
    DaprClient client = mock(DaprClient.class);
    when(client.getConfiguration(CompilerProducer.CONFIG_STORE, CompilerProducer.VERSION_KEY))
        .thenReturn(Mono.empty());

    DeploymentPlan plan =
        new CompilerProducer().workflowCompiler(config, FETCHER, client).compile(EXPRESSIONS);

    assertThat(plan.expressionFunctions().isEmpty()).isNotEqualTo(enabled);
  }
}
