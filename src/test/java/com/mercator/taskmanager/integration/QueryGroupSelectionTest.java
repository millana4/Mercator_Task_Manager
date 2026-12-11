package com.mercator.taskmanager.integration;

import com.mercator.taskmanager.controller.QueryGroupCreateRequest;
import com.mercator.taskmanager.service.QueryGroupSelectionService;
import com.mercator.taskmanager.service.QueryGroupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Подбор карточек групп: один запрос за раз, 3 часа ожидания, донабор, отметка «цикл закончен». */
class QueryGroupSelectionTest extends NicheTestSupport {

    @Autowired QueryGroupService groupService;
    @Autowired QueryGroupSelectionService selection;

    @AfterEach
    void cleanGroups() {
        exec("DELETE FROM query_group WHERE search_query LIKE ?", prefix + "%");
        exec("DELETE FROM card WHERE sku LIKE ?", prefix + "%");
    }

    private UUID newGroup(String name) {
        createHintStratum();      // сет связки ozon / kids_clothing / регион нужен для приёма
        return groupService.create(new QueryGroupCreateRequest(UUID.randomUUID(),
                "ozon", CATEGORY, GEO, prefix + " " + name)).getId();
    }

    private UUID taskOf(UUID groupId) {
        String id = str("SELECT select_task_id FROM query_group WHERE id = ?", groupId);
        return id == null ? null : UUID.fromString(id);
    }

    private String status(UUID groupId) {
        return str("SELECT status FROM query_group WHERE id = ?", groupId);
    }

    private String refillNeeded(UUID groupId) {
        return str("SELECT refill_needed::text FROM query_group WHERE id = ?", groupId);
    }

    private String cycleFinished(UUID groupId) {
        return str("SELECT cycle_finished_at::text FROM query_group WHERE id = ?", groupId);
    }

    private long live(UUID groupId) {
        return count("SELECT count(*) FROM query_group_card WHERE group_id = ? AND state = 'live'", groupId);
    }

    private long queued() {
        Long n = redis.opsForList().size(SELECT_TASKS);
        return n == null ? 0 : n;
    }

    // карточки с sku prefix + G + номер, начиная с from, n штук
    private String cards(UUID taskId, int from, int n) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = from; i < from + n; i++) {
            list.add(hoodie(prefix + "G" + i, i));
        }
        return selectResultCards(taskId, list);
    }

    private String failed(UUID taskId) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("task_id", taskId.toString());
        msg.put("stratum_id", null);
        msg.put("geo", GEO);
        msg.put("parser_id", "it");
        msg.put("ok", false);
        msg.put("error", "antibot");
        return MAPPER.writeValueAsString(msg);
    }

    @Test
    void sendsGroupAndMarksSelecting() {
        UUID g = newGroup("платье");

        selection.tick(OffsetDateTime.now());

        assertThat(status(g)).isEqualTo("selecting");
        assertThat(queued()).isEqualTo(1);
        Map<?, ?> task = selectTask(taskOf(g));
        assertThat(task.get("query")).isEqualTo("Детские " + prefix + " платье");
        assertThat(task.get("count")).isEqualTo(40);
        assertThat(str("SELECT cycle_started_at::text FROM query_group WHERE id = ?", g)).isNotNull();
    }

    @Test
    void waitsForAnswerBeforeNextGroup() {
        newGroup("платье");
        newGroup("юбка");
        OffsetDateTime now = OffsetDateTime.now();

        selection.tick(now);
        selection.tick(now.plusMinutes(170));            // 3 часа ещё не прошло

        assertThat(queued()).isEqualTo(1);
    }

    @Test
    void nextGroupGoesAfterThreeHoursAndLateAnswerIsRecorded() {
        UUID g1 = newGroup("платье");
        UUID g2 = newGroup("юбка");
        OffsetDateTime now = OffsetDateTime.now();
        selection.tick(now);
        UUID first = taskOf(g1) != null ? g1 : g2;
        UUID second = first.equals(g1) ? g2 : g1;
        UUID firstTask = taskOf(first);

        selection.tick(now.plusMinutes(181));            // ответа нет 3 часа - уходит следующая

        assertThat(taskOf(second)).isNotNull();
        assertThat(taskOf(first)).isEqualTo(firstTask);  // первая задача не снята
        assertThat(queued()).isEqualTo(2);

        selectConsumer.handle(cards(firstTask, 1, 40));  // первая всё же вернулась

        assertThat(live(first)).isEqualTo(40);
        assertThat(status(first)).isEqualTo("active");
        assertThat(taskOf(second)).isNotNull();          // вторая продолжает ждать
    }

    @Test
    void nextGroupGoesRightAfterAnswer() {
        UUID g1 = newGroup("платье");
        UUID g2 = newGroup("юбка");
        OffsetDateTime now = OffsetDateTime.now();
        selection.tick(now);
        UUID first = taskOf(g1) != null ? g1 : g2;
        UUID second = first.equals(g1) ? g2 : g1;

        selectConsumer.handle(cards(taskOf(first), 1, 40));   // ответ пришёл через час
        selection.tick(now.plusMinutes(60));

        assertThat(taskOf(second)).isNotNull();               // следующая ушла сразу, не через 3 часа
    }

    @Test
    void enoughCardsMeansNoImmediateRefill() {
        UUID g = newGroup("платье");
        selection.tick(OffsetDateTime.now());

        selectConsumer.handle(cards(taskOf(g), 1, 30));  // 26-39: достаточно

        assertThat(live(g)).isEqualTo(30);
        assertThat(status(g)).isEqualTo("active");
        assertThat(refillNeeded(g)).isEqualTo("false");
        assertThat(cycleFinished(g)).isNotNull();
        selection.tick(OffsetDateTime.now());
        assertThat(taskOf(g)).isNull();                  // донабора сейчас нет
    }

    @Test
    void belowMinimumSendsRefillInCommonQueue() {
        UUID g = newGroup("платье");
        selection.tick(OffsetDateTime.now());

        selectConsumer.handle(cards(taskOf(g), 1, 20));  // меньше 26
        assertThat(refillNeeded(g)).isEqualTo("true");
        assertThat(status(g)).isEqualTo("selecting");
        assertThat(cycleFinished(g)).isNull();           // во время донабора цикл не закончен

        selection.tick(OffsetDateTime.now());

        UUID refill = taskOf(g);
        assertThat(refill).isNotNull();
        assertThat(selectTask(refill).get("count")).isEqualTo(20);
        assertThat(excludeSkus(selectTask(refill))).hasSize(20);
        // обычная отправка: без приоритета, как любая задача подбора
        assertThat(redis.opsForList().index(SELECT_TASKS, 0)).contains(refill.toString());
    }

    @Test
    void refillReachingMinimumMakesGroupActive() {
        UUID g = newGroup("платье");
        selection.tick(OffsetDateTime.now());
        selectConsumer.handle(cards(taskOf(g), 1, 20));
        selection.tick(OffsetDateTime.now());

        selectConsumer.handle(cards(taskOf(g), 100, 10)); // 30

        assertThat(live(g)).isEqualTo(30);
        assertThat(status(g)).isEqualTo("active");
        assertThat(refillNeeded(g)).isEqualTo("false");
        assertThat(cycleFinished(g)).isNotNull();        // донабор закончен - можно считать
    }

    @Test
    void exhaustedSearchBelowMinimumKeepsCardsAndStaysActive() {
        UUID g = newGroup("платье");
        selection.tick(OffsetDateTime.now());
        selectConsumer.handle(cards(taskOf(g), 1, 20));
        selection.tick(OffsetDateTime.now());

        selectConsumer.handle(selectResultCards(taskOf(g), List.of()));   // новых нет

        assertThat(live(g)).isEqualTo(20);               // найденные карточки остаются
        assertThat(status(g)).isEqualTo("active");       // не failed: замер и повторный донабор идут
        assertThat(refillNeeded(g)).isEqualTo("false");
        assertThat(str("SELECT error FROM query_group WHERE id = ?", g)).contains("26");
        assertThat(cycleFinished(g)).isNotNull();        // цикл закончен, цены аналитика не покажет
    }

    @Test
    void refillStopsAfterThreeAttempts() {
        UUID g = newGroup("платье");
        selection.tick(OffsetDateTime.now());
        selectConsumer.handle(cards(taskOf(g), 1, 5));            // подбор: 5
        for (int round = 1; round <= 3; round++) {
            selection.tick(OffsetDateTime.now());                 // донабор №round
            selectConsumer.handle(cards(taskOf(g), 100 * round, 5));
        }

        assertThat(live(g)).isEqualTo(20);
        assertThat(refillNeeded(g)).isEqualTo("false");
        assertThat(status(g)).isEqualTo("active");                // 20 < 26: карточки остаются
        assertThat(str("SELECT error FROM query_group WHERE id = ?", g)).contains("26");
        assertThat(cycleFinished(g)).isNotNull();
    }

    @Test
    void failedResultRetriesAfterPause() {
        UUID g = newGroup("платье");
        OffsetDateTime now = OffsetDateTime.now();
        selection.tick(now);
        selectConsumer.handle(failed(taskOf(g)));
        assertThat(status(g)).isEqualTo("new");

        selection.tick(now.plusMinutes(5));                       // пауза 30 мин ещё идёт
        assertThat(taskOf(g)).isNull();

        selection.tick(now.plusMinutes(31));
        assertThat(taskOf(g)).isNotNull();
    }

    @Test
    void lostTaskIsReleasedAfterADay() {
        UUID g = newGroup("платье");
        OffsetDateTime now = OffsetDateTime.now();
        selection.tick(now);
        UUID old = taskOf(g);

        selection.tick(now.plusHours(25));

        UUID fresh = taskOf(g);
        assertThat(fresh).isNotNull().isNotEqualTo(old);          // снята и отправлена заново
        assertThat(queued()).isEqualTo(1);                        // старая убрана из очереди
        selectConsumer.handle(cards(old, 1, 40));                 // её ответ уже не принимается
        assertThat(live(g)).isZero();
    }
}