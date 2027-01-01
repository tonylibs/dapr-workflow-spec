package io.dws.controller.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The conditional Service write; {@code beforeWrite} plays another deploy between read and write.
 */
@QuarkusTest
@WithKubernetesTestServer
class DynamicResourcesTest {

  private static final String NAMESPACE = "default";

  @Inject KubernetesClient client;

  @AfterEach
  void deleteService() {
    live().delete();
  }

  private Resource<GenericKubernetesResource> live() {
    return client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .withName("prepare-jq-set");
  }

  private String owner() {
    return live().get().getMetadata().getLabels().get(Labels.WORKFLOW);
  }

  private static GenericKubernetesResource serviceOf(String workflow) {
    return new GenericKubernetesResourceBuilder()
        .withApiVersion("serving.knative.dev/v1")
        .withKind("Service")
        .withNewMetadata()
        .withName("prepare-jq-set")
        .withNamespace(NAMESPACE)
        .withLabels(Labels.of(workflow, "v1"))
        .endMetadata()
        .build();
  }

  private void create(String workflow) {
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .resource(serviceOf(workflow))
        .create();
  }

  private void relabel(String workflow) {
    live()
        .edit(
            service -> {
              service.getMetadata().setLabels(Labels.of(workflow, "v1"));
              return service;
            });
  }

  private static void requireOwner(String workflow, Optional<GenericKubernetesResource> live) {
    live.map(service -> service.getMetadata().getLabels().get(Labels.WORKFLOW))
        .filter(owner -> !owner.equals(workflow))
        .ifPresent(
            owner -> {
              throw new ExpressionFunctionConflictException("belongs to " + owner);
            });
  }

  @Test
  @DisplayName("a Service created after the check is checked too, not overwritten")
  void createdInBetween() {
    List<Boolean> seen = new ArrayList<>();

    assertThatThrownBy(
            () ->
                DynamicResources.applyService(
                    client,
                    NAMESPACE,
                    serviceOf("a"),
                    live -> {
                      seen.add(live.isPresent());
                      requireOwner("a", live);
                      if (live.isEmpty()) {
                        create("b");
                      }
                    }))
        .isInstanceOf(ExpressionFunctionConflictException.class)
        .hasMessage("belongs to b");

    assertThat(seen).containsExactly(false, true);
    assertThat(owner()).isEqualTo("b");
  }

  @Test
  @DisplayName("a Service that changes hands after the check is not overwritten")
  void takenOverInBetween() {
    create("a");

    assertThatThrownBy(
            () ->
                DynamicResources.applyService(
                    client,
                    NAMESPACE,
                    serviceOf("a"),
                    live -> {
                      requireOwner("a", live);
                      relabel("b");
                    }))
        .isInstanceOf(ExpressionFunctionConflictException.class);

    assertThat(owner()).isEqualTo("b");
  }

  @Test
  @DisplayName("a change that keeps the owner, such as Knative's status, is retried")
  void retriesAfterAHarmlessChange() {
    create("a");
    List<String> seen = new ArrayList<>();

    DynamicResources.applyService(
        client,
        NAMESPACE,
        serviceOf("a"),
        live -> {
          seen.add(live.orElseThrow().getMetadata().getResourceVersion());
          if (seen.size() == 1) {
            live()
                .edit(
                    service -> {
                      service.setAdditionalProperty("status", "changed");
                      return service;
                    });
          }
        });

    assertThat(seen).hasSize(2).doesNotHaveDuplicates();
    assertThat(owner()).isEqualTo("a");
  }

  @Test
  @DisplayName("a Service that keeps changing fails the write after a bounded number of attempts")
  void givesUpAfterRepeatedConflicts() {
    create("a");
    List<Integer> attempts = new ArrayList<>();

    assertThatThrownBy(
            () ->
                DynamicResources.applyService(
                    client,
                    NAMESPACE,
                    serviceOf("a"),
                    live -> {
                      attempts.add(attempts.size());
                      relabel("owner-" + attempts.size());
                    }))
        .isInstanceOfSatisfying(
            KubernetesClientException.class, e -> assertThat(e.getCode()).isEqualTo(409));

    assertThat(attempts).hasSize(DynamicResources.MAX_WRITE_ATTEMPTS);
  }
}
