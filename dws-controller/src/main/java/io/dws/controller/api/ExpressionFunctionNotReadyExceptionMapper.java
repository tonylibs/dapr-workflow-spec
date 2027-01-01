package io.dws.controller.api;

import io.dws.controller.k8s.ExpressionFunctionNotReadyException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** A function that cannot start is 422; running out of time waiting for one is 504. */
@Provider
public class ExpressionFunctionNotReadyExceptionMapper
    implements ExceptionMapper<ExpressionFunctionNotReadyException> {

  private static final int UNPROCESSABLE_ENTITY = 422;
  private static final int GATEWAY_TIMEOUT = 504;

  @Override
  public Response toResponse(ExpressionFunctionNotReadyException exception) {
    return Response.status(exception.isTimedOut() ? GATEWAY_TIMEOUT : UNPROCESSABLE_ENTITY)
        .type(MediaType.APPLICATION_JSON)
        .entity(ErrorResponse.of(exception.getMessage()))
        .build();
  }
}
