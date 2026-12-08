package com.mercator.taskmanager.integration;

import com.mercator.taskmanager.controller.QueryGroupCreateRequest;
import com.mercator.taskmanager.entity.QueryGroupEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.mercator.taskmanager.service.QueryGroupService;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Приём задания группы по запросу и удаление. */
class QueryGroupIntakeTest extends NicheTestSupport {

    @Autowired QueryGroupService groupService;

    // группы теста начинаются с prefix: после теста убираем их и карточки, чтобы они
    // не попали в планировщик групп и очередь подбора других тестов
    @AfterEach
    void cleanGroups() {
        exec("DELETE FROM query_group WHERE search_query LIKE ?", prefix + "%");
        exec("DELETE FROM card WHERE sku LIKE ?", prefix + "%");
    }

    private QueryGroupCreateRequest request(UUID ext, String query) {
        return new QueryGroupCreateRequest(ext, "ozon", CATEGORY, GEO, query);
    }

    @Test
    void createsGroupAndIsIdempotent() {
        createHintStratum();
        UUID ext = UUID.randomUUID();
        QueryGroupCreateRequest req = request(ext, "  " + prefix + "  платье   для девочки ");

        QueryGroupEntity first = groupService.create(req);
        QueryGroupEntity second = groupService.create(req);

        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(count("SELECT count(*) FROM query_group WHERE external_id = ?", ext)).isEqualTo(1);
        assertThat(str("SELECT status FROM query_group WHERE id = ?", first.getId())).isEqualTo("new");
        assertThat(count("SELECT target_count FROM query_group WHERE id = ?", first.getId()))
                .isEqualTo(40);
        assertThat(str("SELECT search_query FROM query_group WHERE id = ?", first.getId()))
                .isEqualTo(prefix + " платье для девочки");
    }

    @Test
    void rejectsUnknownSet() {
        assertThatThrownBy(() -> groupService.create(new QueryGroupCreateRequest(UUID.randomUUID(),
                "ozon", "no_such_category", GEO, prefix + " платье")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Нет сета");
    }

    @Test
    void rejectsBlankQuery() {
        createHintStratum();
        assertThatThrownBy(() -> groupService.create(request(UUID.randomUUID(), "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("поисковый запрос");
    }

    @Test
    void rejectsTooLongQuery() {
        createHintStratum();
        assertThatThrownBy(() -> groupService.create(request(UUID.randomUUID(),
                prefix + " " + "а".repeat(300))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("длиннее");
    }

    @Test
    void deleteClearsMembersAndKeepsCards() {
        createHintStratum();
        UUID ext = UUID.randomUUID();
        QueryGroupEntity group = groupService.create(request(ext, prefix + " платье"));
        UUID card = uuid("INSERT INTO card (marketplace_id, sku, name) VALUES (?, ?, 'g') RETURNING id",
                ozonId(), prefix + "G1");
        exec("INSERT INTO query_group_card (group_id, card_id) VALUES (?, ?)", group.getId(), card);

        assertThat(groupService.delete(ext)).isTrue();

        assertThat(str("SELECT status FROM query_group WHERE id = ?", group.getId())).isEqualTo("deleted");
        assertThat(count("SELECT count(*) FROM query_group_card WHERE group_id = ?", group.getId()))
                .isZero();
        assertThat(count("SELECT count(*) FROM card WHERE id = ?", card)).isEqualTo(1);
        assertThat(groupService.delete(ext)).isTrue();            // повторное удаление - успех
    }

    @Test
    void deleteUnknownGroupReturnsFalse() {
        assertThat(groupService.delete(UUID.randomUUID())).isFalse();
    }
}