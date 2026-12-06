package com.hackathon.agent.tool.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** One of the monitored namespaces ({@code monitoring.namespaces}). Null is valid; add @NotNull when required. */
@Constraint(validatedBy = MonitoredNamespaceValidator.class)
@Target({ElementType.PARAMETER, ElementType.FIELD, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface MonitoredNamespace {

    String message() default "is not a monitored namespace";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
