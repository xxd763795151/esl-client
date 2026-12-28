package io.github.xxd763795151.esl.exception;

/**
 * FreeSWITCH rejected a command, or the client rejected it before sending because event filters
 * would prevent it from receiving the result.
 */
public class CommandFailedException extends EslException {

    private final String command;
    private final String reply;

    public CommandFailedException(String command, String reply) {
        super("'" + command + "' failed: " + reply);
        this.command = command;
        this.reply = reply;
    }

    /** The command as sent (secrets masked). */
    public String command() {
        return command;
    }

    /** The error text returned by FreeSWITCH or the reason for a local rejection. */
    public String reply() {
        return reply;
    }
}
