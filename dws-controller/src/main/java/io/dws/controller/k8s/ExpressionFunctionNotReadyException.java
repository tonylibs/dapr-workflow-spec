package io.dws.controller.k8s;

/** A version's expression functions did not all become ready. */
public class ExpressionFunctionNotReadyException extends RuntimeException {

  private final boolean timedOut;

  private ExpressionFunctionNotReadyException(String message, boolean timedOut) {
    super(message);
    this.timedOut = timedOut;
  }

  /** At least one function cannot start, or must not be started as configured. */
  public static ExpressionFunctionNotReadyException failed(String message) {
    return new ExpressionFunctionNotReadyException(message, false);
  }

  /** The time ran out with at least one function still not ready. */
  public static ExpressionFunctionNotReadyException timedOut(String message) {
    return new ExpressionFunctionNotReadyException(message, true);
  }

  public boolean isTimedOut() {
    return timedOut;
  }
}
