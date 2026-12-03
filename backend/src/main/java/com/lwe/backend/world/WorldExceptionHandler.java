package com.lwe.backend.world;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps world rule violations and database constraint failures to HTTP problem responses. */
@RestControllerAdvice
public class WorldExceptionHandler {

    @ExceptionHandler(WorldRuleException.class)
    public ProblemDetail handleRule(WorldRuleException ex) {
        return ProblemDetail.forStatusAndDetail(ex.status(), ex.getMessage());
    }

    /** Backstop: database constraints (keys, checks, composite foreign keys) reject what the service did not. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleIntegrity(DataIntegrityViolationException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "Request conflicts with stored world data");
    }
}
