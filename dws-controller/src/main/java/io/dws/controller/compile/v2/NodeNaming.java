package io.dws.controller.compile.v2;

import io.dws.controller.compile.AppIds;
import io.dws.controller.compile.CompilationException;
import lombok.experimental.UtilityClass;

/** Derives a compiled node's identifier and its sanitized DNS-1123 Dapr app ID (ADR 0001). */
@UtilityClass
class NodeNaming {

  /**
   * Appended to a non-DNS-1123 app-ID error; the wording predates {@link AppIds}, kept verbatim.
   */
  private static final String NODE_NAME_RULE =
      "a node's name must use only ASCII lowercase letters, digits, and dashes";

  /**
   * Rejects a task name containing {@code .} (Finding 1): {@link
   * io.dws.controller.model.CompiledNode#key()} returns a nodeId's last dotted segment, so a dotted
   * task name would collide with the dotted derived ids this class synthesizes for scopes the DSL
   * itself does not name ({@link #catchNodeId}, {@link #forBodyNodeId}, {@link #tryBodyNodeId}),
   * silently dropping a sibling from the wire {@code children} map.
   */
  static void requireUndottedTaskName(String taskName) {
    if (taskName.indexOf('.') >= 0) {
      throw new CompilationException(
          "task '"
              + taskName
              + "' must not contain '.' in its name; a dotted name collides with this "
              + "compiler's derived node ids");
    }
  }

  static String mainNodeId(String workflow) {
    return workflow + ".main";
  }

  static String catchNodeId(String tryTaskName) {
    return tryTaskName + ".catch";
  }

  /**
   * A {@code for} controller's loop-body child (ADR 0004). The controller carries the loop
   * configuration; this child carries the list it iterates.
   */
  static String forBodyNodeId(String forTaskName) {
    return forTaskName + ".do";
  }

  /**
   * A {@code try-catch} controller's guarded-body child (ADR 0004). Sibling of {@link
   * #catchNodeId}: the controller carries {@code errors}/{@code retry}, these two carry the lists.
   */
  static String tryBodyNodeId(String tryTaskName) {
    return tryTaskName + ".try";
  }

  static String dataflowNodeId(String taskName) {
    return taskName + ".dataflow";
  }

  static String appId(String nodeId) {
    return AppIds.derive(nodeId, "node '" + nodeId + "'", NODE_NAME_RULE);
  }

  static String functionAppId(String appId) {
    String functionAppId = appId + "-fn";
    if (functionAppId.length() > AppIds.DNS_1123_LABEL_MAX) {
      throw new CompilationException(
          "app ID '"
              + appId
              + "' with the function suffix produces '"
              + functionAppId
              + "' ("
              + functionAppId.length()
              + " characters), which exceeds the "
              + AppIds.DNS_1123_LABEL_MAX
              + "-character DNS-1123 label limit");
    }
    return functionAppId;
  }
}
