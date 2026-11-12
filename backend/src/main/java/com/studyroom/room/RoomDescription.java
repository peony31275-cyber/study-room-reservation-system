package com.studyroom.room;

import static com.studyroom.room.RoomInputRules.DESCRIPTION_MAX_LENGTH;
import static com.studyroom.room.RoomInputRules.DESCRIPTION_TOO_LONG;
import static com.studyroom.room.RoomInputRules.MULTI_LINE;
import static com.studyroom.room.RoomInputRules.MULTI_LINE_MESSAGE;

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
 * A room description, trimmed: at most 500 characters; line breaks are allowed, other control
 * characters aren't. {@code null} and empty pass: an empty description is none. Composed, like
 * {@link RoomCode}, so creating and changing a room share one definition.
 */
@Documented
@Size(max = DESCRIPTION_MAX_LENGTH, message = DESCRIPTION_TOO_LONG)
@Pattern(regexp = MULTI_LINE, message = MULTI_LINE_MESSAGE)
@Constraint(validatedBy = {})
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RoomDescription {

    String message() default "must be a valid room description";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
