package com.studyroom.room;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The annotated {@link OpeningHours} must be usable as a room's daily hours: both times whole
 * minutes, and the closing time after the opening time on the same day (opening hours never cross
 * midnight). Each violation is reported on the time it concerns, {@code opensAt} or
 * {@code closesAt}. Missing times are left to {@code @NotNull}.
 */
@Documented
@Constraint(validatedBy = OpeningHoursValidator.class)
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.PARAMETER, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidOpeningHours {

    String message() default "must be valid opening hours";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
