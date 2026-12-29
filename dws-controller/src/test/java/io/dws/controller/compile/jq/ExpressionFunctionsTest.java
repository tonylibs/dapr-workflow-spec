package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.LIST;

import io.dws.controller.compile.CompilationException;
import io.dws.controller.model.ExpressionCaller;
import io.dws.controller.model.ExpressionFunction;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExpressionFunctionsTest {

  private static ExpressionSite site(String owner, String name, Set<String> secrets) {
    String id = owner + ".jq." + name;
    return new ExpressionSite(
        owner, name, id, id.replace('.', '-').toLowerCase(), ".x", List.of(), secrets);
  }

  @Test
  @DisplayName("the caller is an input, not derived from the owner path")
  void callerIsSuppliedByTheInvoker() {
    ExpressionSite site = site("guard.catch", "when", Set.of());

    List<ExpressionFunction> functions =
        ExpressionFunctions.plan(
            List.of(site), ignored -> new ExpressionCaller("guard", null), Set.of());

    assertThat(functions)
        .containsExactly(new ExpressionFunction(site, new ExpressionCaller("guard", null)));
  }

  @Test
  @DisplayName("each site keeps the caller given for it, including another namespace")
  void keepsOneCallerPerSiteInOrder() {
    ExpressionSite first = site("a", "if", Set.of());
    ExpressionSite second = site("b", "if", Set.of());

    List<ExpressionFunction> functions =
        ExpressionFunctions.plan(
            List.of(first, second),
            site -> new ExpressionCaller(site.owner() + "-host", site == second ? "other" : null),
            Set.of());

    assertThat(functions)
        .extracting(ExpressionFunction::caller)
        .containsExactly(
            new ExpressionCaller("a-host", null), new ExpressionCaller("b-host", "other"));
  }

  @Test
  @DisplayName("an undeclared secret is a compile error naming owner, site and secret")
  void rejectsAnUndeclaredSecret() {
    ExpressionSite site = site("fulfillOrder", "from", Set.of("api-token"));

    assertThatThrownBy(
            () ->
                ExpressionFunctions.plan(
                    List.of(site), ignored -> new ExpressionCaller("c", null), Set.of("other")))
        .isInstanceOf(CompilationException.class)
        .extracting(e -> ((CompilationException) e).errors(), LIST)
        .containsExactly(
            "expression site 'fulfillOrder.jq.from' (owner 'fulfillOrder', site 'from') reads"
                + " $secrets name 'api-token', which is not declared in use.secrets");
  }

  @Test
  @DisplayName("every undeclared secret is reported in one error; declared ones are not")
  void reportsEveryUndeclaredSecretAtOnce() {
    List<ExpressionSite> sites =
        List.of(site("a", "if", Set.of("one", "known")), site("b", "if", Set.of("two")));

    assertThatThrownBy(
            () ->
                ExpressionFunctions.plan(
                    sites, ignored -> new ExpressionCaller("c", null), Set.of("known")))
        .isInstanceOf(CompilationException.class)
        .hasMessageContaining("reads $secrets name 'one'")
        .hasMessageContaining("reads $secrets name 'two'")
        .hasMessageNotContaining("'known'");
  }

  @Test
  @DisplayName("a null caller fails naming the site")
  void rejectsANullCaller() {
    List<ExpressionSite> sites = List.of(site("a", "if", Set.of()));

    assertThatThrownBy(() -> ExpressionFunctions.plan(sites, ignored -> null, Set.of()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("no caller given for expression site 'a.jq.if'");
  }
}
