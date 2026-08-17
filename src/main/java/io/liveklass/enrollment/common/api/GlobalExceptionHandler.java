package io.liveklass.enrollment.common.api;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.transaction.CannotCreateTransactionException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ServiceException.class)
    ResponseEntity<ProblemDetail> handleServiceException(
            ServiceException exception,
            HttpServletRequest request
    ) {
        HttpStatus status = statusFor(exception.code());
        ProblemDetail problem = problem(status, exception.code(), exception.getMessage(), request);
        exception.extensions().forEach(problem::setProperty);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (exception.retryAfterSeconds() != null) {
            headers.set(HttpHeaders.RETRY_AFTER, exception.retryAfterSeconds().toString());
        }
        if (exception.code() == ErrorCode.WAITING_ROOM_UNAVAILABLE) {
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store, private");
            headers.set(HttpHeaders.VARY, HttpHeaders.COOKIE + ", " + HttpHeaders.ACCEPT);
        }
        return new ResponseEntity<>(problem, headers, status);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ProblemDetail> handleValidation(
            MethodArgumentNotValidException exception,
            HttpServletRequest request
    ) {
        List<Map<String, String>> violations = exception.getBindingResult().getFieldErrors().stream()
                .map(this::violation)
                .toList();
        ProblemDetail problem = problem(
                HttpStatus.BAD_REQUEST,
                ErrorCode.INVALID_REQUEST,
                "Request validation failed",
                request
        );
        problem.setProperty("violations", violations);
        return problemResponse(problem, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ProblemDetail> handleConstraintViolation(
            ConstraintViolationException exception,
            HttpServletRequest request
    ) {
        List<Map<String, String>> violations = exception.getConstraintViolations().stream()
                .map(violation -> Map.of(
                        "field", violation.getPropertyPath().toString(),
                        "message", violation.getMessage()
                ))
                .toList();
        ProblemDetail problem = problem(
                HttpStatus.BAD_REQUEST,
                ErrorCode.INVALID_REQUEST,
                "Request validation failed",
                request
        );
        problem.setProperty("violations", violations);
        return problemResponse(problem, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingRequestHeaderException.class
    })
    ResponseEntity<ProblemDetail> handleBadRequest(Exception exception, HttpServletRequest request) {
        return problemResponse(problem(
                HttpStatus.BAD_REQUEST,
                ErrorCode.INVALID_REQUEST,
                "Request syntax or value is invalid",
                request
        ), HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler({CannotAcquireLockException.class, PessimisticLockingFailureException.class})
    ResponseEntity<ProblemDetail> handleLockFailure(Exception exception, HttpServletRequest request) {
        ServiceException serviceException = new ServiceException(
                ErrorCode.CONCURRENCY_RETRY_REQUIRED,
                "The command could not acquire the required database lock",
                Map.of(),
                1
        );
        return handleServiceException(serviceException, request);
    }

    @ExceptionHandler({
            DataAccessResourceFailureException.class,
            CannotCreateTransactionException.class
    })
    ResponseEntity<ProblemDetail> handleDatabaseUnavailable(
            Exception exception,
            HttpServletRequest request
    ) {
        log.error("Database resource is unavailable, requestId={}", RequestIdFilter.from(request), exception);
        return handleServiceException(new ServiceException(
                ErrorCode.INVENTORY_UNAVAILABLE,
                "The database cannot safely decide the command result",
                Map.of(),
                1
        ), request);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ProblemDetail> handleNoResourceFound(
            NoResourceFoundException exception,
            HttpServletRequest request
    ) {
        return problemResponse(problem(
                HttpStatus.NOT_FOUND,
                ErrorCode.RESOURCE_NOT_FOUND,
                "No resource exists for this request path",
                request
        ), HttpStatus.NOT_FOUND);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ProblemDetail> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException exception,
            HttpServletRequest request
    ) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (exception.getSupportedHttpMethods() != null) {
            headers.setAllow(exception.getSupportedHttpMethods());
        }
        return new ResponseEntity<>(problem(
                HttpStatus.METHOD_NOT_ALLOWED,
                ErrorCode.METHOD_NOT_ALLOWED,
                "The request method is not supported for this resource",
                request
        ), headers, HttpStatus.METHOD_NOT_ALLOWED);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ProblemDetail> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException exception,
            HttpServletRequest request
    ) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (!exception.getSupportedMediaTypes().isEmpty()) {
            headers.setAccept(exception.getSupportedMediaTypes());
        }
        return new ResponseEntity<>(problem(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "The request media type is not supported",
                request
        ), headers, HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<ProblemDetail> handleNotAcceptable(
            HttpMediaTypeNotAcceptableException exception,
            HttpServletRequest request
    ) {
        return problemResponse(problem(
                HttpStatus.NOT_ACCEPTABLE,
                ErrorCode.NOT_ACCEPTABLE,
                "The requested response media type is not available",
                request
        ), HttpStatus.NOT_ACCEPTABLE);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handleUnexpected(Exception exception, HttpServletRequest request) {
        log.error("Unhandled request failure, requestId={}", RequestIdFilter.from(request), exception);
        return problemResponse(problem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                ErrorCode.INTERNAL_ERROR,
                "An unexpected error occurred",
                request
        ), HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private Map<String, String> violation(FieldError error) {
        return Map.of(
                "field", error.getField(),
                "message", error.getDefaultMessage() == null ? "invalid value" : error.getDefaultMessage()
        );
    }

    private ProblemDetail problem(
            HttpStatus status,
            ErrorCode code,
            String detail,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("urn:liveklass:problem:" + code.name().toLowerCase().replace('_', '-')));
        problem.setTitle(titleFor(code));
        problem.setInstance(URI.create(request.getRequestURI()));
        problem.setProperty("code", code.name());
        problem.setProperty("requestId", RequestIdFilter.from(request));
        return problem;
    }

    private ResponseEntity<ProblemDetail> problemResponse(ProblemDetail problem, HttpStatus status) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private HttpStatus statusFor(ErrorCode code) {
        return switch (code) {
            case INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
            case AUTHENTICATION_REQUIRED, INVALID_AUTHENTICATION -> HttpStatus.UNAUTHORIZED;
            case ACCESS_DENIED, NOT_CLASS_OWNER -> HttpStatus.FORBIDDEN;
            case CLASS_NOT_FOUND, ENROLLMENT_NOT_FOUND, RESOURCE_NOT_FOUND ->
                    HttpStatus.NOT_FOUND;
            case METHOD_NOT_ALLOWED -> HttpStatus.METHOD_NOT_ALLOWED;
            case NOT_ACCEPTABLE -> HttpStatus.NOT_ACCEPTABLE;
            case UNSUPPORTED_MEDIA_TYPE -> HttpStatus.UNSUPPORTED_MEDIA_TYPE;
            case INVALID_STATE, SOLD_OUT, RE_ENROLLMENT_NOT_SUPPORTED,
                    CANCELLATION_WINDOW_CLOSED, IDEMPOTENCY_KEY_REUSED ->
                    HttpStatus.CONFLICT;
            case HOLD_EXPIRED -> HttpStatus.UNPROCESSABLE_CONTENT;
            case CONCURRENCY_RETRY_REQUIRED, INVENTORY_UNAVAILABLE, WAITING_ROOM_UNAVAILABLE ->
                    HttpStatus.SERVICE_UNAVAILABLE;
            case INTERNAL_ERROR -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    private String titleFor(ErrorCode code) {
        return switch (code) {
            case INVALID_REQUEST -> "Invalid request";
            case AUTHENTICATION_REQUIRED -> "Authentication required";
            case INVALID_AUTHENTICATION -> "Invalid authentication";
            case ACCESS_DENIED, NOT_CLASS_OWNER -> "Access denied";
            case CLASS_NOT_FOUND -> "Class not found";
            case ENROLLMENT_NOT_FOUND -> "Enrollment not found";
            case RESOURCE_NOT_FOUND -> "Resource not found";
            case METHOD_NOT_ALLOWED -> "Method not allowed";
            case NOT_ACCEPTABLE -> "Not acceptable";
            case UNSUPPORTED_MEDIA_TYPE -> "Unsupported media type";
            case INVALID_STATE -> "Invalid state";
            case SOLD_OUT -> "Class sold out";
            case RE_ENROLLMENT_NOT_SUPPORTED -> "Re-enrollment not supported";
            case HOLD_EXPIRED -> "Enrollment hold expired";
            case CANCELLATION_WINDOW_CLOSED -> "Cancellation window closed";
            case IDEMPOTENCY_KEY_REUSED -> "Idempotency key reused";
            case CONCURRENCY_RETRY_REQUIRED -> "Retry required";
            case INVENTORY_UNAVAILABLE -> "Inventory unavailable";
            case WAITING_ROOM_UNAVAILABLE -> "Waiting room unavailable";
            case INTERNAL_ERROR -> "Internal server error";
        };
    }
}
