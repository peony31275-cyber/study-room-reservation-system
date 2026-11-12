package com.studyroom.room;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * No two seats of the annotated {@link CreateSeatsRequest} have the same label. Every repetition is
 * reported on its own entry, such as {@code seats[3].label}, naming the earlier entry it repeats.
 */
@Documented
@Constraint(validatedBy = DistinctSeatLabelsValidator.class)
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.PARAMETER, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
public @interface DistinctSeatLabels {

    String message() default "must not repeat a label";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
