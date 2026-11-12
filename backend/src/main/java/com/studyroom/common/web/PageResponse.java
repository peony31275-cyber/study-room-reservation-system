package com.studyroom.common.web;

import java.util.List;
import org.springframework.data.domain.Page;

/**
 * One page of a list, as every paginated endpoint returns it. Pages are numbered from 0.
 *
 * <p>It's built from a Spring Data {@link Page}, so the content and the totals come from the
 * database queries behind that page, never from a list held in memory.
 *
 * @param content       the items on this page; empty past the last page
 * @param page          this page's number, from 0
 * @param size          the page size that was asked for; the last page can hold fewer items
 * @param totalElements the number of items on all pages together
 * @param totalPages    the number of pages; 0 when there are no items at all
 */
public record PageResponse<T>(List<T> content, int page, int size, long totalElements, int totalPages) {

    public PageResponse {
        content = List.copyOf(content);
    }

    public static <T> PageResponse<T> of(Page<T> page) {
        return new PageResponse<>(page.getContent(), page.getNumber(), page.getSize(), page.getTotalElements(),
                page.getTotalPages());
    }
}
