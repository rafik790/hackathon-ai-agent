package com.hackathon.agent.tool.validation;

import com.hackathon.agent.config.MonitoringProperties;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The checks behind {@link KubernetesName} and {@link MonitoredNamespace}, for code that validates a request instead
 * of a tool call (an investigation target, for example). Tools use the annotations; both share these rules and
 * messages.
 */
public final class KubernetesTargets {

    private static final Pattern NAME = Pattern.compile(KubernetesName.PATTERN);
    static final int MAX_NAME = 253;

    private KubernetesTargets() {
    }

    /** @return why the value is not a Kubernetes object name, or empty */
    public static Optional<String> nameError(String field, String value) {
        return value != null && value.length() <= MAX_NAME && NAME.matcher(value).matches() ? Optional.empty()
                : Optional.of(field + " must be a Kubernetes object name (lower case letters, digits, '-' and '.')");
    }

    /** @return why the namespace may not be read, or empty */
    public static Optional<String> namespaceError(MonitoringProperties monitoring, String namespace) {
        if (namespace != null && monitoring.namespaces().contains(namespace)) {
            return Optional.empty();
        }
        String shown = namespace == null || namespace.length() <= 63 ? namespace : namespace.substring(0, 63) + "...";
        return Optional.of("namespace " + shown + " is not monitored; allowed: " + String.join(", ", monitoring.namespaces()));
    }
}
