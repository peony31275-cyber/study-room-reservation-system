package com.studyroom.user;

/**
 * Who an account is, for other modules' listings, such as administrators' view of reservations:
 * its id, name and email, and nothing else. Read with a projection, so neither the password hash
 * nor anything else about the account leaves the database.
 */
public record UserSummary(long id, String fullName, String email) {
}
