package com.studyroom.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

/** The page DTO carries a Spring Data page's content and totals unchanged. */
class PageResponseTest {

    @Test
    void copiesTheContentAndTheTotals() {
        PageResponse<String> page = PageResponse.of(new PageImpl<>(List.of("c", "d"), PageRequest.of(1, 2), 5));

        assertThat(page).isEqualTo(new PageResponse<>(List.of("c", "d"), 1, 2, 5, 3));
    }

    @Test
    void anEmptyResultHasNoPages() {
        PageResponse<String> page = PageResponse.of(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));

        assertThat(page).isEqualTo(new PageResponse<>(List.of(), 0, 10, 0, 0));
    }

    @Test
    void aPagePastTheLastIsEmptyButKeepsTheTotals() {
        PageResponse<String> page = PageResponse.of(new PageImpl<>(List.of(), PageRequest.of(5, 10), 12));

        assertThat(page).isEqualTo(new PageResponse<>(List.of(), 5, 10, 12, 2));
    }

    @Test
    void theContentIsACopyThatCannotBeChanged() {
        List<String> content = new ArrayList<>(List.of("a"));
        PageResponse<String> page = new PageResponse<>(content, 0, 10, 1, 1);
        content.add("b");

        assertThat(page.content()).containsExactly("a");
        assertThatThrownBy(() -> page.content().add("c")).isInstanceOf(UnsupportedOperationException.class);
    }
}
