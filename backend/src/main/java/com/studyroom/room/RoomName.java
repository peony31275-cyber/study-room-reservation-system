package com.studyroom.room;

import static com.studyroom.room.RoomInputRules.NAME_LENGTH;
import static com.studyroom.room.RoomInputRules.NAME_MAX_LENGTH;
import static com.studyroom.room.RoomInputRules.SINGLE_LINE;
import static com.studyroom.room.RoomInputRules.SINGLE_LINE_MESSAGE;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A room name, trimmed: one line of 1 to 100 characters, without control characters. {@code null}
 * passes, as with {@link RoomCode}: creating a room adds {@code @NotNull}. Composed for the same
 * reason.
 */
@Documented
@Size(min = 1, max = NAME_MAX_LENGTH, message = NAME_LENGTH)
@Pattern(regexp = SINGLE_LINE, message = SINGLE_LINE_MESSAGE)
@Constraint(validatedBy = {})
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RoomName {

    String message() default "must be a valid room name";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
