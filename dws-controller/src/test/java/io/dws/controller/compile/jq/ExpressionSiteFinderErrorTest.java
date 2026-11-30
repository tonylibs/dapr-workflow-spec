package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import io.dws.controller.compile.CompilationException;
import io.dws.controller.compile.SpecParser;
import io.serverlessworkflow.api.WorkflowFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ExpressionSiteFinderErrorTest {

  @Test
  void rejectsCollisionWithClaimedTaskAppId() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: collide
          version: '1.0.0'
        do:
          - processItems:
              for:
                in: .items
              while: '${ $index < 5 }'
              do:
                - noop:
                    set:
                      ok: true
        """;
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);
    ClaimedAppIds claimed =
        ClaimedAppIds.of(Map.of("process-items-jq-while", "step 'process-items-jq-while'"));

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "collide", claimed))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors())
                  .singleElement()
                  .asString()
                  .contains("processItems")
                  .contains("while")
                  .contains("processItems.jq.while")
                  .contains("step 'process-items-jq-while'")
                  .contains("process-items-jq-while");
            });
  }

  @Test
  void rejectsSiteToSiteCollision() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: collide-sites
          version: '1.0.0'
        do:
          - waitPay:
              listen:
                to:
                  one:
                    with:
                      type: com.example.paid
                    correlate:
                      orderId:
                        from: '${ .orderId }'
                      order-id:
                        from: '${ .order_id }'
        """;
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "collide-sites", ClaimedAppIds.empty()))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors())
                  .singleElement()
                  .asString()
                  .contains("waitPay.to.0")
                  .contains("correlate.orderId.from")
                  .contains("correlate.order-id.from")
                  .contains("wait-pay-to-0-jq-correlate-order-id-from");
            });
  }

  @Test
  void rejectsOverSixtyThreeCharacterAppId() {
    String longTask = "veryLongTaskNameThatWillDefinitelyExceedSixtyThreeCharactersTotal";
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: long-id
          version: '1.0.0'
        do:
          - %s:
              set:
                x: .x
        """
            .formatted(longTask);
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "long-id", ClaimedAppIds.empty()))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors())
                  .singleElement()
                  .asString()
                  .contains(longTask)
                  .contains("site 'set'")
                  .contains("63-character");
            });
  }

  @Test
  void rejectsRefusedLoopVariableName() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: bad-var
          version: '1.0.0'
        do:
          - scan:
              for:
                each: my-item
                in: .items
              while: '${ .ok }'
              do:
                - noop:
                    set:
                      ok: true
        """;
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "bad-var", ClaimedAppIds.empty()))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors())
                  .singleElement()
                  .asString()
                  .contains("owner 'scan'")
                  .contains("site 'while'")
                  .contains("my-item")
                  .contains("task 'scan'");
            });
  }

  @Test
  void rejectsReservedCatchAsSecrets() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: bad-catch
          version: '1.0.0'
        do:
          - guard:
              try:
                - noop:
                    set:
                      ok: true
              catch:
                as: secrets
                when: '${ .retryable }'
        """;
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "bad-catch", ClaimedAppIds.empty()))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors())
                  .singleElement()
                  .asString()
                  .contains("owner 'guard.catch'")
                  .contains("site 'when'")
                  .contains("secrets")
                  .contains("task 'guard'");
            });
  }

  @Test
  void rejectsDynamicSecretsAccess() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: dyn-secret
          version: '1.0.0'
        do:
          - route:
              switch:
                - check:
                    when: '$secrets[.key] == "x"'
                    then: end
        """;
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "dyn-secret", ClaimedAppIds.empty()))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors())
                  .singleElement()
                  .asString()
                  .contains("owner 'route'")
                  .contains("site 'switch.0.when'")
                  .contains("$secrets[.key]");
            });
  }

  @Test
  void rejectsSecretNamedBulk() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: bulk-secret
          version: '1.0.0'
        do:
          - load:
              output:
                as: '${ $secrets.bulk }'
              set:
                ok: true
        """;
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "bulk-secret", ClaimedAppIds.empty()))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors())
                  .singleElement()
                  .asString()
                  .contains("owner 'load'")
                  .contains("site 'output.as'")
                  .contains("bulk");
            });
  }

  @Test
  void rejectsEmptyExpression() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: empty-expr
          version: '1.0.0'
        do:
          - bad:
              switch:
                - emptyCase:
                    when: '${}'
                    then: end
        """;
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "empty-expr", ClaimedAppIds.empty()))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors())
                  .singleElement()
                  .asString()
                  .contains("owner 'bad'")
                  .contains("site 'switch.0.when'")
                  .contains("empty");
            });
  }

  @Test
  void collectsAndReportsMultipleErrorsInOneException() {
    String yaml =
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: multi-err
          version: '1.0.0'
        do:
          - route:
              switch:
                - bad:
                    when: '$secrets[.key] == "x"'
                    then: end
          - processItems:
              for:
                in: .items
              while: '${ $index < 5 }'
              do:
                - noop:
                    set:
                      ok: true
        """;
    JsonNode raw = SpecParser.readRawOrThrow(yaml, WorkflowFormat.YAML);
    ClaimedAppIds claimed =
        ClaimedAppIds.of(Map.of("process-items-jq-while", "step 'process-items-jq-while'"));

    assertThatThrownBy(() -> ExpressionSiteFinder.find(raw, "multi-err", claimed))
        .isInstanceOf(CompilationException.class)
        .satisfies(
            ex -> {
              CompilationException ce = (CompilationException) ex;
              assertThat(ce.errors()).hasSize(2);
              assertThat(ce.errors().get(0))
                  .contains("owner 'route'")
                  .contains("site 'switch.0.when'")
                  .contains("$secrets[.key]");
              assertThat(ce.errors().get(1))
                  .contains("owner 'processItems'")
                  .contains("site 'while'")
                  .contains("step 'process-items-jq-while'");
            });
  }
}
