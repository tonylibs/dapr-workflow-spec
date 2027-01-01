package io.dws.controller.k8s;

import io.dws.controller.config.DwsConfig;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ManagedFieldsEntry;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;

/**
 * Collects what a deploy left behind when it ended before its orchestrator Deployment existed.
 * Collection of drained versions starts from that Deployment and never finds such a version, whose
 * step Services would keep their names taken.
 *
 * <p>A version without a Deployment can also be one that is being deployed, or hold a step that an
 * older version still uses, because a deploy relabels the Services it shares with that version.
 * Both are kept.
 */
@Slf4j
@ApplicationScoped
public class UndeployedVersionCollector {

  /** Time a deploy may need besides waiting for its functions, and for clocks that differ. */
  static final Duration DEPLOY_MARGIN = Duration.ofMinutes(5);

  private final KubernetesClient client;
  private final DeployClock clock;
  private final DwsConfig config;

  /** Per workflow: deploys hold the read lock, collection the write lock. */
  private final Map<String, ReadWriteLock> locks = new ConcurrentHashMap<>();

  public UndeployedVersionCollector(KubernetesClient client, DeployClock clock, DwsConfig config) {
    this.client = client;
    this.clock = clock;
    this.config = config;
  }

  /** Runs a deploy during which nothing of its workflow is collected by this process. */
  <T> T whileDeploying(String workflow, Supplier<T> deploy) {
    Lock lock = lock(workflow).readLock();
    lock.lock();
    try {
      return deploy.get();
    } finally {
      lock.unlock();
    }
  }

  void collect() {
    for (String workflow : workflowsWithUndeployedVersions()) {
      Lock lock = lock(workflow).writeLock();
      if (!lock.tryLock()) {
        // It is being deployed; the next pass looks again.
        continue;
      }
      try {
        collect(workflow);
      } finally {
        lock.unlock();
      }
    }
  }

  private ReadWriteLock lock(String workflow) {
    return locks.computeIfAbsent(workflow, name -> new ReentrantReadWriteLock());
  }

  private Set<String> workflowsWithUndeployedVersions() {
    return ManagedResources.list(client, config.namespace(), Labels.managed()).stream()
        .filter(resource -> label(resource, Labels.WORKFLOW).isPresent())
        .collect(Collectors.groupingBy(resource -> label(resource, Labels.WORKFLOW).orElseThrow()))
        .entrySet()
        .stream()
        .filter(stack -> !undeployedVersions(stack.getValue()).isEmpty())
        .map(Map.Entry::getKey)
        .collect(Collectors.toSet());
  }

  private void collect(String workflow) {
    List<HasMetadata> stack =
        ManagedResources.list(client, config.namespace(), Labels.workflow(workflow));
    List<Deployment> deployed = deployments(stack);
    undeployedVersions(stack)
        .forEach(
            (versionId, leftovers) -> {
              if (mayBeDeploying(leftovers) || isUsedByAny(deployed, leftovers)) {
                return;
              }
              log.info(
                  "Garbage-collecting version {} of workflow {}, which was never deployed",
                  versionId,
                  workflow);
              ManagedResources.delete(
                  client, config.namespace(), Labels.version(workflow, versionId));
            });
  }

  /** The resources of each version that has no orchestrator Deployment, by version id. */
  private static Map<String, List<HasMetadata>> undeployedVersions(List<HasMetadata> stack) {
    Set<String> deployed =
        deployments(stack).stream()
            .flatMap(deployment -> label(deployment, Labels.VERSION).stream())
            .collect(Collectors.toSet());
    return stack.stream()
        .filter(
            resource ->
                label(resource, Labels.VERSION).filter(id -> !deployed.contains(id)).isPresent())
        .collect(Collectors.groupingBy(resource -> label(resource, Labels.VERSION).orElseThrow()));
  }

  /**
   * Whether another controller process could still be deploying the version: a second replica, or
   * the previous pod during an upgrade. Deploys of this process are excluded by the lock.
   */
  private boolean mayBeDeploying(List<HasMetadata> leftovers) {
    Instant cutoff = clock.now().minus(config.jq().readyTimeout()).minus(DEPLOY_MARGIN);
    return !leftovers.stream()
        .allMatch(
            resource -> lastWrite(resource).filter(write -> write.isBefore(cutoff)).isPresent());
  }

  /** When the resource was last created or changed, its status aside. */
  private static Optional<Instant> lastWrite(HasMetadata resource) {
    ObjectMeta metadata = resource.getMetadata();
    Stream<String> updates =
        Stream.ofNullable(metadata.getManagedFields())
            .flatMap(List::stream)
            .filter(entry -> entry.getSubresource() == null)
            .map(ManagedFieldsEntry::getTime);
    return Stream.concat(Stream.of(metadata).map(ObjectMeta::getCreationTimestamp), updates)
        .flatMap(Stream::ofNullable)
        .map(Instant::parse)
        .max(Comparator.naturalOrder());
  }

  /**
   * Kept or collected as a whole: a Service that is still used also needs the Configuration and
   * Components it was deployed with.
   */
  private static boolean isUsedByAny(List<Deployment> deployed, List<HasMetadata> leftovers) {
    return deployed.stream()
        .map(UndeployedVersionCollector::usedNames)
        .anyMatch(
            used ->
                used.isEmpty()
                    || leftovers.stream()
                        .map(resource -> resource.getMetadata().getName())
                        .anyMatch(used.get()::contains));
  }

  /**
   * Names without a version that the Deployment's version needs; empty when it does not say,
   * because an earlier controller deployed it.
   */
  private static Optional<Set<String>> usedNames(Deployment deployment) {
    return Optional.ofNullable(deployment.getMetadata().getAnnotations())
        .map(annotations -> annotations.get(Labels.SERVICES))
        .map(
            services ->
                Stream.of(services.split(","))
                    .flatMap(name -> Stream.of(name, StackSynthesizer.accessPolicyName(name)))
                    .collect(Collectors.toSet()));
  }

  private static List<Deployment> deployments(List<HasMetadata> stack) {
    return stack.stream().filter(Deployment.class::isInstance).map(Deployment.class::cast).toList();
  }

  private static Optional<String> label(HasMetadata resource, String key) {
    return Optional.ofNullable(resource.getMetadata().getLabels()).map(labels -> labels.get(key));
  }
}
