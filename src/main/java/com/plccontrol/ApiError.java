package com.plccontrol;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.*;

class ApiError extends RuntimeException {
    final int status;
    final String code;
    private final Map<String, Object> context = new HashMap<>();
    private final Map<String, String> fields = new HashMap<>();

    static ApiError field(String name, String description) {
        var error = new ApiError(400, "INVALID_PARAMETERS", description);
        error.fields.put(name, description);
        return error;
    }

    ApiError with(String key, Object value) {
        context.put(key, value);
        return this;
    }

    Map<String, Object> context() {
        return context;
    }

    Map<String, String> fields() {
        return fields;
    }

    ApiError(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static ApiError unauthorized() {
        return new ApiError(401, "INVALID_CREDENTIALS", "请检查账号、密码或访问凭据");
    }
}

@RestControllerAdvice
class ApiErrors {
    private Map<String, Object> details(String code, String message) {
        return Map.of("code", code, "message", message, "requestId", UUID.randomUUID());
    }

    @ExceptionHandler(ApiError.class)
    ResponseEntity<?> business(ApiError error) {
        var body = new HashMap<>(details(error.code, error.getMessage()));
        body.putAll(error.context());
        if (!error.fields().isEmpty()) body.put("fields", error.fields());
        return ResponseEntity.status(error.status).body(body);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class})
    ResponseEntity<?> invalid(Exception error) {
        var body = new HashMap<>(details("INVALID_PARAMETERS", "请检查输入字段"));
        var fields = new HashMap<String, String>();
        if (error instanceof MethodArgumentNotValidException invalid) {
            invalid.getFieldErrors().forEach(field -> fields.put(field.getField(), field.getDefaultMessage()));
        } else if (error instanceof MethodArgumentTypeMismatchException mismatch) {
            fields.put(mismatch.getName(), "格式错误");
        } else {
            fields.put("body", "请求格式错误");
        }
        body.put("fields", fields);
        return ResponseEntity.badRequest().body(body);
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).body(details("TEMPORARILY_UNAVAILABLE", "数据库暂时不可用"));
    }
}
