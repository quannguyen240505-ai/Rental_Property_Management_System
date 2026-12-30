package com.rental.ai;

import org.springframework.http.HttpStatus;

final class AiException extends RuntimeException {
    final HttpStatus status;
    final String code;

    AiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }
}
