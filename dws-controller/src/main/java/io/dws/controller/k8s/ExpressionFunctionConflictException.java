package io.dws.controller.k8s;

/**
 * A Knative Service name is taken: a function's by another owner or by a step, a step's by a
 * function; or another version replaced a function mid-deploy.
 */
public class ExpressionFunctionConflictException extends RuntimeException {

  public ExpressionFunctionConflictException(String message) {
    super(message);
  }
}
