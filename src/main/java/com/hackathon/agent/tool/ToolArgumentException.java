package com.hackathon.agent.tool;

/**
 * The arguments of a tool call are invalid in a way a single parameter cannot express (e.g. a filter that does not
 * apply to the requested resource type). The call is refused, not failed; the message is shown to the model.
 */
public class ToolArgumentException extends RuntimeException {

    public ToolArgumentException(String message) {
        super(message);
    }
}
