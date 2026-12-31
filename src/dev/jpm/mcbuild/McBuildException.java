package dev.jpm.mcbuild;

/**
 * A failure to show to the user without a stack trace.
 */
public final class McBuildException extends RuntimeException {
    /**
     * A failure with a message for the user.
     *
     * @param message what went wrong, and what to do about it
     */
    public McBuildException(String message) {
        super(message);
    }

    /**
     * A failure with a message for the user and its cause.
     *
     * @param message what went wrong
     * @param cause   why
     */
    public McBuildException(String message, Throwable cause) {
        super(message, cause);
    }
}
