package io.liveklass.enrollment.common.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;

class GlobalExceptionHandlerTest {

    @Test
    void mapsTransactionStartupFailureToRetryableServiceUnavailable() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST",
                "/api/v1/classes/42/enrollments"
        );
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "db-unavailable-test");

        ResponseEntity<ProblemDetail> response = handler.handleDatabaseUnavailable(
                new CannotCreateTransactionException("Could not acquire a JDBC connection"),
                request
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getProperties())
                .containsEntry("code", "INVENTORY_UNAVAILABLE")
                .containsEntry("requestId", "db-unavailable-test");
        assertThat(response.getBody().getInstance())
                .hasToString("/api/v1/classes/42/enrollments");
    }
}
