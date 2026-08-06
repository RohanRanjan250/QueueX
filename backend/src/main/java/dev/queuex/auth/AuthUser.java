package dev.queuex.auth;

/** The authenticated caller, injected into controller methods. */
public record AuthUser(long id) {}
