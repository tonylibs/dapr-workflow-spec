package io.dws.controller.k8s;

/** Another workflow owns a function's Service, or another version replaced it mid-deploy. */
public class ExpressionFunctionConflictException extends RuntimeException {

  public ExpressionFunctionConflictException(String message) {
    super(message);
  }
}
