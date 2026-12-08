package com.mercator.taskmanager.integration;

import com.mercator.taskmanager.controller.QueryGroupCreateRequest;
import com.mercator.taskmanager.entity.QueryGroupEntity;
import com.mercator.taskmanager.service.QueryGroupMeasureService;
import com.mercator.taskmanager.service.QueryGroupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/** Недельный замер карточек групп: раунд, исходы ответов, закрытие, удалённая группа. */
class QueryGroupMeasureTest extends NicheTestSupport {

    @Autowired QueryGroupService groupService;
    @Autowired QueryGroupMeasureService measure;

    @AfterEach
    void cleanGroups() {
        exec("DELETE FROM query_group WHERE search_query LIKE ?", prefix + "%");
        exec("DELETE FROM card WHERE sku LIKE ?", prefix + "%");
    }

    // Активная группа, раунд которой пора начинать: цикл начат 8 дней назад и закончен.
    private QueryGroupEntity activeGroup() {
        createHintStratum();
        QueryGroupEntity g = groupService.create(new QueryGroupCreateRequest(UUID.randomUUID(),
                "ozon", CATEGORY, GEO, prefix + " платье"));
        exec("UPDATE query_group SET status = 'active', "
                        + "cycle_started_at = now() - interval '8 days', "
                        + "cycle_finished_at = now() - interval '8 days' + interval '1 hour' WHERE id = ?",
                g.getId());
        return g;
    }

    // n карточек в группе, замеренных daysAgo дней назад
    private void members(UUID group, int n, int daysAgo) {
        for (int i = 1; i <= n; i++) {
            UUID card = uuid("INSERT INTO card (marketplace_id, sku, name) VALUES (?, ?, 'g') RETURNING id",
                    ozonId(), sku(i));
            exec("INSERT INTO query_group_card (group_id, card_id, last_ok_at) "
                    + "VALUES (?, ?, now() - interval '1 day' * ?)", group, card, daysAgo);
        }
    }

    private String sku(int i) {
        return prefix + "M" + i;
    }

    private UUID cardId(String sku) {
        return uuid("SELECT id FROM card WHERE sku = ?", sku);
    }

    private UUID taskOf(UUID group, String sku) {
        String id = str("SELECT m.measure_task_id FROM query_group_card m JOIN card c ON c.id = m.card_id "
                + "WHERE m.group_id = ? AND c.sku = ?", group, sku);
        return id == null ? null : UUID.fromString(id);
    }

    private String memberState(UUID group, String sku) {
        return str("SELECT m.state FROM query_group_card m JOIN card c ON c.id = m.card_id "
                + "WHERE m.group_id = ? AND c.sku = ?", group, sku);
    }

    private String refillNeeded(UUID group) {
        return str("SELECT refill_needed::text FROM query_group WHERE id = ?", group);
    }

    private long parseQueued() {
        Long n = redis.opsForList().size(PARSE_TASKS);
        return n == null ? 0 : n;
    }

    private String parseResult(UUID taskId, String sku, boolean ok, Map<String, Object> card, String errorCode) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("task_id", taskId.toString());
        msg.put("card_id", cardId(sku).toString());
        msg.put("sku", sku);
        msg.put("geo", GEO);
        msg.put("parser_id", "it");
        msg.put("ok", ok);
        msg.put("card", card);
        msg.put("error", ok ? null : "ошибка");
        msg.put("error_code", errorCode);
        return MAPPER.writeValueAsString(msg);
    }

    @Test
    void startsRoundAfterWeekAndSendsMeasurements() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 3, 8);

        measure.tick(OffsetDateTime.now());

        assertThat(parseQueued()).isEqualTo(3);
        assertThat(taskOf(g.getId(), sku(1))).isNotNull();
        Map<?, ?> task = parseTask(taskOf(g.getId(), sku(1)));
        assertThat(task.get("sku")).isEqualTo(sku(1));
    }

    @Test
    void noRoundBeforeWeek() {
        QueryGroupEntity g = activeGroup();
        exec("UPDATE query_group SET cycle_started_at = now() - interval '3 days', "
                + "cycle_finished_at = now() - interval '3 days' + interval '1 hour' WHERE id = ?", g.getId());
        members(g.getId(), 3, 3);

        measure.tick(OffsetDateTime.now());

        assertThat(parseQueued()).isZero();
    }

    @Test
    void successWritesMeasurementAndRefreshesMember() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 1, 8);
        measure.tick(OffsetDateTime.now());
        UUID task = taskOf(g.getId(), sku(1));

        parseConsumer.handle(parseResult(task, sku(1), true, hoodie(sku(1), 1), null));

        verify(measurementRepository, atLeastOnce()).insert(any());
        assertThat(taskOf(g.getId(), sku(1))).isNull();
        assertThat(memberState(g.getId(), sku(1))).isEqualTo("live");
        assertThat(count("SELECT count(*) FROM query_group_card WHERE group_id = ? "
                + "AND last_ok_at > now() - interval '1 minute'", g.getId())).isEqualTo(1);
    }

    @Test
    void productNotFoundRemovesCardFromGroup() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 1, 8);
        measure.tick(OffsetDateTime.now());

        parseConsumer.handle(parseResult(taskOf(g.getId(), sku(1)), sku(1), false, null, "product_not_found"));

        assertThat(memberState(g.getId(), sku(1))).isEqualTo("gone");
        assertThat(str("SELECT m.gone_reason FROM query_group_card m WHERE m.group_id = ?", g.getId()))
                .isEqualTo("product_not_found");
        assertThat(str("SELECT status FROM card WHERE sku = ?", sku(1))).isNotEqualTo("dropped");  // карточка не тронута
    }

    @Test
    void outOfStockWithoutPriceRemovesCardFromGroup() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 1, 8);
        measure.tick(OffsetDateTime.now());

        parseConsumer.handle(parseResult(taskOf(g.getId(), sku(1)), sku(1), true,
                hoodie(sku(1), "Платье", 1, false), null));

        assertThat(memberState(g.getId(), sku(1))).isEqualTo("gone");
        assertThat(str("SELECT m.gone_reason FROM query_group_card m WHERE m.group_id = ?", g.getId()))
                .isEqualTo("no_price");
    }

    @Test
    void parserFailureKeepsCardAndRetriesLater() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 1, 8);
        OffsetDateTime now = OffsetDateTime.now();
        measure.tick(now);

        parseConsumer.handle(parseResult(taskOf(g.getId(), sku(1)), sku(1), false, null, "antibot_blocked"));

        assertThat(memberState(g.getId(), sku(1))).isEqualTo("live");
        assertThat(taskOf(g.getId(), sku(1))).isNull();
        measure.tick(now.plusHours(1));                          // пауза после сбоя ещё идёт
        assertThat(taskOf(g.getId(), sku(1))).isNull();
        measure.tick(now.plusHours(7));
        assertThat(taskOf(g.getId(), sku(1))).isNotNull();       // повтор
    }

    @Test
    void roundWithFullGroupFinishesCycle() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 40, 8);
        OffsetDateTime now = OffsetDateTime.now();
        for (int i = 0; i < 4; i++) {
            measure.tick(now.plusSeconds(i));                    // порции по 10
        }
        for (int i = 1; i <= 40; i++) {
            parseConsumer.handle(parseResult(taskOf(g.getId(), sku(i)), sku(i), true, hoodie(sku(i), i), null));
        }

        measure.tick(now.plusMinutes(1));

        assertThat(refillNeeded(g.getId())).isEqualTo("false");
        assertThat(count("SELECT count(*) FROM query_group WHERE id = ? "
                + "AND cycle_finished_at >= cycle_started_at", g.getId())).isEqualTo(1);
    }

    @Test
    void roundBelowTargetStartsRefill() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 30, 8);
        OffsetDateTime now = OffsetDateTime.now();
        for (int i = 0; i < 3; i++) {
            measure.tick(now.plusSeconds(i));
        }
        for (int i = 1; i <= 30; i++) {
            parseConsumer.handle(parseResult(taskOf(g.getId(), sku(i)), sku(i), true, hoodie(sku(i), i), null));
        }

        measure.tick(now.plusMinutes(1));

        assertThat(refillNeeded(g.getId())).isEqualTo("true");
        assertThat(count("SELECT count(*) FROM query_group WHERE id = ? "
                + "AND cycle_finished_at < cycle_started_at", g.getId())).isEqualTo(1);   // цикл ещё не закончен
    }

    @Test
    void goneCardsMakeRoundStartRefill() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 40, 8);
        OffsetDateTime now = OffsetDateTime.now();
        for (int i = 0; i < 4; i++) {
            measure.tick(now.plusSeconds(i));
        }
        parseConsumer.handle(parseResult(taskOf(g.getId(), sku(1)), sku(1), false, null, "product_not_found"));
        for (int i = 2; i <= 40; i++) {
            parseConsumer.handle(parseResult(taskOf(g.getId(), sku(i)), sku(i), true, hoodie(sku(i), i), null));
        }

        measure.tick(now.plusMinutes(1));

        assertThat(refillNeeded(g.getId())).isEqualTo("true");
    }

    @Test
    void roundClosesByTimeoutWhenParserIsSilent() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 30, 8);
        OffsetDateTime now = OffsetDateTime.now();
        measure.tick(now);                                       // задачи ушли, ответов нет

        measure.tick(now.plusDays(4));                           // 3 дня раунда прошло

        assertThat(refillNeeded(g.getId())).isEqualTo("true");
    }

    @Test
    void staleCardLeavesGroupAndIsNotMeasured() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 1, 22);                               // 22 дня без замера

        measure.tick(OffsetDateTime.now());

        assertThat(memberState(g.getId(), sku(1))).isEqualTo("gone");
        assertThat(str("SELECT m.gone_reason FROM query_group_card m WHERE m.group_id = ?", g.getId()))
                .isEqualTo("stale");
        assertThat(parseQueued()).isZero();
    }

    @Test
    void deletedGroupIsNotMeasured() {
        QueryGroupEntity g = activeGroup();
        members(g.getId(), 3, 8);
        groupService.delete(g.getExternalId());

        measure.tick(OffsetDateTime.now());

        assertThat(parseQueued()).isZero();
    }
}