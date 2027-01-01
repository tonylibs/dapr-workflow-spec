package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.net.HttpURLConnection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import lombok.experimental.UtilityClass;
import org.cdk8s.Chart;
import org.cdk8s.Testing;

/** Turns cdk8s charts into dynamic resources and applies them. */
@UtilityClass
class DynamicResources {

  /** Set by Knative Serving's webhook, never by the controller; an update must keep them. */
  private static final List<String> KNATIVE_USER_INFO_ANNOTATIONS =
      List.of("serving.knative.dev/creator", "serving.knative.dev/lastModifier");

  /** Knative updates a Service's status at any time, which also makes a conditional write fail. */
  static final int MAX_WRITE_ATTEMPTS = 5;

  /** The first (and only) object of a single-construct chart. */
  static GenericKubernetesResource fromChart(Chart chart) {
    Object manifest = Testing.synth(chart).get(0);
    return Serialization.jsonMapper().convertValue(manifest, GenericKubernetesResource.class);
  }

  /**
   * Creates or fully replaces a resource that no other workflow writes: its name includes its
   * version, or, for a step's access policy, the name of a Service this deploy owns. Knative
   * Services go through {@link #applyService}.
   */
  static void apply(
      KubernetesClient client,
      String namespace,
      ResourceDefinitionContext context,
      GenericKubernetesResource resource) {
    client
        .genericKubernetesResources(context)
        .inNamespace(namespace)
        .resource(resource)
        .createOr(NonDeletingOperation::update);
  }

  /**
   * Creates a Knative Service or fully replaces the live one. Other workflows can want the same
   * name, so the write only succeeds against the state {@code beforeWrite} has seen; when that
   * changes in between, the Service is read and checked again.
   *
   * @param beforeWrite receives the live Service, empty when there is none, before each attempt,
   *     and throws to refuse the write
   */
  static void applyService(
      KubernetesClient client,
      String namespace,
      GenericKubernetesResource service,
      Consumer<Optional<GenericKubernetesResource>> beforeWrite) {
    retryOnConflict(
        () -> {
          Optional<GenericKubernetesResource> live =
              read(
                  client,
                  namespace,
                  ResourceContexts.KNATIVE_SERVICE,
                  service.getMetadata().getName());
          beforeWrite.accept(live);
          write(client, namespace, ResourceContexts.KNATIVE_SERVICE, service, live);
        });
  }

  /**
   * Creates the resource when {@code live} is empty, else replaces exactly the state {@code live}
   * was read in. The API server answers 409 when the cluster has moved on.
   *
   * <p>A Knative Service keeps the user-info annotations Knative's webhook stamped on the live
   * object: the webhook rejects an update that drops or changes {@code creator} (and {@code
   * lastModifier} when the spec is unchanged), so re-posting a definition or rolling a version over
   * a kept Service would otherwise fail.
   */
  static void write(
      KubernetesClient client,
      String namespace,
      ResourceDefinitionContext context,
      GenericKubernetesResource resource,
      Optional<GenericKubernetesResource> live) {
    resource
        .getMetadata()
        .setResourceVersion(live.map(l -> l.getMetadata().getResourceVersion()).orElse(null));
    if (context == ResourceContexts.KNATIVE_SERVICE) {
      live.map(l -> l.getMetadata().getAnnotations())
          .ifPresent(annotations -> carryKnativeUserInfo(annotations, resource));
    }
    var target =
        client.genericKubernetesResources(context).inNamespace(namespace).resource(resource);
    if (live.isEmpty()) {
      target.create();
    } else {
      target.update();
    }
  }

  static Optional<GenericKubernetesResource> read(
      KubernetesClient client, String namespace, ResourceDefinitionContext context, String name) {
    return Optional.ofNullable(
        client.genericKubernetesResources(context).inNamespace(namespace).withName(name).get());
  }

  /** Runs a read-check-write again when the resource changed between its read and its write. */
  static void retryOnConflict(Runnable readCheckWrite) {
    for (int attempt = 1; ; attempt++) {
      try {
        readCheckWrite.run();
        return;
      } catch (KubernetesClientException e) {
        if (e.getCode() != HttpURLConnection.HTTP_CONFLICT || attempt == MAX_WRITE_ATTEMPTS) {
          throw e;
        }
      }
    }
  }

  private static void carryKnativeUserInfo(
      Map<String, String> live, GenericKubernetesResource service) {
    Map<String, String> annotations =
        new LinkedHashMap<>(
            Optional.ofNullable(service.getMetadata().getAnnotations()).orElseGet(Map::of));
    for (String key : KNATIVE_USER_INFO_ANNOTATIONS) {
      Optional.ofNullable(live.get(key)).ifPresent(value -> annotations.put(key, value));
    }
    service.getMetadata().setAnnotations(annotations);
  }
}
