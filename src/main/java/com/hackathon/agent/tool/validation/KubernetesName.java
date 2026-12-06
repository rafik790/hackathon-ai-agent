package com.hackathon.agent.tool.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.ReportAsSingleViolation;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A Kubernetes object name (RFC 1123 subdomain): lower case letters, digits, '-' and '.'. Null is valid. */
@Pattern(regexp = KubernetesName.PATTERN)
@Size(max = 253)
@ReportAsSingleViolation
@Constraint(validatedBy = {})
@Target({ElementType.PARAMETER, ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
public @interface KubernetesName {

    String PATTERN = "[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?";

    String message() default "must be a Kubernetes object name (lower case letters, digits, '-' and '.')";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
