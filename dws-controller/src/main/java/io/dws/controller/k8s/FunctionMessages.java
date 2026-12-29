package io.dws.controller.k8s;

import java.util.List;
import lombok.experimental.UtilityClass;

/** Bounds the per-function entries of a failure message. */
@UtilityClass
class FunctionMessages {

  static final int MAX_LISTED = 10;

  static String list(List<String> entries) {
    String listed = String.join("; ", entries.subList(0, Math.min(entries.size(), MAX_LISTED)));
    return entries.size() <= MAX_LISTED
        ? listed
        : listed + "; and " + (entries.size() - MAX_LISTED) + " more";
  }
}
