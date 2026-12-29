package io.dws.controller.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.dws.controller.k8s.ExpressionFunctionConflictException;
import io.dws.controller.k8s.ExpressionFunctionNotReadyException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExpressionFunctionNotReadyExceptionMapperTest {

  private final ExpressionFunctionNotReadyExceptionMapper mapper =
      new ExpressionFunctionNotReadyExceptionMapper();

  @Test
  @DisplayName("a failed function is 422 with the message")
  void failedIsUnprocessable() {
    try (Response response =
        mapper.toResponse(ExpressionFunctionNotReadyException.failed("site broke"))) {
      assertThat(response.getStatus()).isEqualTo(422);
      assertThat(response.getEntity()).isEqualTo(ErrorResponse.of("site broke"));
    }
  }

  @Test
  @DisplayName("running out of time is 504")
  void timedOutIsGatewayTimeout() {
    try (Response response =
        mapper.toResponse(ExpressionFunctionNotReadyException.timedOut("too slow"))) {
      assertThat(response.getStatus()).isEqualTo(504);
    }
  }

  @Test
  @DisplayName("a conflict with another deploy or workflow is 409")
  void conflictIsConflict() {
    try (Response response =
        new ExpressionFunctionConflictExceptionMapper()
            .toResponse(new ExpressionFunctionConflictException("taken"))) {
      assertThat(response.getStatus()).isEqualTo(409);
      assertThat(response.getEntity()).isEqualTo(ErrorResponse.of("taken"));
    }
  }
}
