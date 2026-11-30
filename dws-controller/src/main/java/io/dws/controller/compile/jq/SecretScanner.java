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
 * $secrets."name"} and {@code $secrets["name"]}. Rejects every other use (naming the form) and any
 * secret named {@code bulk}.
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
        i = handleBracketAccess(expression, tokens, i, secrets, errors);
        continue;
      }

      errors.add(nonStaticMessage(describeBareOrBindingForm(tokens, i)));
    }

    return new Result(Collections.unmodifiableSortedSet(secrets), List.copyOf(errors));
  }

  private static int handleDotAccess(
      String source,
      List<Token> tokens,
      int varIndex,
      SortedSet<String> secrets,
      List<String> errors) {
    Token dot = tokens.get(varIndex + 1);
    if (varIndex + 2 < tokens.size()) {
      Token target = tokens.get(varIndex + 2);
      if (target.start() == dot.end()) {
        if (target.kind() == TokenKind.IDENT) {
          recordSecret(target.text(), secrets, errors);
          return varIndex + 2;
        }
        if (target.kind() == TokenKind.STRING) {
          recordSecret(target.decodedString(), secrets, errors);
          return varIndex + 2;
        }
        errors.add(nonStaticMessage(source.substring(tokens.get(varIndex).start(), target.end())));
        return varIndex + 2;
      }
    }
    errors.add(nonStaticMessage(source.substring(tokens.get(varIndex).start(), dot.end())));
    return varIndex + 1;
  }

  private static int handleBracketAccess(
      String source,
      List<Token> tokens,
      int varIndex,
      SortedSet<String> secrets,
      List<String> errors) {
    if (varIndex + 3 < tokens.size()
        && tokens.get(varIndex + 2).kind() == TokenKind.STRING
        && tokens.get(varIndex + 3).isPunctuation("]")) {
      recordSecret(tokens.get(varIndex + 2).decodedString(), secrets, errors);
      return varIndex + 3;
    }

    int closeIndex = findMatchingBracket(tokens, varIndex + 1);
    int endOffset = closeIndex >= 0 ? tokens.get(closeIndex).end() : tokens.get(varIndex + 1).end();
    String form = source.substring(tokens.get(varIndex).start(), endOffset);
    errors.add(nonStaticMessage(form));
    return varIndex + 1;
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
