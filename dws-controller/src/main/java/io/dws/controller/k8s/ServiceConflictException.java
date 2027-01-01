package io.dws.controller.k8s;

/**
 * A Knative Service name is taken: by another workflow, by a Service the controller does not
 * manage, or by a step where a function is wanted and the reverse; or another version replaced a
 * function mid-deploy.
 */
public class ServiceConflictException extends RuntimeException {

  public ServiceConflictException(String message) {
    super(message);
  }
}
