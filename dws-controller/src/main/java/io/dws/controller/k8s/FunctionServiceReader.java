package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.RequestConfig;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import java.time.Duration;
import java.util.Optional;

/** Reads a function's Knative Service within a time limit. */
class FunctionServiceReader implements FunctionReadinessGate.ServiceReader {

  private final KubernetesClient client;
  private final String namespace;

  FunctionServiceReader(KubernetesClient client, String namespace) {
    this.client = client;
    this.namespace = namespace;
  }

  /** One attempt: the client's own retries would outlive the limit, and the gate polls anyway. */
  @Override
  public Optional<GenericKubernetesResource> read(String appId, Duration limit) {
    RequestConfig bounded =
        new RequestConfigBuilder(client.getConfiguration().getRequestConfig())
            .withRequestTimeout(Math.toIntExact(Math.max(1, limit.toMillis())))
            .withRequestRetryBackoffLimit(0)
            .build();
    // Shares the injected client's connections, so it is not closed here.
    KubernetesClient limited = client.newClient(bounded).adapt(KubernetesClient.class);
    return DynamicResources.read(limited, namespace, ResourceContexts.KNATIVE_SERVICE, appId);
  }
}
