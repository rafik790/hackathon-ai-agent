package com.hackathon.agent.ai.reliability.tool;

/** The tool ran but could not read what was asked for; the message is shown to the model and the user. */
public class ReliabilityToolException extends RuntimeException {

    public ReliabilityToolException(String message) {
        super(message);
    }
}
