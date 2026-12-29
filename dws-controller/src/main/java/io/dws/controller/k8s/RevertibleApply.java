package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;

/**
 * One version's applies, remembered so that a failed deploy can put the cluster back.
 *
 * <p>Needed because Dapr invocation does not follow Knative routing: {@code <app-id>-dapr} points
 * at the newest revision's pods, so a Service left on a broken revision fails the calls of the
 * version that is still active, although Knative keeps serving the last ready one.
 */
@Slf4j
class RevertibleApply {

  /** What existed before one apply. */
  private record Applied(
      ResourceDefinitionContext context,
      String name,
      Optional<GenericKubernetesResource> previous) {}

  private final KubernetesClient client;
  private final String namespace;
  private final String versionId;
  private final Deque<Applied> applied = new ArrayDeque<>();

  RevertibleApply(KubernetesClient client, String namespace, String versionId) {
    this.client = client;
    this.namespace = namespace;
    this.versionId = versionId;
  }

  void apply(ResourceDefinitionContext context, GenericKubernetesResource resource) {
    String name = resource.getMetadata().getName();
    // Remembered first: a failing apply may still have written the resource.
    applied.push(new Applied(context, name, read(context, name)));
    DynamicResources.apply(client, namespace, context, resource);
  }

  /**
   * Undoes the applies, newest first. A resource that no longer carries this version's label
   * belongs to another deploy and is left alone. Failures are added to {@code failure} as
   * suppressed.
   */
  void undo(RuntimeException failure) {
    // An interrupted thread cannot make API calls; the flag is restored afterwards.
    boolean interrupted = Thread.interrupted();
    for (Applied entry : applied) {
      try {
        undo(entry);
      } catch (RuntimeException e) {
        log.warn("Could not undo {} {}", entry.context().getKind(), entry.name(), e);
        failure.addSuppressed(e);
      }
    }
    applied.clear();
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void undo(Applied entry) {
    boolean stillOurs =
        read(entry.context(), entry.name())
            .map(current -> current.getMetadata().getLabels())
            .map(labels -> versionId.equals(labels.get(Labels.VERSION)))
            .orElse(false);
    if (!stillOurs) {
      return;
    }
    entry
        .previous()
        .ifPresentOrElse(
            previous ->
                DynamicResources.apply(client, namespace, entry.context(), withoutState(previous)),
            () ->
                client
                    .genericKubernetesResources(entry.context())
                    .inNamespace(namespace)
                    .withName(entry.name())
                    .delete());
  }

  private Optional<GenericKubernetesResource> read(ResourceDefinitionContext context, String name) {
    return Optional.ofNullable(
        client.genericKubernetesResources(context).inNamespace(namespace).withName(name).get());
  }

  /** Keeps what was declared (spec, labels, annotations) and drops what the server set. */
  private static GenericKubernetesResource withoutState(GenericKubernetesResource resource) {
    ObjectMeta metadata = resource.getMetadata();
    metadata.setResourceVersion(null);
    metadata.setUid(null);
    metadata.setGeneration(null);
    metadata.setCreationTimestamp(null);
    metadata.setManagedFields(null);
    metadata.setSelfLink(null);
    Map<String, Object> fields = resource.getAdditionalProperties();
    fields.remove("status");
    return resource;
  }
}
