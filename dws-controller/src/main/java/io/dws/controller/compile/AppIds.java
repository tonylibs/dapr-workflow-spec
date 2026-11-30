package io.dws.controller.compile;

import java.util.regex.Pattern;
import lombok.experimental.UtilityClass;

/**
 * Derives a sanitized DNS-1123 Dapr app ID from a dotted/camelCase identifier (ADR 0001).
 *
 * <p>Shared by v2 compiled nodes ({@code NodeNaming}) and compiled jq expression sites ({@code
 * io.dws.controller.compile.jq}), so both namespaces apply the exact same sanitization and label
 * checks.
 */
@UtilityClass
public class AppIds {

  public static final int DNS_1123_LABEL_MAX = 63;

  /**
   * The single-node definition schema's own {@code nodeId} pattern. {@link Names#kebab} splits on
   * {@link Character#isLetterOrDigit}, which admits non-ASCII letters, so a task named {@code
   * naiveStep} with a diaeresis sanitizes to an app ID Kubernetes and the schema both reject. v1
   * shares {@code Names.kebab}, so the check belongs here rather than there.
   */
  private static final Pattern DNS_1123_LABEL = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");

  /**
   * Sanitizes {@code id} with {@link Names#kebab} and enforces DNS-1123 label validity (ASCII
   * lowercase alphanumerics and dashes, 1..63 characters).
   *
   * @param id pre-sanitized identifier
   * @param subject human-readable subject prepended verbatim to any {@link CompilationException}
   * @param nameRule caller-specific hint appended verbatim when the result is not a DNS-1123 label
   *     (which names the user must change, and how)
   * @return the sanitized DNS-1123 app ID
   */
  public static String derive(String id, String subject, String nameRule) {
    String appId = Names.kebab(id);
    if (appId.isEmpty()) {
      throw new CompilationException(
          subject
              + " produces an empty app ID; DNS-1123 labels must contain at least one "
              + "alphanumeric character");
    }
    if (!DNS_1123_LABEL.matcher(appId).matches()) {
      throw new CompilationException(
          subject
              + " derives the app ID '"
              + appId
              + "', which is not a DNS-1123 label; "
              + nameRule);
    }
    if (appId.length() > DNS_1123_LABEL_MAX) {
      throw new CompilationException(
          subject
              + " derives the app ID '"
              + appId
              + "' ("
              + appId.length()
              + " characters), which exceeds the "
              + DNS_1123_LABEL_MAX
              + "-character DNS-1123 label limit");
    }
    return appId;
  }
}
