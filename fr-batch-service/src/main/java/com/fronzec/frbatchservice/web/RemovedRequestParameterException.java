/* 2026 */
package com.fronzec.frbatchservice.web;

/**
 * Thrown when a request sends a parameter that the endpoint no longer supports. Rejecting it,
 * instead of ignoring it, keeps a caller from assuming the parameter still had an effect. Maps to
 * HTTP 400 Bad Request in {@link GlobalExceptionHandler}.
 */
public class RemovedRequestParameterException extends RuntimeException {

    /**
     * Creates the exception with an operator-facing message.
     *
     * @param message which parameter was removed and what to do instead
     */
    public RemovedRequestParameterException(String message) {
        super(message);
    }
}
