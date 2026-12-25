package com.example.orders.exception;

/** The AI assistant is switched off, or its model could not be reached or failed. Answered with 503. */
public class AiUnavailableException extends RuntimeException {

    public AiUnavailableException(String message) {
        super(message);
    }

    public AiUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
