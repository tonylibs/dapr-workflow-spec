package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SecretScannerTest {

  @Test
  void givenStaticSecretsAccessForms_whenScanning_thenCollectsSortedSecretNames() {
    SecretScanner.Result result =
        SecretScanner.scan(
            "{ \"a\": ([ $secrets.apiKey ] | .[0]),"
                + " \"b\": ([ $secrets[\"db-password\"] ] | .[0]),"
                + " \"c\": ([ $secrets[ \"spaced-key\" ] ] | .[0]),"
                + " \"d\": ([ $secrets .withSpace ] | .[0]),"
                + " \"e\": ([ $secrets.nested.field ] | .[0]),"
                + " \"f\": ([ \"Bearer \\($secrets.\"token\")\" ] | .[0]),"
                + " \"g\": ([ $secrets[\"esc\\\"\\u002dk\"] ] | .[0]) }");

    assertThat(result.errors()).isEmpty();
    assertThat(result.secrets())
        .containsExactly(
            "apiKey", "db-password", "esc\"-k", "nested", "spaced-key", "token", "withSpace");
  }

  /**
   * Every form here is accepted by {@code dws-jq}'s {@code expr.Check} on gojq v0.12.20: gojq
   * parses them to the same AST as {@code $secrets."a"} / {@code $secrets["a"]}, so whitespace
   * after the dot and the {@code .[...]} spelling must not be refused at compile time.
   */
  @ParameterizedTest
  @CsvSource(
      delimiterString = " => ",
      value = {
        "$secrets . \"a\" => a",
        "$secrets. \"a\" => a",
        "$secrets .\"a\" => a",
        "$secrets [\"a\"] => a",
        "$secrets.[\"a\"] => a",
        "$secrets .[\"a\"] => a",
        "$secrets . [\"a\"] => a",
        "$secrets. [ \"a\" ] => a"
      })
  void givenWhitespaceAndDotBracketFormsDwsJqAccepts_whenScanning_thenCollectsName(
      String expression, String expectedName) {
    SecretScanner.Result result = SecretScanner.scan(expression);

    assertThat(result.errors()).isEmpty();
    assertThat(result.secrets()).containsExactly(expectedName);
  }

  @ParameterizedTest
  @CsvSource(
      delimiterString = " => ",
      value = {
        "$secrets. a => $secrets.",
        "$secrets?.a => bare $secrets",
        "$secrets.[.k] => $secrets.[.k]",
        "$secrets.[] => $secrets.[]"
      })
  void givenDotFormsDwsJqRefuses_whenScanning_thenRejectsNamingTheForm(
      String expression, String expectedForm) {
    SecretScanner.Result result = SecretScanner.scan(expression);

    assertThat(result.secrets()).isEmpty();
    assertThat(result.errors()).anySatisfy(error -> assertThat(error).contains(expectedForm));
  }

  @Test
  void givenDotBracketBulk_whenScanning_thenRejectsReservedName() {
    SecretScanner.Result result = SecretScanner.scan("$secrets.[\"bulk\"]");

    assertThat(result.errors()).singleElement().asString().contains("bulk");
  }

  @ParameterizedTest
  @CsvSource(
      delimiterString = " => ",
      value = {
        "$secrets => bare $secrets",
        "$secrets | keys => bare $secrets",
        "$secrets[.k] => $secrets[.k]",
        "$secrets[$k] => $secrets[$k]",
        "$secrets[\"a\"+.x] => $secrets[\"a\"+.x]",
        "$secrets[] => $secrets[]",
        "$secrets[0:1] => $secrets[0:1]",
        "$secrets[\"a\":\"b\"] => $secrets[\"a\":\"b\"]",
        ". as $secrets | . => $secrets as a binding",
        "def f($secrets): .; f(1) => $secrets as a function parameter",
        "{$secrets} => {$secrets}",
        "$secrets.\"a\\(.x)\" => $secrets.\"a\\("
      })
  void givenNonStaticOrBoundSecretsForm_whenScanning_thenRejectsNamingOffendingForm(
      String expression, String expectedForm) {
    SecretScanner.Result result = SecretScanner.scan(expression);

    assertThat(result.errors())
        .isNotEmpty()
        .anySatisfy(error -> assertThat(error).contains(expectedForm));
  }

  @Test
  void givenBulkSecretName_whenScanning_thenRejectsInAllStaticForms() {
    for (String expr : new String[] {"$secrets.bulk", "$secrets.\"bulk\"", "$secrets[\"bulk\"]"}) {
      SecretScanner.Result result = SecretScanner.scan(expr);
      assertThat(result.errors())
          .as("expr: %s", expr)
          .hasSize(1)
          .first()
          .asString()
          .contains("bulk");
    }
  }

  @Test
  void givenLookalikeVariablesStringsAndComments_whenScanning_thenFindsNoSecretsOrErrors() {
    SecretScanner.Result result =
        SecretScanner.scan(
            "{ \"a\": ([ $secretsX + $secrets_2 ] | .[0]), \"hint\": \"$secrets.x\" } # $secrets.y");

    assertThat(result.errors()).isEmpty();
    assertThat(result.secrets()).isEmpty();
  }
}
