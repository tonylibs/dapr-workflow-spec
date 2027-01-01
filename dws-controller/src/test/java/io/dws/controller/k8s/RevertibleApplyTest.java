package io.dws.controller.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.ReplaceDeletable;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RevertibleApplyTest {

  private static GenericKubernetesResource component() {
    return new GenericKubernetesResourceBuilder()
        .withNewMetadata()
        .withName("store")
        .withResourceVersion("7")
        .addToLabels(Labels.VERSION, "v1")
        .endMetadata()
        .build();
  }

  @Test
  @SuppressWarnings("unchecked")
  @DisplayName("a failing undo is added to the original failure as suppressed")
  void suppressesAFailedUndo() {
    KubernetesClient client = mock(KubernetesClient.class);
    MixedOperation<
            GenericKubernetesResource,
            GenericKubernetesResourceList,
            Resource<GenericKubernetesResource>>
        operation = mock(MixedOperation.class);
    Resource<GenericKubernetesResource> resource = mock(Resource.class);
    GenericKubernetesResource applied = component();
    when(client.genericKubernetesResources(ResourceContexts.DAPR_COMPONENT)).thenReturn(operation);
    when(operation.inNamespace("default")).thenReturn(operation);
    when(operation.withName("store")).thenReturn(resource);
    when(operation.resource(applied)).thenReturn(resource);
    // Absent before the apply, ours afterwards.
    when(resource.get()).thenReturn(null, applied);
    RuntimeException undo = new RuntimeException("delete refused");
    ReplaceDeletable<GenericKubernetesResource> locked = mock(ReplaceDeletable.class);
    when(resource.lockResourceVersion("7")).thenReturn(locked);
    when(locked.delete()).thenThrow(undo);
    RevertibleApply apply = new RevertibleApply(client, "default", "v1");
    apply.apply(ResourceContexts.DAPR_COMPONENT, applied);
    RuntimeException original = new RuntimeException("deploy failed");

    apply.undo(original);

    assertThat(original).hasSuppressedException(undo);
  }
}
