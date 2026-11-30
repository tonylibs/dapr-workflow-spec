package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SiteVariablesTest {

  @Test
  void
      givenForWhileInNestedScopes_whenResolvingVariables_thenOrdersContextOuterAndOwnDeduplicated() {
    List<SiteVariables.Binding> enclosing =
        List.of(
            new SiteVariables.Binding("order", "outer"),
            new SiteVariables.Binding("index", "outer"),
            new SiteVariables.Binding("err", "t"));
    List<SiteVariables.Binding> ownFor =
        List.of(
            new SiteVariables.Binding("item", "inner"),
            new SiteVariables.Binding("index", "inner"));

    SiteVariables.Result result =
        SiteVariables.resolve(SiteVariables.ScopeKind.FOR_WHILE, enclosing, ownFor);

    assertThat(result.errors()).isEmpty();
    assertThat(result.variables()).containsExactly("context", "order", "index", "err", "item");
  }

  @Test
  void givenCatchConditionWithOuterScope_whenResolvingVariables_thenIncludesOnlyContextAndError() {
    List<SiteVariables.Binding> enclosing =
        List.of(
            new SiteVariables.Binding("order", "outer"),
            new SiteVariables.Binding("index", "outer"));
    List<SiteVariables.Binding> catchAs = List.of(new SiteVariables.Binding("err", "t"));

    SiteVariables.Result result =
        SiteVariables.resolve(SiteVariables.ScopeKind.CATCH_CONDITION, enclosing, catchAs);

    assertThat(result.errors()).isEmpty();
    assertThat(result.variables()).containsExactly("context", "err");
  }

  @Test
  void givenStepSiteInLoopScope_whenResolvingVariables_thenIncludesEnclosingScopeWithoutContext() {
    List<SiteVariables.Binding> enclosing =
        List.of(new SiteVariables.Binding("line", "loop"), new SiteVariables.Binding("n", "loop"));

    SiteVariables.Result result =
        SiteVariables.resolve(SiteVariables.ScopeKind.SCOPE_ONLY, enclosing, List.of());

    assertThat(result.errors()).isEmpty();
    assertThat(result.variables()).containsExactly("line", "n");
  }

  @Test
  void givenEventBoundSite_whenResolvingVariables_thenDeclaresNoVariables() {
    List<SiteVariables.Binding> enclosing = List.of(new SiteVariables.Binding("item", "loop"));

    SiteVariables.Result result =
        SiteVariables.resolve(SiteVariables.ScopeKind.NONE, enclosing, List.of());

    assertThat(result.errors()).isEmpty();
    assertThat(result.variables()).isEmpty();
  }

  @Test
  void givenLoopVariableNamedContext_whenResolvingVariables_thenDeduplicatesContext() {
    List<SiteVariables.Binding> enclosing =
        List.of(
            new SiteVariables.Binding("context", "loop"),
            new SiteVariables.Binding("index", "loop"));

    SiteVariables.Result result =
        SiteVariables.resolve(SiteVariables.ScopeKind.WITH_CONTEXT, enclosing, List.of());

    assertThat(result.errors()).isEmpty();
    assertThat(result.variables()).containsExactly("context", "index");
  }

  @ParameterizedTest
  @ValueSource(strings = {"my-item", "1item", "a.b", "", "secrets", "ENV", "__loc__"})
  void givenRefusedVariableName_whenResolvingVariables_thenRejectsNamingVariableAndTask(
      String badName) {
    List<SiteVariables.Binding> own = List.of(new SiteVariables.Binding(badName, "scan"));

    SiteVariables.Result result =
        SiteVariables.resolve(SiteVariables.ScopeKind.FOR_WHILE, List.of(), own);

    assertThat(result.errors())
        .hasSize(1)
        .first()
        .asString()
        .contains("'" + badName + "'")
        .contains("scan");
  }
}
