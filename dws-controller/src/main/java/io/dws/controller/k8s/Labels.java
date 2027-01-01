package io.dws.controller.k8s;

import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.TaskKind;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.experimental.UtilityClass;

/**
 * Label/annotation vocabulary stamped on every managed resource. The cluster is the source of
 * truth, so these selectors are how the controller lists, rolls out and tears down stacks — there
 * is no internal database.
 */
@UtilityClass
public class Labels {

  public static final String WORKFLOW = "dws.io/workflow";
  public static final String VERSION = "dws.io/version";
  public static final String MANAGED_BY = "dws.io/managed-by";
  public static final String MANAGED_BY_VALUE = "dws-controller";

  /**
   * Stamped as an <em>annotation</em> (value {@code "true"}) on a superseded orchestrator
   * Deployment. Cross-package contract: {@code dws-schedule-time} treats the version whose
   * Deployment lacks it as the active one, exactly like {@link StackReader}. Pinned by {@code
   * SchedulerContractTest}.
   */
  public static final String DRAIN = "dws.io/drain";

  /**
   * Annotation on an orchestrator Deployment: the Knative Services its version invokes, comma
   * separated. Their names hold no version and a later deploy relabels them, so the labels alone do
   * not say that this version still needs them.
   */
  public static final String SERVICES = "dws.io/services";

  /** Knative: with value {@code cluster-local}, a Service gets no external route. */
  public static final String KNATIVE_VISIBILITY = "networking.knative.dev/visibility";

  public static final String STEP_TYPE = "dws.io/step-type";

  /** {@link #STEP_TYPE} of an expression function, which is not a workflow step. */
  public static final String STEP_TYPE_JQ = "jq";

  /**
   * Label on a scheduled version's trigger ConfigMap; {@code dws-schedule-time} watches ConfigMaps
   * selected by {@code dws.io/trigger=time}. Cross-package contract, pinned by {@code
   * SchedulerContractTest}.
   */
  public static final String TRIGGER = "dws.io/trigger";

  public static final String TRIGGER_TIME = "time";

  public static Map<String, String> forPlan(DeploymentPlan plan) {
    return of(plan.workflow(), plan.versionId());
  }

  /**
   * The {@link #STEP_TYPE} slug for one {@link TaskKind}. Must match the values hand-written into
   * the example manifests under {@code dws-call-http/k8s/}, {@code dws-call-openapi/k8s/}, and
   * {@code dws-run/k8s/} — read those before changing this mapping.
   */
  public static String stepType(TaskKind kind) {
    return switch (kind) {
      case CALL_HTTP -> "call-http";
      case CALL_OPENAPI -> "call-openapi";
      case CALL_GRPC -> "call-grpc";
      case CALL_ASYNCAPI -> "call-asyncapi";
      case CALL_A2A -> "call-a2a";
      case RUN_SHELL -> "run-shell";
      case RUN_SCRIPT_JS -> "run-script-js";
      case RUN_SCRIPT_PYTHON -> "run-script-python";
    };
  }

  public static Map<String, String> of(String workflow, String versionId) {
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put(WORKFLOW, workflow);
    labels.put(VERSION, versionId);
    labels.put(MANAGED_BY, MANAGED_BY_VALUE);
    return labels;
  }

  /** Selector matching everything this controller manages. */
  public static Map<String, String> managed() {
    return Map.of(MANAGED_BY, MANAGED_BY_VALUE);
  }

  /** Selector matching one workflow's whole stack, across versions. */
  public static Map<String, String> workflow(String workflow) {
    return Map.of(MANAGED_BY, MANAGED_BY_VALUE, WORKFLOW, workflow);
  }

  /** Selector matching exactly one version of one workflow. */
  public static Map<String, String> version(String workflow, String versionId) {
    return Map.of(MANAGED_BY, MANAGED_BY_VALUE, WORKFLOW, workflow, VERSION, versionId);
  }
}
