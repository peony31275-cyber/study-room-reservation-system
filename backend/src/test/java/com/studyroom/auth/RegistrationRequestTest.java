package com.studyroom.auth;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The registration request's normalization and validation rules, checked with Bean Validation the
 * way Spring MVC applies it to a request body. Messages are exact: they're what clients see.
 */
class RegistrationRequestTest {

    private static final String EMAIL = "student@example.com";
    private static final String PASSWORD = "ExamplePassword123";
    private static final String NAME = "Test Student";

    private static final String MALFORMED_EMAIL = "must be a well-formed email address";
    private static final String BLANK = "must not be blank";

    private static ValidatorFactory validatorFactory;
    private static Validator validator;

    @BeforeAll
    static void createValidator() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        validator = validatorFactory.getValidator();
    }

    @AfterAll
    static void closeValidator() {
        validatorFactory.close();
    }

    @Test
    void aCompleteRequestIsValid() {
        assertThat(violations(request(EMAIL, PASSWORD, NAME))).isEmpty();
    }

    // ---- Email ----

    @Test
    void theEmailIsTrimmedAndLowerCasedBeforeItIsValidated() {
        RegistrationRequest request = request("  Student.Name@Example.COM \t", PASSWORD, NAME);

        assertThat(request.email()).isEqualTo("student.name@example.com");
        assertThat(violations(request)).isEmpty();
    }

    @Test
    void lowerCasingUsesTheRootLocaleWhateverTheDefault() {
        Locale original = Locale.getDefault();
        // In Turkish, "I".toLowerCase() is a dotless "ı", which would change the address.
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            assertThat(request("TITLE@EXAMPLE.COM", PASSWORD, NAME).email()).isEqualTo("title@example.com");
        } finally {
            Locale.setDefault(original);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"student@example.com", "first.last+library@mail.example.edu", "o'brien@example.ie",
            "a@b.co", "user_name-1@sub-domain.example.org"})
    void wellFormedEmailsAreAccepted(String email) {
        assertThat(violations(request(email, PASSWORD, NAME))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "plainaddress", "@example.com", "student@", "two@@example.com", "student@localhost",
            "first last@example.com", "student@exam ple.com", ".student@example.com", "student.@example.com",
            "stu..dent@example.com", "student@-example.com", "student@example..com", "student@[192.168.0.1]",
            "\"first last\"@example.com", "stüdent@example.com", "student@exämple.com"})
    void malformedEmailsAreRejected(String email) {
        assertThat(violations(request(email, PASSWORD, NAME))).containsOnly(entry("email", List.of(MALFORMED_EMAIL)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "\t "})
    void aMissingOrBlankEmailIsRejected(String email) {
        assertThat(violations(request(email, PASSWORD, NAME))).containsOnly(entry("email", List.of(BLANK)));
    }

    @Test
    void theEmailMayHaveAtMost254CharactersOnceNormalized() {
        String longest = address(254);

        assertThat(violations(request("  " + longest.toUpperCase(Locale.ROOT) + "  ", PASSWORD, NAME))).isEmpty();
        assertThat(violations(request(address(255), PASSWORD, NAME)))
                .containsOnly(entry("email", List.of("must be at most 254 characters")));
    }

    // ---- Password ----

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "        "})
    void aMissingOrBlankPasswordIsRejected(String password) {
        assertThat(violations(request(EMAIL, password, NAME))).containsOnly(entry("password", List.of(BLANK)));
    }

    @Test
    void thePasswordNeedsAtLeast8Bytes() {
        assertThat(violations(request(EMAIL, "Pass123", NAME)))
                .containsOnly(entry("password", List.of("must be at least 8 bytes long in UTF-8")));
        assertThat(violations(request(EMAIL, "Pass1234", NAME))).isEmpty();
    }

    @Test
    void thePasswordMayHaveAtMost72BytesBcryptsLimit() {
        assertThat(violations(request(EMAIL, "p".repeat(72), NAME))).isEmpty();
        assertThat(violations(request(EMAIL, "p".repeat(73), NAME)))
                .containsOnly(entry("password", List.of("must be at most 72 bytes long in UTF-8")));
    }

    @ParameterizedTest(name = "{1} bytes")
    @MethodSource("multibytePasswords")
    void multibytePasswordsAreMeasuredInUtf8BytesNotCharacters(String password, int utf8Bytes, String expectedProblem) {
        assertThat(password.getBytes(UTF_8)).hasSize(utf8Bytes);

        Map<String, List<String>> violations = violations(request(EMAIL, password, NAME));

        if (expectedProblem == null) {
            assertThat(violations).isEmpty();
        } else {
            assertThat(violations).containsOnly(entry("password", List.of(expectedProblem)));
        }
    }

    static Stream<Arguments> multibytePasswords() {
        return Stream.of(
                arguments("é".repeat(4), 8, null),                        // 4 characters of 2 bytes
                arguments("é".repeat(3), 6, PasswordPolicy.TOO_SHORT),
                arguments("密码".repeat(2), 12, null),                     // 4 characters of 3 bytes
                arguments("😀😀", 8, null),                                // 2 characters of 4 bytes
                arguments("密".repeat(24), 72, null),
                arguments("密".repeat(25), 75, PasswordPolicy.TOO_LONG));  // only 25 characters
    }

    @Test
    void thePasswordIsNeverTrimmedOrNormalized() {
        String spaced = "  pass word with spaces  ";
        String precomposed = "Café-pass";   // é as one code point: 10 bytes
        String decomposed = "Café-pass";   // e and a combining accent: 11 bytes

        assertThat(request(EMAIL, spaced, NAME).password()).isEqualTo(spaced);
        assertThat(request(EMAIL, precomposed, NAME).password()).isEqualTo(precomposed);
        assertThat(request(EMAIL, decomposed, NAME).password()).isEqualTo(decomposed).isNotEqualTo(precomposed);
        assertThat(decomposed.getBytes(UTF_8)).hasSize(precomposed.getBytes(UTF_8).length + 1);
        assertThat(violations(request(EMAIL, spaced, NAME))).isEmpty();
    }

    @ParameterizedTest(name = "case {index}")
    @ValueSource(strings = {"Password\uD800", "\uDC00Password", "Pass\uDC00\uD83Dword"})
    void aPasswordThatIsNotValidUnicodeIsRejected(String password) {
        assertThat(violations(request(EMAIL, password, NAME)))
                .containsOnly(entry("password", List.of("must be valid Unicode text")));
    }

    @ParameterizedTest(name = "case {index}")
    @ValueSource(strings = {"Password\n", "Pass\tword", "Pass\u0000word", "Password\r", "Pass\u007Fword", "Pass\u0085word"})
    void aPasswordWithControlCharactersIsRejected(String password) {
        assertThat(violations(request(EMAIL, password, NAME)))
                .containsOnly(entry("password", List.of("must not contain control characters, such as line breaks or tabs")));
    }

    @Test
    void violationMessagesNeverQuoteThePassword() {
        for (String password : List.of("C@nary7", "Canary-" + "x".repeat(70), "Canary-\uD800-long", "Canary\tsecret")) {
            assertThat(validator.validate(request(EMAIL, password, NAME)))
                    .isNotEmpty()
                    .allSatisfy(violation -> assertThat(violation.getMessage()).doesNotContainIgnoringCase("canary"));
        }
    }

    // ---- Full name ----

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "\t"})
    void aMissingOrBlankFullNameIsRejected(String fullName) {
        assertThat(violations(request(EMAIL, PASSWORD, fullName))).containsOnly(entry("fullName", List.of(BLANK)));
    }

    @Test
    void theFullNameIsTrimmed() {
        assertThat(request(EMAIL, PASSWORD, "  Test Student \t").fullName()).isEqualTo("Test Student");
    }

    @Test
    void theFullNameMayHaveAtMost100CharactersOnceTrimmed() {
        assertThat(violations(request(EMAIL, PASSWORD, "n".repeat(100)))).isEmpty();
        assertThat(violations(request(EMAIL, PASSWORD, "  " + "n".repeat(100) + "  "))).isEmpty();
        assertThat(violations(request(EMAIL, PASSWORD, "n".repeat(101))))
                .containsOnly(entry("fullName", List.of("must be at most 100 characters")));
    }

    @ParameterizedTest(name = "case {index}")
    @ValueSource(strings = {"Test\nStudent", "Test\tStudent", "Test\u0000Student"})
    void aFullNameWithControlCharactersIsRejected(String fullName) {
        assertThat(violations(request(EMAIL, PASSWORD, fullName)))
                .containsOnly(entry("fullName", List.of("must not contain control characters, such as line breaks or tabs")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Zoë Ångström", "李小龙", "José María O'Neil-Smith"})
    void namesInAnyScriptAreAccepted(String fullName) {
        assertThat(violations(request(EMAIL, PASSWORD, fullName))).isEmpty();
    }

    // ---- Fields the server decides ----

    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "STUDENT", "admin"})
    void aRoleCanNeverBeChosen(String role) {
        RegistrationRequest request = new RegistrationRequest(EMAIL, PASSWORD, NAME, role, null);

        assertThat(violations(request))
                .containsOnly(entry("role", List.of("can't be chosen: every registered account is a student")));
    }

    @Test
    void theEnabledFlagCanNeverBeChosen() {
        for (Object enabled : List.of(true, false, "true")) {
            RegistrationRequest request = new RegistrationRequest(EMAIL, PASSWORD, NAME, null, enabled);

            assertThat(violations(request))
                    .containsOnly(entry("enabled", List.of("can't be chosen: new accounts are always enabled")));
        }
    }

    @Test
    void toStringLeavesOutThePasswordAndPersonalData() {
        assertThat(request(EMAIL, PASSWORD, NAME).toString()).doesNotContain(PASSWORD, EMAIL, NAME);
    }

    // ---- Helpers ----

    private static RegistrationRequest request(String email, String password, String fullName) {
        return new RegistrationRequest(email, password, fullName, null, null);
    }

    /** The violation messages, by field. */
    private static Map<String, List<String>> violations(RegistrationRequest request) {
        return validator.validate(request).stream().collect(Collectors.groupingBy(
                violation -> violation.getPropertyPath().toString(), TreeMap::new,
                Collectors.mapping(ConstraintViolation::getMessage, Collectors.toList())));
    }

    /** A well-formed address of the given length: a 64-character local part and a domain of valid labels. */
    private static String address(int length) {
        int lastLabel = length - 65 - (63 + 1) - (63 + 1) - ".com".length();
        String address = "a".repeat(64) + "@" + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(lastLabel) + ".com";
        assertThat(address).hasSize(length);
        return address;
    }
}
