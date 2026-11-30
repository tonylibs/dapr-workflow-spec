package io.dws.controller.compile.jq;

import io.dws.controller.compile.jq.JqLexer.Token;
import io.dws.controller.compile.jq.JqLexer.TokenKind;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import lombok.experimental.UtilityClass;

/**
 * Scans a final jq expression for {@code $secrets} uses using {@link JqLexer} (design §D7).
 *
 * <p>Accepts only static forms matching {@code dws-jq}: {@code $secrets.name}, {@code
 * $secrets."name"}, {@code $secrets["name"]} and {@code $secrets.["name"]}, with the whitespace
 * gojq allows. Rejects every other use (naming the form) and any secret named {@code bulk}.
 */
@UtilityClass
class SecretScanner {

  private static final String SECRETS_VAR = "$secrets";
  private static final String RESERVED_BULK = "bulk";

  record Result(SortedSet<String> secrets, List<String> errors) {}

  static Result scan(String expression) {
    List<Token> tokens = JqLexer.lex(expression).tokens();
    SortedSet<String> secrets = new TreeSet<>();
    List<String> errors = new ArrayList<>();

    for (int i = 0; i < tokens.size(); i++) {
      Token token = tokens.get(i);
      if (token.kind() != TokenKind.VARIABLE || !SECRETS_VAR.equals(token.text())) {
        continue;
      }

      if (i + 1 < tokens.size() && tokens.get(i + 1).isPunctuation(".")) {
        i = handleDotAccess(expression, tokens, i, secrets, errors);
        continue;
      }

      if (i + 1 < tokens.size() && tokens.get(i + 1).isPunctuation("[")) {
        i = handleBracketAccess(expression, tokens, i, i + 1, secrets, errors);
        continue;
      }

      errors.add(nonStaticMessage(describeBareOrBindingForm(tokens, i)));
    }

    return new Result(Collections.unmodifiableSortedSet(secrets), List.copyOf(errors));
  }

  /**
   * {@code $secrets.} followed by an identifier touching the dot, a plain string literal, or a
   * {@code [...]} index. gojq parses {@code $secrets . "a"} and {@code $secrets.["a"]} to the same
   * AST as {@code $secrets."a"} and {@code $secrets["a"]}, so {@code dws-jq} accepts them and so
   * must this scanner; {@code $secrets. a} is a gojq parse error and stays rejected.
   */
  private static int handleDotAccess(
      String source,
      List<Token> tokens,
      int varIndex,
      SortedSet<String> secrets,
      List<String> errors) {
    int dotIndex = varIndex + 1;
    Token dot = tokens.get(dotIndex);
    if (dotIndex + 1 >= tokens.size()) {
      errors.add(nonStaticMessage(source.substring(tokens.get(varIndex).start(), dot.end())));
      return dotIndex;
    }

    Token target = tokens.get(dotIndex + 1);
    if (target.kind() == TokenKind.IDENT && target.start() == dot.end()) {
      recordSecret(target.text(), secrets, errors);
      return dotIndex + 1;
    }
    if (target.kind() == TokenKind.STRING) {
      recordSecret(target.decodedString(), secrets, errors);
      return dotIndex + 1;
    }
    if (target.isPunctuation("[")) {
      return handleBracketAccess(source, tokens, varIndex, dotIndex + 1, secrets, errors);
    }
    int formEnd = target.kind() == TokenKind.IDENT ? dot.end() : target.end();
    errors.add(nonStaticMessage(source.substring(tokens.get(varIndex).start(), formEnd)));
    return dotIndex;
  }

  /** {@code [} at {@code openIndex}, then a plain string literal, then {@code ]}. */
  private static int handleBracketAccess(
      String source,
      List<Token> tokens,
      int varIndex,
      int openIndex,
      SortedSet<String> secrets,
      List<String> errors) {
    if (openIndex + 2 < tokens.size()
        && tokens.get(openIndex + 1).kind() == TokenKind.STRING
        && tokens.get(openIndex + 2).isPunctuation("]")) {
      recordSecret(tokens.get(openIndex + 1).decodedString(), secrets, errors);
      return openIndex + 2;
    }

    int closeIndex = findMatchingBracket(tokens, openIndex);
    int endOffset = closeIndex >= 0 ? tokens.get(closeIndex).end() : tokens.get(openIndex).end();
    String form = source.substring(tokens.get(varIndex).start(), endOffset);
    errors.add(nonStaticMessage(form));
    return openIndex;
  }

  private static int findMatchingBracket(List<Token> tokens, int openIndex) {
    int depth = 0;
    for (int j = openIndex; j < tokens.size(); j++) {
      Token t = tokens.get(j);
      if (t.isPunctuation("[")) {
        depth++;
      } else if (t.isPunctuation("]")) {
        depth--;
        if (depth == 0) {
          return j;
        }
      }
    }
    return -1;
  }

  private static String describeBareOrBindingForm(List<Token> tokens, int index) {
    if (index > 0 && tokens.get(index - 1).isIdent("as")) {
      return "$secrets as a binding";
    }
    if (isInsideDefParams(tokens, index)) {
      return "$secrets as a function parameter";
    }
    if (isObjectShorthand(tokens, index)) {
      return "{$secrets}";
    }
    return "bare $secrets";
  }

  private static boolean isInsideDefParams(List<Token> tokens, int index) {
    int j = index - 1;
    while (j >= 0) {
      Token t = tokens.get(j);
      if (t.isPunctuation("(")) {
        return j >= 2
            && tokens.get(j - 1).kind() == TokenKind.IDENT
            && tokens.get(j - 2).isIdent("def");
      }
      if (t.isPunctuation(";")
          || t.isPunctuation(",")
          || t.kind() == TokenKind.IDENT
          || t.kind() == TokenKind.VARIABLE) {
        j--;
        continue;
      }
      return false;
    }
    return false;
  }

  private static boolean isObjectShorthand(List<Token> tokens, int index) {
    if (index <= 0 || index + 1 >= tokens.size()) {
      return false;
    }
    Token prev = tokens.get(index - 1);
    Token next = tokens.get(index + 1);
    boolean leftOk = prev.isPunctuation("{") || prev.isPunctuation(",");
    boolean rightOk = next.isPunctuation("}") || next.isPunctuation(",") || next.isPunctuation(":");
    return leftOk && rightOk;
  }

  private static void recordSecret(String name, SortedSet<String> secrets, List<String> errors) {
    if (RESERVED_BULK.equals(name)) {
      errors.add(
          "secret name 'bulk' is reserved because GET /v1.0/secrets/{store}/bulk is Dapr's bulk"
              + " route");
      return;
    }
    secrets.add(name);
  }

  private static String nonStaticMessage(String form) {
    return "only static $secrets access is allowed ($secrets.<name> or $secrets[\"<name>\"]); found "
        + form;
  }
}
