package io.dws.controller.compile.jq;

import java.util.ArrayList;
import java.util.List;
import lombok.experimental.UtilityClass;

/**
 * Small jq-aware lexer for {@link SecretScanner} and {@link TemplateRewriter} (design §D7).
 *
 * <p>Skips string literals (decoding JSON escapes and descending into {@code \( ... )}
 * interpolations) and {@code #} comments, emits {@code $name} variables, identifiers, plain string
 * literals and single-character punctuation, and reports whether the source ends inside an
 * unterminated {@code #} comment.
 */
@UtilityClass
class JqLexer {

  enum TokenKind {
    VARIABLE,
    IDENT,
    STRING,
    INTERPOLATED_STRING,
    PUNCTUATION,
    OTHER
  }

  /**
   * One lexed token.
   *
   * @param decodedString the literal's value with escapes decoded; set for {@link TokenKind#STRING}
   *     tokens and {@code null} for every other kind
   */
  record Token(TokenKind kind, String text, String decodedString, int start, int end) {
    Token {
      if ((kind == TokenKind.STRING) != (decodedString != null)) {
        throw new IllegalArgumentException(
            "decodedString must be set exactly for STRING tokens, got " + kind);
      }
    }

    boolean isPunctuation(String symbol) {
      return kind == TokenKind.PUNCTUATION && text.equals(symbol);
    }

    boolean isIdent(String keyword) {
      return kind == TokenKind.IDENT && text.equals(keyword);
    }
  }

  record Result(List<Token> tokens, boolean endsInComment) {}

  static Result lex(String source) {
    Scanner scanner = new Scanner(source);
    scanner.scanTopLevel();
    return new Result(List.copyOf(scanner.tokens), scanner.endsInComment);
  }

  private static final class Scanner {
    private final String source;
    private final int length;
    private final List<Token> tokens = new ArrayList<>();
    private int pos;
    private boolean endsInComment;

    private Scanner(String source) {
      this.source = source == null ? "" : source;
      this.length = this.source.length();
    }

    private void scanTopLevel() {
      while (pos < length) {
        if (!scanOne()) {
          return;
        }
      }
    }

    /** Scans one token (or skips whitespace/comment). Returns false when EOF is reached. */
    private boolean scanOne() {
      skipWhitespace();
      if (pos >= length) {
        return false;
      }
      char c = source.charAt(pos);
      if (c == '#') {
        skipComment();
        return pos < length;
      }
      if (c == '"') {
        scanString();
        return true;
      }
      if (c == '$' && pos + 1 < length && isIdentStart(source.charAt(pos + 1))) {
        int start = pos;
        pos += 2;
        while (pos < length && isIdentPart(source.charAt(pos))) {
          pos++;
        }
        tokens.add(new Token(TokenKind.VARIABLE, source.substring(start, pos), null, start, pos));
        return true;
      }
      if (isIdentStart(c)) {
        int start = pos;
        pos++;
        while (pos < length && isIdentPart(source.charAt(pos))) {
          pos++;
        }
        tokens.add(new Token(TokenKind.IDENT, source.substring(start, pos), null, start, pos));
        return true;
      }
      if (c >= '0' && c <= '9') {
        int start = pos;
        pos++;
        while (pos < length && source.charAt(pos) >= '0' && source.charAt(pos) <= '9') {
          pos++;
        }
        tokens.add(new Token(TokenKind.OTHER, source.substring(start, pos), null, start, pos));
        return true;
      }
      int start = pos;
      pos++;
      tokens.add(new Token(TokenKind.PUNCTUATION, String.valueOf(c), null, start, pos));
      return true;
    }

    private void skipWhitespace() {
      while (pos < length && Character.isWhitespace(source.charAt(pos))) {
        pos++;
      }
    }

    private void skipComment() {
      while (pos < length) {
        char c = source.charAt(pos);
        pos++;
        if (c == '\n') {
          return;
        }
      }
      endsInComment = true;
    }

    private void scanString() {
      int start = pos;
      pos++; // opening quote
      StringBuilder decoded = new StringBuilder();
      boolean interpolated = false;
      while (pos < length) {
        char c = source.charAt(pos);
        if (c == '"') {
          pos++;
          if (!interpolated) {
            tokens.add(
                new Token(
                    TokenKind.STRING,
                    source.substring(start, pos),
                    decoded.toString(),
                    start,
                    pos));
          }
          return;
        }
        if (c == '\\') {
          if (pos + 1 >= length) {
            pos++;
            break;
          }
          char next = source.charAt(pos + 1);
          if (next == '(') {
            if (!interpolated) {
              interpolated = true;
              tokens.add(
                  new Token(
                      TokenKind.INTERPOLATED_STRING,
                      source.substring(start, pos + 2),
                      null,
                      start,
                      pos + 2));
            }
            pos += 2;
            scanInterpolation();
            continue;
          }
          pos += 2;
          decodeEscape(next, decoded);
          continue;
        }
        decoded.append(c);
        pos++;
      }
      if (!interpolated) {
        tokens.add(
            new Token(
                TokenKind.STRING, source.substring(start, pos), decoded.toString(), start, pos));
      }
    }

    private void scanInterpolation() {
      int parenDepth = 1;
      while (pos < length && parenDepth > 0) {
        skipWhitespace();
        if (pos >= length) {
          return;
        }
        char c = source.charAt(pos);
        if (c == '(') {
          tokens.add(new Token(TokenKind.PUNCTUATION, "(", null, pos, pos + 1));
          parenDepth++;
          pos++;
        } else if (c == ')') {
          parenDepth--;
          if (parenDepth > 0) {
            tokens.add(new Token(TokenKind.PUNCTUATION, ")", null, pos, pos + 1));
          }
          pos++;
        } else {
          scanOne();
        }
      }
    }

    private void decodeEscape(char escaped, StringBuilder out) {
      switch (escaped) {
        case '"' -> out.append('"');
        case '\\' -> out.append('\\');
        case '/' -> out.append('/');
        case 'b' -> out.append('\b');
        case 'f' -> out.append('\f');
        case 'n' -> out.append('\n');
        case 'r' -> out.append('\r');
        case 't' -> out.append('\t');
        case 'u' -> decodeUnicodeEscape(out);
        default -> out.append(escaped);
      }
    }

    private void decodeUnicodeEscape(StringBuilder out) {
      if (pos + 4 > length) {
        out.append('u');
        return;
      }
      int codeUnit = parseHex4(source, pos);
      if (codeUnit < 0) {
        out.append('u');
        return;
      }
      pos += 4;
      char ch = (char) codeUnit;
      if (Character.isHighSurrogate(ch)
          && pos + 6 <= length
          && source.charAt(pos) == '\\'
          && source.charAt(pos + 1) == 'u') {
        int low = parseHex4(source, pos + 2);
        if (low >= 0 && Character.isLowSurrogate((char) low)) {
          pos += 6;
          out.append(ch).append((char) low);
          return;
        }
      }
      out.append(ch);
    }

    private static int parseHex4(String s, int offset) {
      int value = 0;
      for (int i = 0; i < 4; i++) {
        int digit = Character.digit(s.charAt(offset + i), 16);
        if (digit < 0) {
          return -1;
        }
        value = (value << 4) | digit;
      }
      return value;
    }

    private static boolean isIdentStart(char c) {
      return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
      return isIdentStart(c) || (c >= '0' && c <= '9');
    }
  }
}
