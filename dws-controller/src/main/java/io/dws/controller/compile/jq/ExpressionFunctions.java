package io.dws.controller.compile.jq;

import io.dws.controller.compile.CompilationException;
import io.dws.controller.model.ExpressionCaller;
import io.dws.controller.model.ExpressionFunction;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import lombok.experimental.UtilityClass;

/**
 * Pure planning step shared by every caller of {@link ExpressionSiteFinder}: turns sites into the
 * version's expression functions, independent of the active compiler strategy.
 */
@UtilityClass
public class ExpressionFunctions {

  /**
   * @param sites the version's expression sites
   * @param callerOf the caller of each site; must not return null
   * @param declaredSecrets the names declared in {@code use.secrets}
   * @throws CompilationException listing every read of an undeclared secret
   */
  public static List<ExpressionFunction> plan(
      List<ExpressionSite> sites,
      Function<ExpressionSite, ExpressionCaller> callerOf,
      Set<String> declaredSecrets) {
    Objects.requireNonNull(sites, "sites");
    Objects.requireNonNull(callerOf, "callerOf");
    Objects.requireNonNull(declaredSecrets, "declaredSecrets");

    List<String> errors = new ArrayList<>();
    List<ExpressionFunction> functions = new ArrayList<>(sites.size());
    for (ExpressionSite site : sites) {
      for (String secret : site.secrets()) {
        if (!declaredSecrets.contains(secret)) {
          errors.add(
              site.subject()
                  + " reads $secrets name '"
                  + secret
                  + "', which is not declared in use.secrets");
        }
      }
      ExpressionCaller caller =
          Objects.requireNonNull(callerOf.apply(site), "no caller given for " + site.subject());
      functions.add(new ExpressionFunction(site, caller));
    }
    if (!errors.isEmpty()) {
      throw new CompilationException(errors);
    }
    return List.copyOf(functions);
  }
}
