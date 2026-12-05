package com.lwe.backend.world;

import org.springframework.http.HttpStatus;

/** Rule violation with the HTTP status the API should return. */
public class WorldRuleException extends RuntimeException {

    private final HttpStatus status;

    private WorldRuleException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    public static WorldRuleException badRequest(String message) {
        return new WorldRuleException(HttpStatus.BAD_REQUEST, message);
    }

    public static WorldRuleException notFound(String message) {
        return new WorldRuleException(HttpStatus.NOT_FOUND, message);
    }

    public static WorldRuleException unprocessable(String message) {
        return new WorldRuleException(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }

    public static WorldRuleException conflict(String message) {
        return new WorldRuleException(HttpStatus.CONFLICT, message);
    }
}
