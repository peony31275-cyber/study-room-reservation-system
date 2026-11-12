package com.studyroom.room;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.time.LocalTime;

/**
 * Checks {@link ValidOpeningHours}. Public with a public constructor, because Hibernate Validator
 * instantiates it reflectively when Spring isn't involved, as in unit tests.
 */
public class OpeningHoursValidator implements ConstraintValidator<ValidOpeningHours, OpeningHours> {

    static final String WHOLE_MINUTE = "must be a whole minute, such as 08:00 or 21:30";
    static final String CLOSES_AFTER_OPENING = "must be after opensAt: opening hours can't cross midnight";

    @Override
    public boolean isValid(OpeningHours hours, ConstraintValidatorContext context) {
        if (hours == null) {
            return true;
        }
        context.disableDefaultConstraintViolation();
        boolean valid = true;
        if (!isWholeMinuteOrMissing(hours.opensAt())) {
            report(context, "opensAt", WHOLE_MINUTE);
            valid = false;
        }
        if (!isWholeMinuteOrMissing(hours.closesAt())) {
            report(context, "closesAt", WHOLE_MINUTE);
            valid = false;
        }
        if (valid && hours.opensAt() != null && hours.closesAt() != null && !hours.closesAt().isAfter(hours.opensAt())) {
            report(context, "closesAt", CLOSES_AFTER_OPENING);
            valid = false;
        }
        return valid;
    }

    private static boolean isWholeMinuteOrMissing(LocalTime time) {
        return time == null || (time.getSecond() == 0 && time.getNano() == 0);
    }

    /** The messages are constants, so nothing from the input reaches the message interpolation. */
    private static void report(ConstraintValidatorContext context, String property, String message) {
        context.buildConstraintViolationWithTemplate(message).addPropertyNode(property).addConstraintViolation();
    }
}
