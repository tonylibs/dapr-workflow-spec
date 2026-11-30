package io.dws.controller.compile.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dws.controller.compile.CompilationException;
import io.dws.controller.compile.Names;
import org.junit.jupiter.api.Test;

class NodeNamingTest {

  /**
   * A dotted task name would collide with the dotted ids this class synthesizes for scopes the DSL
   * does not name, and {@code CompiledNode.key()} would then drop a sibling from the wire {@code
   * children} map rather than reporting the clash.
   */
  @Test
  void rejectsADottedTaskName() {
    assertThatThrownBy(() -> NodeNaming.requireUndottedTaskName("fulfillOrder.catch"))
        .isInstanceOf(CompilationException.class)
        .hasMessageContaining("fulfillOrder.catch")
        .hasMessageContaining("must not contain '.'");
  }

  @Test
  void acceptsAnUndottedTaskName() {
    assertThatCode(() -> NodeNaming.requireUndottedTaskName("fulfillOrder"))
        .doesNotThrowAnyException();
  }

  @Test
  void derivesUnnamedScopeIdentifiers() {
    assertThat(NodeNaming.mainNodeId("order-fulfillment")).isEqualTo("order-fulfillment.main");
    assertThat(NodeNaming.catchNodeId("fulfillOrder")).isEqualTo("fulfillOrder.catch");
  }

  @Test
  void sanitizesDottedAndCamelCaseIdentifiers() {
    assertThat(NodeNaming.appId("fulfillOrder.catch")).isEqualTo("fulfill-order-catch");
    assertThat(NodeNaming.appId("order-fulfillment.main")).isEqualTo("order-fulfillment-main");
    assertThat(NodeNaming.appId("reserveItems")).isEqualTo("reserve-items");
  }

  @Test
  void suffixesFunctionAppIds() {
    assertThat(NodeNaming.functionAppId("reserve-item")).isEqualTo("reserve-item-fn");
  }

  @Test
  void rejectsAnAppIdOverSixtyThreeCharacters() {
    String longName = "a".repeat(70);
    assertThatThrownBy(() -> NodeNaming.appId(longName))
        .isInstanceOf(CompilationException.class)
        .hasMessageContaining(longName);
  }

  /**
   * {@code Names.kebab} splits on {@code Character.isLetterOrDigit}, which passes non-ASCII
   * letters, so the sanitized id can still fall outside the DNS-1123 character class the
   * single-node definition schema pins for {@code nodeId}.
   */
  @Test
  void rejectsADerivedAppIdOutsideTheDns1123CharacterClass() {
    assertThatThrownBy(() -> NodeNaming.appId("na\u00efveStep"))
        .isInstanceOf(CompilationException.class)
        .hasMessageContaining("na\u00efveStep")
        .hasMessageContaining("na\u00efve-step")
        .hasMessageContaining("DNS-1123")
        .hasMessageEndingWith(
            "a node's name must use only ASCII lowercase letters, digits, and dashes");
  }

  @Test
  void buildsPerNodeDefinitionResources() {
    assertThat(
            Names.nodeDefinitionResource("order-fulfillment", "v1a2b3c4d", "fulfill-order-catch"))
        .isEqualTo("dws-def-order-fulfillment-v1a2b3c4d-fulfill-order-catch");
  }

  @Test
  void rejectsFunctionAppIdThatExceedsSixtyThreeCharacters() {
    // An appId of 61 characters + "-fn" (3 chars) = 64 chars, exceeding the limit
    String appIdAt61Chars = "a".repeat(61);
    assertThatThrownBy(() -> NodeNaming.functionAppId(appIdAt61Chars))
        .isInstanceOf(CompilationException.class)
        .hasMessageContaining(appIdAt61Chars)
        .hasMessageContaining(appIdAt61Chars + "-fn");
  }

  @Test
  void rejectsBlankDerivedAppId() {
    // A nodeId with only symbols (no alphanumerics) produces an empty appId
    String symbolOnlyNodeId = "___";
    assertThatThrownBy(() -> NodeNaming.appId(symbolOnlyNodeId))
        .isInstanceOf(CompilationException.class)
        .hasMessageContaining(symbolOnlyNodeId);
  }

  @Test
  void derivesALoopBodyIdFromItsForTask() {
    assertThat(NodeNaming.forBodyNodeId("reserveItems")).isEqualTo("reserveItems.do");
    assertThat(NodeNaming.appId(NodeNaming.forBodyNodeId("reserveItems")))
        .isEqualTo("reserve-items-do");
  }

  @Test
  void derivesAGuardedBodyIdFromItsTryTask() {
    assertThat(NodeNaming.tryBodyNodeId("fulfillOrder")).isEqualTo("fulfillOrder.try");
    assertThat(NodeNaming.appId(NodeNaming.tryBodyNodeId("fulfillOrder")))
        .isEqualTo("fulfill-order-try");
  }

  @Test
  void givenInvalidNodeId_whenDerivingAppId_thenPreservesExactErrorMessages() {
    assertThatThrownBy(() -> NodeNaming.appId("___"))
        .isInstanceOf(CompilationException.class)
        .hasMessage(
            "Workflow definition is invalid: node '___' produces an empty app ID; DNS-1123 labels"
                + " must contain at least one alphanumeric character");

    assertThatThrownBy(() -> NodeNaming.appId("na\u00efveStep"))
        .isInstanceOf(CompilationException.class)
        .hasMessage(
            "Workflow definition is invalid: node 'na\u00efveStep' derives the app ID"
                + " 'na\u00efve-step', which is not a DNS-1123 label; a node's name must use only"
                + " ASCII lowercase letters, digits, and dashes");

    String longName = "a".repeat(70);
    assertThatThrownBy(() -> NodeNaming.appId(longName))
        .isInstanceOf(CompilationException.class)
        .hasMessage(
            "Workflow definition is invalid: node '"
                + longName
                + "' derives the app ID '"
                + longName
                + "' (70 characters), which exceeds the 63-character DNS-1123 label limit");
  }

  @Test
  void derivesACompanionIdFromItsStructuralTask() {
    String nodeId = NodeNaming.dataflowNodeId("reserveItems");
    assertThat(nodeId).isEqualTo("reserveItems.dataflow");
    assertThat(NodeNaming.appId(nodeId)).isEqualTo("reserve-items-dataflow");
  }

  @Test
  void rejectsACompanionAppIdOverSixtyThreeCharacters() {
    String taskName = "a".repeat(55);
    String nodeId = NodeNaming.dataflowNodeId(taskName);
    assertThatThrownBy(() -> NodeNaming.appId(nodeId))
        .isInstanceOf(CompilationException.class)
        .hasMessageContaining(nodeId)
        .hasMessageContaining(taskName + "-dataflow")
        .hasMessageContaining("63-character DNS-1123 label limit");
  }
}
