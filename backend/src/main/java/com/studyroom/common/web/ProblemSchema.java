package com.studyroom.common.web;

/**
 * The OpenAPI schema of the RFC 9457 problem document that every error response carries. The
 * OpenAPI configuration defines it; endpoints reference it in their error responses, as in
 * {@code @Content(mediaType = APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(ref = ProblemSchema.REF))}.
 */
public final class ProblemSchema {

    /** The schema's name under {@code components.schemas}. */
    public static final String NAME = "Problem";
    /** A reference to the schema, for {@code @Schema(ref = ...)}. */
    public static final String REF = "#/components/schemas/" + NAME;

    private ProblemSchema() {
    }
}
