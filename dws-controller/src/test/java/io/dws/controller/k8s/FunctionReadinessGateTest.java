package io.dws.controller.k8s;

import static io.dws.controller.k8s.ExpressionFunctionFixtures.function;
import static io.dws.controller.k8s.ExpressionFunctionFixtures.site;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.dws.controller.model.ExpressionFunction;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FunctionReadinessGateTest {

  private static final String VERSION = "vabc1234";

  private static final String CRASH =
      "Revision \"a-00001\" failed with message: Container failed with: invalid expression.";

  private static final String SUMMARY =
      "Configuration \"a-jq-if\" does not have any ready Revision.";

  private final FakeDeployClock clock = new FakeDeployClock();
  private final FunctionReadinessGate gate =
      new FunctionReadinessGate(clock, Duration.ofSeconds(90), "dws-jq", Optional.empty());

  private final ExpressionFunction first = function(site("a", "if", "a-jq-if"), "caller");
  private final ExpressionFunction second = function(site("b", "when", "b-jq-when"), "caller");

  private static GenericKubernetesResource service(
      long generation, long observed, String ready, String message) {
    return service(generation, observed, ready, message, message);
  }

  /** The shape Knative reports: the cause is on ConfigurationsReady, a summary on Ready. */
  private static GenericKubernetesResource service(
      long generation, long observed, String ready, String cause, String summary) {
    GenericKubernetesResource service =
        new GenericKubernetesResourceBuilder()
            .withNewMetadata()
            .withGeneration(generation)
            .addToLabels(Labels.VERSION, VERSION)
            .endMetadata()
            .build();
    service.setAdditionalProperty(
        "status",
        Map.of(
            "observedGeneration",
            (int) observed,
            "conditions",
            List.of(
                Map.of("type", "ConfigurationsReady", "status", ready, "message", cause),
                Map.of("type", "Ready", "status", ready, "message", summary),
                Map.of("type", "RoutesReady", "status", ready, "message", summary))));
    return service;
  }

  private static GenericKubernetesResource ready() {
    return service(1, 1, "True", "");
  }

  private static GenericKubernetesResource notReady(String message) {
    return service(1, 1, "False", message);
  }

  private static FunctionReadinessGate.ServiceReader always(GenericKubernetesResource service) {
    return (appId, limit) -> Optional.ofNullable(service);
  }

  private ExpressionFunctionNotReadyException failure(
      FunctionReadinessGate.ServiceReader read, ExpressionFunction... functions) {
    return catchThrowableOfType(
        ExpressionFunctionNotReadyException.class,
        () -> gate.await(VERSION, List.of(functions), read));
  }

  @Test
  @DisplayName("ready functions pass at once, without sleeping")
  void passesWhenReady() {
    gate.await(VERSION, List.of(first, second), always(ready()));

    assertThat(clock.elapsed()).isZero();
  }

  @Test
  @DisplayName("a function still False after the grace period fails before the deadline")
  void failsAfterTheGracePeriod() {
    ExpressionFunctionNotReadyException failure = failure(always(notReady(CRASH)), first);

    assertThat(failure.isTimedOut()).isFalse();
    assertThat(failure)
        .hasMessage(
            "Expression functions failed to start: expression site 'a.jq.if' (owner 'a', site"
                + " 'if'): "
                + CRASH);
    assertThat(clock.elapsed()).isEqualTo(Duration.ofSeconds(16));
  }

  @Test
  @DisplayName("a False that turns True within the grace period succeeds")
  void toleratesATransientFailure() {
    gate.await(
        VERSION,
        List.of(first),
        (appId, limit) ->
            Optional.of(
                clock.elapsed().compareTo(Duration.ofSeconds(15)) < 0
                    ? notReady("Unschedulable")
                    : ready()));

    assertThat(clock.elapsed()).isEqualTo(Duration.ofSeconds(15));
  }

  @Test
  @DisplayName("the grace period counts continuous failure only")
  void restartsTheGracePeriodWhenTheStatusLeavesFalse() {
    gate.await(
        VERSION,
        List.of(first),
        (appId, limit) -> {
          long second = clock.elapsed().toSeconds();
          if (second >= 30) {
            return Optional.of(ready());
          }
          return Optional.of(
              second == 10 || second == 20
                  ? service(1, 1, "Unknown", "deploying")
                  : notReady("crash"));
        });

    assertThat(clock.elapsed()).isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  @DisplayName("a function that never reports Ready times out, naming owner and site")
  void timesOutWhenNothingIsReported() {
    ExpressionFunctionNotReadyException failure = failure(always(null), first);

    assertThat(failure.isTimedOut()).isTrue();
    assertThat(failure)
        .hasMessage(
            "Expression functions were not ready within 90s: expression site 'a.jq.if' (owner"
                + " 'a', site 'if'): no status was reported");
    assertThat(clock.elapsed()).isEqualTo(Duration.ofSeconds(90));
  }

  @Test
  @DisplayName("a Ready status of an older generation does not count")
  void ignoresAStaleStatus() {
    ExpressionFunctionNotReadyException failure = failure(always(service(2, 1, "True", "")), first);

    assertThat(failure.isTimedOut()).isTrue();
    assertThat(failure).hasMessageContaining("latest generation");
  }

  @Test
  @DisplayName("one deadline covers the whole version and every failed function is named")
  void namesEveryFailedFunction() {
    ExpressionFunctionNotReadyException failure = failure(always(notReady("boom")), first, second);

    assertThat(failure)
        .hasMessageContaining("(owner 'a', site 'if'): boom")
        .hasMessageContaining("(owner 'b', site 'when'): boom");
  }

  @Test
  @DisplayName("a long reason is capped, keeping its end")
  void keepsTheEndOfALongReason() {
    String log = "x".repeat(5000) + "THE END";

    ExpressionFunctionNotReadyException failure = failure(always(notReady(log)), first);

    assertThat(failure.getMessage()).endsWith("THE END").contains("...xxx");
    assertThat(failure.getMessage().length()).isLessThan(FunctionStatus.MAX_REASON_LENGTH + 200);
  }

  @Test
  @DisplayName("the deadline message names the app token Secret, which a pod cannot start without")
  void deadlineNamesTheAppTokenSecret() {
    FunctionReadinessGate withToken =
        new FunctionReadinessGate(
            clock, Duration.ofSeconds(90), "dws-jq", Optional.of("app-token"));

    assertThatThrownBy(() -> withToken.await(VERSION, List.of(first), always(null)))
        .isInstanceOf(ExpressionFunctionNotReadyException.class)
        .hasMessageEndingWith("; every function also needs key 'token' of Secret 'app-token'");
  }

  @Test
  @DisplayName("an interrupt fails the wait and keeps the interrupt flag")
  void preservesTheInterrupt() {
    FunctionReadinessGate interrupted =
        new FunctionReadinessGate(
            new DeployClock() {
              @Override
              public void sleep(Duration duration) throws InterruptedException {
                throw new InterruptedException();
              }
            },
            Duration.ofSeconds(90),
            "dws-jq",
            Optional.empty());

    assertThatThrownBy(() -> interrupted.await(VERSION, List.of(first), always(null)))
        .isInstanceOf(IllegalStateException.class)
        .hasCauseInstanceOf(InterruptedException.class);
    assertThat(Thread.interrupted()).isTrue();
  }

  @Test
  @DisplayName("the reason is the cause on ConfigurationsReady, not Ready's summary")
  void prefersTheConfigurationsReadyMessage() {
    ExpressionFunctionNotReadyException failure =
        failure(always(service(1, 1, "False", CRASH, SUMMARY)), first);

    assertThat(failure).hasMessageEndingWith("(owner 'a', site 'if'): " + CRASH);
    assertThat(failure.getMessage()).doesNotContain("does not have any ready Revision");
  }

  @Test
  @DisplayName("without a ConfigurationsReady message the Ready message is the reason")
  void fallsBackToTheReadyMessage() {
    ExpressionFunctionNotReadyException failure =
        failure(always(service(1, 1, "False", "", SUMMARY)), first);

    assertThat(failure).hasMessageEndingWith(SUMMARY);
  }

  @Test
  @DisplayName("a secret reader not ready at the deadline names its Secrets and ServiceAccount")
  void addsTheSecretGrantHintAtTheDeadline() {
    ExpressionFunction reader =
        function(
            site("c", "from", "c-jq-from", "$secrets.a", List.of(), Set.of("token-b", "a")),
            "caller");
    String waiting = "Configuration \"c-jq-from\" is waiting for a Revision to become ready.";

    ExpressionFunctionNotReadyException failure =
        failure(always(service(1, 1, "Unknown", waiting)), reader, first);

    assertThat(failure.isTimedOut()).isTrue();
    assertThat(failure)
        .hasMessageContaining(
            "(owner 'c', site 'from'): "
                + waiting
                + " (reads Secrets 'a', 'token-b'; they must exist and be readable by"
                + " ServiceAccount 'dws-jq')")
        .hasMessageEndingWith("(owner 'a', site 'if'): " + waiting);
  }

  @Test
  @DisplayName("a Service relabelled by another version fails the wait as superseded")
  void failsWhenSupersededByAnotherVersion() {
    GenericKubernetesResource newer = ready();
    newer.getMetadata().getLabels().put(Labels.VERSION, "vnewer");

    assertThatThrownBy(() -> gate.await(VERSION, List.of(first), always(newer)))
        .isInstanceOf(ExpressionFunctionConflictException.class)
        .hasMessage(
            "Expression functions were superseded: expression site 'a.jq.if' (owner 'a', site"
                + " 'if'): Service 'a-jq-if' now belongs to version 'vnewer'");
    assertThat(clock.elapsed()).isZero();
  }

  @Test
  @DisplayName("the message lists at most ten functions and counts the rest")
  void boundsTheNumberOfListedFunctions() {
    ExpressionFunctionNotReadyException failure = failure(always(notReady("boom")), functions(13));

    assertThat(failure).hasMessageContaining("'t9.jq.if'").hasMessageEndingWith("; and 3 more");
    assertThat(failure.getMessage()).doesNotContain("'t10.jq.if'");
  }

  private static ExpressionFunction[] functions(int count) {
    return IntStream.range(0, count)
        .mapToObj(i -> function(site("t" + i, "if", "t" + i + "-jq-if"), "caller"))
        .toArray(ExpressionFunction[]::new);
  }

  @Test
  @DisplayName("slow reads count towards the deadline even when every function is ready")
  void slowReadsCountTowardsTheDeadline() {
    List<Duration> limits = new ArrayList<>();

    ExpressionFunctionNotReadyException failure =
        failure(
            (appId, limit) -> {
              limits.add(limit);
              clock.advance(Duration.ofSeconds(1));
              return Optional.of(ready());
            },
            functions(100));

    assertThat(failure.isTimedOut()).isTrue();
    assertThat(failure)
        .hasMessageContaining("'t90.jq.if'")
        .hasMessageContaining("its status could not be read in time");
    assertThat(failure.getMessage()).doesNotContain("'t89.jq.if'");
    assertThat(clock.elapsed()).isEqualTo(Duration.ofSeconds(90));
    assertThat(limits)
        .hasSize(90)
        .startsWith(Duration.ofSeconds(90), Duration.ofSeconds(89))
        .endsWith(Duration.ofSeconds(1));
  }

  @Test
  @DisplayName("a ready status that arrives after the deadline does not count")
  void ignoresAStatusReadAfterTheDeadline() {
    ExpressionFunctionNotReadyException failure =
        failure(
            (appId, limit) -> {
              clock.advance(Duration.ofSeconds(91));
              return Optional.of(ready());
            },
            first);

    assertThat(failure.isTimedOut()).isTrue();
    assertThat(failure).hasMessageEndingWith("its status could not be read in time");
  }

  @Test
  @DisplayName("a ready status of an earlier poll does not stand in for one that came too late")
  void anOldReadyStatusDoesNotCount() {
    // The first function becomes ready at the second poll, where reading the other one hangs.
    ExpressionFunctionNotReadyException failure =
        failure(
            (appId, limit) -> {
              if (clock.elapsed().isZero()) {
                return Optional.of(appId.equals("a-jq-if") ? notReady("starting") : ready());
              }
              if (appId.equals("b-jq-when")) {
                clock.advance(limit.plusSeconds(1));
              }
              return Optional.of(ready());
            },
            first,
            second);

    assertThat(failure.isTimedOut()).isTrue();
    assertThat(failure)
        .hasMessageEndingWith("(owner 'b', site 'when'): its status could not be read in time");
    assertThat(failure.getMessage()).doesNotContain("'a.jq.if'");
  }

  @Test
  @DisplayName("a read that times out or hits a server error is tried again at the next poll")
  void retriesAFailedRead() {
    gate.await(
        VERSION,
        List.of(first),
        (appId, limit) -> {
          long second = clock.elapsed().toSeconds();
          if (second == 0) {
            throw new KubernetesClientException("timed out");
          }
          if (second == 1) {
            throw new KubernetesClientException("unavailable", 503, null);
          }
          return Optional.of(ready());
        });

    assertThat(clock.elapsed()).isEqualTo(Duration.ofSeconds(2));
  }

  @Test
  @DisplayName("a refused read fails the wait at once")
  void doesNotRetryARefusedRead() {
    KubernetesClientException forbidden = new KubernetesClientException("forbidden", 403, null);

    assertThatThrownBy(
            () ->
                gate.await(
                    VERSION,
                    List.of(first),
                    (appId, limit) -> {
                      throw forbidden;
                    }))
        .isSameAs(forbidden);
    assertThat(clock.elapsed()).isZero();
  }
}
