package com.hackathon.agent.reliability.tool;

import com.hackathon.agent.investigation.tool.AgentTool;
import com.hackathon.agent.investigation.tool.AgentToolException;
import com.hackathon.agent.reliability.model.ReliabilityModel.RunReference;
import java.util.List;
import java.util.function.BiFunction;

/**
 * Offers an existing read-only investigation tool (Kubernetes/Tekton) to the reliability agent under its own name and
 * argument names. The investigation tool does the work; nothing is duplicated.
 *
 * @param argument   name of the argument that becomes the investigation tool's resource name
 * @param references runs the result refers to, looked up in the database by name and namespace
 */
public record KubernetesToolAdapter(String name, String description, String activity, AgentTool delegate, String argument,
                                    String argumentDescription, boolean sensitiveOutput,
                                    BiFunction<String, String, List<RunReference>> references) implements ReliabilityTool {

    @Override
    public List<Parameter> parameters() {
        return List.of(Parameter.name(argument, argumentDescription, true), Parameter.namespace(true));
    }

    @Override
    public Result execute(Arguments arguments) {
        String resource = arguments.string(argument);
        String namespace = arguments.string("namespace");
        try {
            return new Result(delegate.execute(new AgentTool.ToolArguments(resource, namespace)), references.apply(resource, namespace));
        } catch (AgentToolException e) {
            throw new ReliabilityToolException(e.getMessage());
        }
    }
}
