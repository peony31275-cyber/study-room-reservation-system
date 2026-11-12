package com.studyroom.room;

import static com.studyroom.room.RoomInputRules.CODE_FORMAT;
import static com.studyroom.room.RoomInputRules.CODE_LENGTH;
import static com.studyroom.room.RoomInputRules.CODE_MAX_LENGTH;
import static com.studyroom.room.RoomInputRules.IDENTIFIER;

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
 * A room code, normalized ({@link RoomInputRules#normalizeIdentifier}): 1 to 20 letters and digits,
 * with single hyphens between them, as {@code room_code_format} requires. Each rule reports its own
 * message. {@code null} passes, so a partial update can leave the code out; a request that requires
 * it adds {@code @NotNull}.
 *
 * <p>A composed constraint, so creating and changing a room share one definition. The API
 * documentation shows the composing rules as the field's {@code minLength}, {@code maxLength} and
 * {@code pattern}.
 */
@Documented
@Size(min = 1, max = CODE_MAX_LENGTH, message = CODE_LENGTH)
@Pattern(regexp = IDENTIFIER, message = CODE_FORMAT)
@Constraint(validatedBy = {})
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RoomCode {

    String message() default "must be a valid room code";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
