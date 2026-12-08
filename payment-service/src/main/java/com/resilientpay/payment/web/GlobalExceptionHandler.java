package com.resilientpay.payment.web;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.resilientpay.payment.service.ActivePaymentExistsException;
import com.resilientpay.payment.service.DuplicateOrderException;
import com.resilientpay.payment.service.ForbiddenException;
import com.resilientpay.payment.service.GatewayUnavailableException;
import com.resilientpay.payment.service.InsufficientStoreStockException;
import com.resilientpay.payment.service.InvalidOrderException;
import com.resilientpay.payment.service.InvalidTransitionException;
import com.resilientpay.payment.service.OrderCreationInProgressException;
import com.resilientpay.payment.service.RefundCooldownException;
import com.resilientpay.payment.service.OrderNotFoundException;
import com.resilientpay.payment.service.OverRefundException;
import com.resilientpay.payment.security.ReplayRejectedException;
import com.resilientpay.payment.security.SignatureVerificationException;
import com.resilientpay.payment.service.PaymentPipeline;
import com.resilientpay.payment.service.UnauthorizedException;
import com.resilientpay.payment.webhook.UnknownWebhookChannelException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Maps application exceptions to the documented HTTP error envelope.
 *
 * <p>No handler returns a stack trace, SQL, token, signature, or internal identifier.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(UnauthorizedException.class)
    ResponseEntity<ApiError> unauthorized(
            UnauthorizedException ex, HttpServletRequest request) {
        return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", ex.getMessage(), null, request);
    }

    @ExceptionHandler(SignatureVerificationException.class)
    ResponseEntity<ApiError> signatureInvalid(
            SignatureVerificationException ex, HttpServletRequest request) {
        return error(HttpStatus.UNAUTHORIZED, "SIGNATURE_INVALID", ex.getMessage(), null, request);
    }

    @ExceptionHandler(ReplayRejectedException.class)
    ResponseEntity<ApiError> replayRejected(
            ReplayRejectedException ex, HttpServletRequest request) {
        return error(HttpStatus.UNAUTHORIZED, "REPLAY_REJECTED", ex.getMessage(), null, request);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<ApiError> missingHeader(
            MissingRequestHeaderException ex, HttpServletRequest request) {
        return error(
                HttpStatus.UNAUTHORIZED,
                "UNAUTHORIZED",
                "Missing required header: " + ex.getHeaderName(),
                null,
                request);
    }

    @ExceptionHandler(ForbiddenException.class)
    ResponseEntity<ApiError> forbidden(ForbiddenException ex, HttpServletRequest request) {
        return error(HttpStatus.FORBIDDEN, "FORBIDDEN", ex.getMessage(), null, request);
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    ResponseEntity<ApiError> noHandler(Exception ex, HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Resource not found", null, request);
    }

    @ExceptionHandler(UnknownWebhookChannelException.class)
    ResponseEntity<ApiError> unknownWebhookChannel(
            UnknownWebhookChannelException ex, HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage(), null, request);
    }

    @ExceptionHandler(OrderNotFoundException.class)
    ResponseEntity<ApiError> notFound(OrderNotFoundException ex, HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage(), null, request);
    }

    @ExceptionHandler(ActivePaymentExistsException.class)
    ResponseEntity<ApiError> activePayment(
            ActivePaymentExistsException ex, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "ACTIVE_PAYMENT_EXISTS", ex.getMessage(), null, request);
    }

    @ExceptionHandler(DuplicateOrderException.class)
    ResponseEntity<ApiError> duplicateOrder(
            DuplicateOrderException ex, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "DUPLICATE_ORDER", ex.getMessage(), null, request);
    }

    @ExceptionHandler({
        OrderCreationInProgressException.class,
        PaymentPipeline.RetryablePipelineException.class
    })
    ResponseEntity<ApiError> versionConflict(RuntimeException ex, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "VERSION_CONFLICT", ex.getMessage(), null, request);
    }

    @ExceptionHandler(InvalidTransitionException.class)
    ResponseEntity<ApiError> invalidTransition(
            InvalidTransitionException ex, HttpServletRequest request) {
        return error(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "INVALID_TRANSITION",
                ex.getMessage(),
                null,
                request);
    }

    @ExceptionHandler(RefundCooldownException.class)
    ResponseEntity<ApiError> refundCooldown(
            RefundCooldownException ex, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "REFUND_COOLDOWN", ex.getMessage(), null, request);
    }

    @ExceptionHandler(OverRefundException.class)
    ResponseEntity<ApiError> overRefund(OverRefundException ex, HttpServletRequest request) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, "OVER_REFUND", ex.getMessage(), null, request);
    }

    @ExceptionHandler(InsufficientStoreStockException.class)
    ResponseEntity<ApiError> insufficientStock(
            InsufficientStoreStockException ex, HttpServletRequest request) {
        return error(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "INSUFFICIENT_STORE_STOCK",
                ex.getMessage(),
                null,
                request);
    }

    @ExceptionHandler(GatewayUnavailableException.class)
    ResponseEntity<ApiError> gatewayUnavailable(
            GatewayUnavailableException ex, HttpServletRequest request) {
        return error(
                HttpStatus.SERVICE_UNAVAILABLE,
                "GATEWAY_UNAVAILABLE",
                ex.getMessage(),
                null,
                request);
    }

    @ExceptionHandler(InvalidOrderException.class)
    ResponseEntity<ApiError> invalidOrder(InvalidOrderException ex, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", ex.getMessage(), null, request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> validation(
            MethodArgumentNotValidException ex, HttpServletRequest request) {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            fields.put(fieldError.getField(), fieldError.getDefaultMessage());
        }
        return error(
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR",
                "Request validation failed",
                Map.of("fields", fields),
                request);
    }

    @ExceptionHandler(MalformedJsonException.class)
    ResponseEntity<ApiError> malformedJson(
            MalformedJsonException ex, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "MALFORMED_JSON", "Malformed JSON body", null, request);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> unreadable(
            HttpMessageNotReadableException ex, HttpServletRequest request) {
        if (ex.getCause() instanceof UnrecognizedPropertyException unknown) {
            return error(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_ERROR",
                    "Unknown field: " + unknown.getPropertyName(),
                    null,
                    request);
        }
        return error(HttpStatus.BAD_REQUEST, "MALFORMED_JSON", "Malformed JSON body", null, request);
    }

    @ExceptionHandler({
        MissingServletRequestParameterException.class,
        MethodArgumentTypeMismatchException.class
    })
    ResponseEntity<ApiError> badRequest(Exception ex, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", ex.getMessage(), null, request);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiError> illegalArgument(
            IllegalArgumentException ex, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", ex.getMessage(), null, request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception ex, HttpServletRequest request) {
        log.error("Unhandled request failure", ex);
        return error(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "Unexpected failure",
                null,
                request);
    }

    private static ResponseEntity<ApiError> error(
            HttpStatus status,
            String code,
            String message,
            Map<String, Object> details,
            HttpServletRequest request) {
        String traceId = (String) request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE);
        return ResponseEntity.status(status).body(new ApiError(code, message, traceId, details));
    }
}
