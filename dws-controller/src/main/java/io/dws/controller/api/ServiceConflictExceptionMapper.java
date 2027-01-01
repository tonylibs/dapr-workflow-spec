package io.dws.controller.api;

import io.dws.controller.k8s.ServiceConflictException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** A step's or function's Service belongs to someone else, or another deploy replaced it: 409. */
@Provider
public class ServiceConflictExceptionMapper implements ExceptionMapper<ServiceConflictException> {

  @Override
  public Response toResponse(ServiceConflictException exception) {
    return Response.status(Response.Status.CONFLICT)
        .type(MediaType.APPLICATION_JSON)
        .entity(ErrorResponse.of(exception.getMessage()))
        .build();
  }
}
