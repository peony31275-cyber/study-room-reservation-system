package com.studyroom.room;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks {@link DistinctSeatLabels}. Labels are compared as normalized, which
 * {@link CreateSeatsRequest.NewSeat} already did. Missing seats and labels are left to their own
 * constraints. Public with a public constructor, because Hibernate Validator instantiates it
 * reflectively when Spring isn't involved, as in unit tests.
 */
public class DistinctSeatLabelsValidator implements ConstraintValidator<DistinctSeatLabels, CreateSeatsRequest> {

    @Override
    public boolean isValid(CreateSeatsRequest request, ConstraintValidatorContext context) {
        if (request == null || request.seats() == null) {
            return true;
        }
        List<CreateSeatsRequest.NewSeat> seats = request.seats();
        Map<String, Integer> firstIndexByLabel = new HashMap<>();
        boolean valid = true;
        for (int index = 0; index < seats.size(); index++) {
            CreateSeatsRequest.NewSeat seat = seats.get(index);
            if (seat == null || seat.label() == null || seat.label().isEmpty()) {
                continue;
            }
            Integer first = firstIndexByLabel.putIfAbsent(seat.label(), index);
            if (first != null) {
                if (valid) {
                    context.disableDefaultConstraintViolation();
                    valid = false;
                }
                // Only indexes go into the message, never the label, and it contains no expression
                // delimiters, so the message interpolation can't be fed anything from the input.
                context.buildConstraintViolationWithTemplate("repeats the label of seats[" + first + "]")
                        .addPropertyNode("seats")
                        .addPropertyNode("label").inIterable().atIndex(index)
                        .addConstraintViolation();
            }
        }
        return valid;
    }
}
