package io.dws.controller.api;

import io.dws.controller.k8s.ExpressionFunctionConflictException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** A function's Service belongs to another workflow or was replaced by another deploy: 409. */
@Provider
public class ExpressionFunctionConflictExceptionMapper
    implements ExceptionMapper<ExpressionFunctionConflictException> {

  @Override
  public Response toResponse(ExpressionFunctionConflictException exception) {
    return Response.status(Response.Status.CONFLICT)
        .type(MediaType.APPLICATION_JSON)
        .entity(ErrorResponse.of(exception.getMessage()))
        .build();
  }
}
