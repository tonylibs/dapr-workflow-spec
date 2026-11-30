package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class JqLexerTest {

  @Test
  void givenJqExpression_whenLexing_thenEmitsVariablesIdentifiersPunctuationAndStrings() {
    JqLexer.Result result = JqLexer.lex("$secrets.apiKey + $item[\"x\"]");

    assertThat(result.endsInComment()).isFalse();
    assertThat(result.tokens())
        .extracting(JqLexer.Token::kind, JqLexer.Token::text)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(JqLexer.TokenKind.VARIABLE, "$secrets"),
            org.assertj.core.groups.Tuple.tuple(JqLexer.TokenKind.PUNCTUATION, "."),
            org.assertj.core.groups.Tuple.tuple(JqLexer.TokenKind.IDENT, "apiKey"),
            org.assertj.core.groups.Tuple.tuple(JqLexer.TokenKind.PUNCTUATION, "+"),
            org.assertj.core.groups.Tuple.tuple(JqLexer.TokenKind.VARIABLE, "$item"),
            org.assertj.core.groups.Tuple.tuple(JqLexer.TokenKind.PUNCTUATION, "["),
            org.assertj.core.groups.Tuple.tuple(JqLexer.TokenKind.STRING, "\"x\""),
            org.assertj.core.groups.Tuple.tuple(JqLexer.TokenKind.PUNCTUATION, "]"));
    assertThat(result.tokens().get(6).decodedString()).isEqualTo("x");
  }

  @Test
  void givenEscapedStringLiteral_whenLexing_thenDecodesEscapesAndSurrogatePairs() {
    JqLexer.Result result = JqLexer.lex("\"a\\\"b\\\\c\\/d\\n\\t\\u0041\\uD83D\\uDE00\"");

    assertThat(result.tokens()).hasSize(1);
    assertThat(result.tokens().get(0).kind()).isEqualTo(JqLexer.TokenKind.STRING);
    assertThat(result.tokens().get(0).decodedString()).isEqualTo("a\"b\\c/d\n\tA\uD83D\uDE00");
  }

  @Test
  void givenNestedStringInterpolation_whenLexing_thenDescendsIntoInterpolatedTokens() {
    JqLexer.Result result = JqLexer.lex("\"Bearer \\($secrets.\"token\" + \"(\\($x))\")\"");

    List<String> variables =
        result.tokens().stream()
            .filter(t -> t.kind() == JqLexer.TokenKind.VARIABLE)
            .map(JqLexer.Token::text)
            .toList();
    assertThat(variables).containsExactly("$secrets", "$x");
    assertThat(result.tokens())
        .anySatisfy(
            t -> {
              assertThat(t.kind()).isEqualTo(JqLexer.TokenKind.STRING);
              assertThat(t.decodedString()).isEqualTo("token");
            });
    assertThat(result.tokens().get(0).kind()).isEqualTo(JqLexer.TokenKind.INTERPOLATED_STRING);
  }

  @Test
  void givenJqComments_whenLexing_thenSkipsCommentsAndTracksTrailingCommentFlag() {
    JqLexer.Result trailing = JqLexer.lex(".a # $secrets.ignored");
    assertThat(trailing.endsInComment()).isTrue();
    assertThat(trailing.tokens()).extracting(JqLexer.Token::text).containsExactly(".", "a");

    JqLexer.Result terminated = JqLexer.lex(".a # first\n + .b");
    assertThat(terminated.endsInComment()).isFalse();
    assertThat(terminated.tokens())
        .extracting(JqLexer.Token::text)
        .containsExactly(".", "a", "+", ".", "b");

    JqLexer.Result terminatedAtEofNewline = JqLexer.lex(".a # comment\n");
    assertThat(terminatedAtEofNewline.endsInComment()).isFalse();

    JqLexer.Result hashInString = JqLexer.lex("\"# not a comment\"");
    assertThat(hashInString.endsInComment()).isFalse();
    assertThat(hashInString.tokens()).hasSize(1);
    assertThat(hashInString.tokens().get(0).decodedString()).isEqualTo("# not a comment");
  }

  @Test
  void givenSecretsPrefixVariables_whenLexing_thenKeepsFullVariableNamesIntact() {
    JqLexer.Result result = JqLexer.lex("$secretsX + $secrets_1");

    assertThat(result.tokens())
        .filteredOn(t -> t.kind() == JqLexer.TokenKind.VARIABLE)
        .extracting(JqLexer.Token::text)
        .containsExactly("$secretsX", "$secrets_1");
  }
}
