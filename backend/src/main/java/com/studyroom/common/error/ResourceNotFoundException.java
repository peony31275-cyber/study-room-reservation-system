package com.studyroom.common.error;

/** The requested resource doesn't exist, or isn't visible to the caller. Results in HTTP 404. */
public class ResourceNotFoundException extends ApplicationException {

    public ResourceNotFoundException(String detail) {
        super(ErrorCode.RESOURCE_NOT_FOUND, detail);
    }

    /** For example {@code ResourceNotFoundException.of("Room", 42)}: "Room 42 was not found." */
    public static ResourceNotFoundException of(String resourceName, Object id) {
        return new ResourceNotFoundException(resourceName + " " + id + " was not found.");
    }
}
