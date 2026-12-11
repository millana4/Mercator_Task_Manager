package com.mercator.taskmanager.unit;

import com.mercator.taskmanager.service.QueryGroupSelectionService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Запрос подбора группы: у детской одежды перед запросом группы стоит «Детские». */
class QueryGroupSelectionQueryTest {

    @Test
    void kidsClothingGetsPrefix() {
        assertThat(QueryGroupSelectionService.selectionQuery("kids_clothing", "Брюки флисовые Термобелье, флис"))
                .isEqualTo("Детские Брюки флисовые Термобелье, флис");
    }

    @Test
    void otherCategoriesStayAsIs() {
        assertThat(QueryGroupSelectionService.selectionQuery("clothing", "Платья нарядные"))
                .isEqualTo("Платья нарядные");
    }
}
