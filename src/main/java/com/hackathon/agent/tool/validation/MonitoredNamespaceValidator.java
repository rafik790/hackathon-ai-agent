package com.hackathon.agent.tool.validation;

import com.hackathon.agent.config.MonitoringProperties;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/** Checks {@link MonitoredNamespace}; created by Spring's validator factory, which injects the monitoring settings. */
public class MonitoredNamespaceValidator implements ConstraintValidator<MonitoredNamespace, String> {

    private final MonitoringProperties monitoring;

    public MonitoredNamespaceValidator(MonitoringProperties monitoring) {
        this.monitoring = monitoring;
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }
        return KubernetesTargets.namespaceError(monitoring, value).map(error -> {
            context.disableDefaultConstraintViolation();
            // The value is the model's text: it is not interpreted as a message template.
            context.buildConstraintViolationWithTemplate(error.replaceAll("([{}$\\\\])", "\\\\$1")).addConstraintViolation();
            return false;
        }).orElse(true);
    }
}
