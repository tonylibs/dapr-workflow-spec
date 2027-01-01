package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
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
    remember(new Applied(context, name, read(context, name)));
    DynamicResources.apply(client, namespace, context, resource);
  }

  /**
   * Applies a Knative Service, remembering exactly the state it replaced.
   *
   * @param requireFree throws when the live Service may not be replaced
   */
  void applyService(
      GenericKubernetesResource service, Consumer<GenericKubernetesResource> requireFree) {
    String name = service.getMetadata().getName();
    DynamicResources.applyService(
        client,
        namespace,
        service,
        live -> {
          live.ifPresent(requireFree);
          remember(new Applied(ResourceContexts.KNATIVE_SERVICE, name, live));
        });
  }

  /** The last attempt at a resource is the one that took effect, so it replaces earlier ones. */
  private void remember(Applied entry) {
    applied.removeIf(
        earlier -> earlier.context() == entry.context() && earlier.name().equals(entry.name()));
    applied.push(entry);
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
        DynamicResources.retryOnConflict(() -> undo(entry));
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
    Optional<GenericKubernetesResource> current =
        read(entry.context(), entry.name()).filter(this::isOurs);
    if (current.isEmpty()) {
      return;
    }
    entry
        .previous()
        .ifPresentOrElse(
            previous ->
                DynamicResources.write(
                    client, namespace, entry.context(), withoutState(previous), current),
            () ->
                client
                    .genericKubernetesResources(entry.context())
                    .inNamespace(namespace)
                    .withName(entry.name())
                    .lockResourceVersion(current.get().getMetadata().getResourceVersion())
                    .delete());
  }

  private boolean isOurs(GenericKubernetesResource resource) {
    return Optional.ofNullable(resource.getMetadata().getLabels())
        .map(labels -> versionId.equals(labels.get(Labels.VERSION)))
        .orElse(false);
  }

  private Optional<GenericKubernetesResource> read(ResourceDefinitionContext context, String name) {
    return DynamicResources.read(client, namespace, context, name);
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
