package io.dws.controller.compile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class AppIdsTest {

  @Test
  void givenDottedAndCamelCaseId_whenDerivingAppId_thenReturnsKebabCaseDns1123Label() {
    assertThat(AppIds.derive("processItems.jq.while", "expression site 'processItems.jq.while'"))
        .isEqualTo("process-items-jq-while");
    assertThat(
            AppIds.derive(
                "fulfillOrder.catch.jq.when", "expression site 'fulfillOrder.catch.jq.when'"))
        .isEqualTo("fulfill-order-catch-jq-when");
    assertThat(
            AppIds.derive("order-flow.on.0.jq.data", "expression site 'order-flow.on.0.jq.data'"))
        .isEqualTo("order-flow-on-0-jq-data");
  }

  @Test
  void givenSymbolOnlyId_whenDerivingAppId_thenRejectsWithSubjectVerbatim() {
    String subject = "expression site '___' (owner 't', site 'set')";
    assertThatThrownBy(() -> AppIds.derive("___", subject))
        .isInstanceOf(CompilationException.class)
        .hasMessage(
            "Workflow definition is invalid: "
                + subject
                + " produces an empty app ID; DNS-1123 labels must contain at least one"
                + " alphanumeric character");
  }

  @Test
  void givenNonAsciiId_whenDerivingAppId_thenRejectsNonDns1123WithSubjectVerbatim() {
    String subject = "expression site 'na\u00efveStep.jq.set' (owner 'na\u00efveStep', site 'set')";
    assertThatThrownBy(() -> AppIds.derive("na\u00efveStep.jq.set", subject))
        .isInstanceOf(CompilationException.class)
        .hasMessage(
            "Workflow definition is invalid: "
                + subject
                + " derives the app ID 'na\u00efve-step-jq-set', which is not a DNS-1123 label; a"
                + " node's name must use only ASCII lowercase letters, digits, and dashes");
  }

  @Test
  void givenIdExceedingSixtyThreeChars_whenDerivingAppId_thenRejectsWithSubjectVerbatim() {
    String longId = "a".repeat(70);
    String subject = "expression site '" + longId + "' (owner 'long', site 'set')";
    assertThatThrownBy(() -> AppIds.derive(longId, subject))
        .isInstanceOf(CompilationException.class)
        .hasMessage(
            "Workflow definition is invalid: "
                + subject
                + " derives the app ID '"
                + longId
                + "' (70 characters), which exceeds the 63-character DNS-1123 label limit");
  }

  @Test
  void givenSixtyThreeCharacterId_whenDerivingAppId_thenReturnsAppId() {
    String maxId = "a".repeat(63);
    assertThat(AppIds.derive(maxId, "subject")).isEqualTo(maxId);
  }
}
