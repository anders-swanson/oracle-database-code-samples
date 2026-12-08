package com.example.security.keycloak;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.dao.PermissionDeniedDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.sql.SQLException;

@RestControllerAdvice
class SalesAccessAdvice {

    @ExceptionHandler({InvalidDataAccessResourceUsageException.class, PermissionDeniedDataAccessException.class})
    void accessDenied(RuntimeException error, HttpServletResponse response) throws IOException {
        // Oracle can report an inaccessible table as missing.
        for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && (sql.getErrorCode() == 942 || sql.getErrorCode() == 1031)) {
                response.sendError(HttpStatus.FORBIDDEN.value());
                return;
            }
        }
        throw error;
    }
}
