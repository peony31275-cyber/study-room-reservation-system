package com.studyroom.auth;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.util.Optional;

/**
 * Checks {@link ValidPassword}. Public with a public constructor, because Hibernate Validator
 * instantiates it reflectively when Spring isn't involved, as in unit tests.
 */
public class PasswordPolicyValidator implements ConstraintValidator<ValidPassword, String> {

    @Override
    public boolean isValid(String password, ConstraintValidatorContext context) {
        if (password == null || password.isBlank()) {
            return true;
        }
        Optional<String> problem = PasswordPolicy.problemWith(password);
        if (problem.isEmpty()) {
            return true;
        }
        // The message names the rule that failed. It's a constant, so nothing from the password can
        // reach the message, or the message interpolation.
        context.disableDefaultConstraintViolation();
        context.buildConstraintViolationWithTemplate(problem.get()).addConstraintViolation();
        return false;
    }
}
