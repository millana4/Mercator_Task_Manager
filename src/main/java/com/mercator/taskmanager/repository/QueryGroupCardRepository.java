package com.mercator.taskmanager.repository;

import com.mercator.taskmanager.entity.QueryGroupCardEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Состав групп по поисковым запросам. */
@Repository
public interface QueryGroupCardRepository extends JpaRepository<QueryGroupCardEntity, UUID> {

    List<QueryGroupCardEntity> findByGroupId(UUID groupId);

    long countByGroupIdAndState(UUID groupId, String state);

    Optional<QueryGroupCardEntity> findByGroupIdAndCardId(UUID groupId, UUID cardId);

    // Маршрутизация результатов замера: принадлежит ли task_id задаче карточки группы.
    boolean existsByMeasureTaskId(UUID measureTaskId);

    Optional<QueryGroupCardEntity> findByMeasureTaskId(UUID measureTaskId);

    // Очистка состава при удалении группы; вызывать внутри транзакции.
    long deleteByGroupId(UUID groupId);

    // ---------- Подбор карточек группы ----------

    // Состав записываем прямым запросом: повтор той же пары безопасен.
    // last_ok_at - время первого замера (цена пишется вместе с карточкой при подборе).
    @Modifying
    @Query(value = "INSERT INTO query_group_card (group_id, card_id, last_ok_at) "
            + "VALUES (:groupId, :cardId, now()) "
            + "ON CONFLICT (group_id, card_id) DO NOTHING", nativeQuery = true)
    int addMember(@Param("groupId") UUID groupId, @Param("cardId") UUID cardId);

    // Карточек в составе группы (не выбывших)
    @Query(value = "SELECT count(*) FROM query_group_card WHERE group_id = :groupId AND state = 'live'",
            nativeQuery = true)
    long countLive(@Param("groupId") UUID groupId);

    // sku всех карточек, когда-либо бывших в группе (в том числе выбывших): их не берём заново
    @Query(value = "SELECT c.sku FROM query_group_card m JOIN card c ON c.id = m.card_id "
            + "WHERE m.group_id = :groupId", nativeQuery = true)
    List<String> skusOfGroup(@Param("groupId") UUID groupId);

    // ---------- Недельный замер ----------

    /** Ссылка на карточку в группе (результат замера находит её по measure_task_id). */
    interface MemberRef {
        UUID getGroupId();

        UUID getCardId();
    }

    /** Карточка, которой пора отправить замер. */
    interface DueMember {
        UUID getGroupId();

        UUID getCardId();

        String getSku();
    }

    @Query(value = "SELECT group_id AS \"groupId\", card_id AS \"cardId\" "
            + "FROM query_group_card WHERE measure_task_id = :taskId", nativeQuery = true)
    Optional<MemberRef> findMemberByMeasureTask(@Param("taskId") UUID taskId);

    // Пора мерить: живая карточка группы в раунде замера (цикл начат позже, чем закончен),
    // не замерянная с начала раунда, не протухшая, без задачи в работе и не в паузе после сбоя.
    @Query(value = """
            SELECT m.group_id AS "groupId", m.card_id AS "cardId", c.sku AS "sku"
            FROM query_group_card m
            JOIN query_group g ON g.id = m.group_id
            JOIN card c ON c.id = m.card_id
            WHERE m.state = 'live'
              AND g.status = 'active'
              AND g.select_task_id IS NULL
              AND g.refill_needed = false
              AND g.cycle_started_at IS NOT NULL
              AND (g.cycle_finished_at IS NULL OR g.cycle_finished_at < g.cycle_started_at)
              AND m.measure_task_id IS NULL
              AND m.last_ok_at < g.cycle_started_at
              AND m.last_ok_at >= :staleBefore
              AND (m.measure_requested_at IS NULL OR m.measure_requested_at < :retryBefore)
            ORDER BY m.last_ok_at
            LIMIT :limit
            """, nativeQuery = true)
    List<DueMember> findDueForMeasure(@Param("staleBefore") OffsetDateTime staleBefore,
                                      @Param("retryBefore") OffsetDateTime retryBefore,
                                      @Param("limit") int limit);

    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE query_group_card SET measure_task_id = :taskId, measure_requested_at = :now "
            + "WHERE group_id = :groupId AND card_id = :cardId AND state = 'live'", nativeQuery = true)
    int markMeasureSent(@Param("groupId") UUID groupId, @Param("cardId") UUID cardId,
                        @Param("taskId") UUID taskId, @Param("now") OffsetDateTime now);

    // Успешный замер
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE query_group_card SET last_ok_at = :now, measure_task_id = NULL, "
            + "measure_requested_at = NULL WHERE group_id = :groupId AND card_id = :cardId",
            nativeQuery = true)
    int markMeasured(@Param("groupId") UUID groupId, @Param("cardId") UUID cardId,
                     @Param("now") OffsetDateTime now);

    // Сбой замера: карточка остаётся, повтор после паузы (measure_requested_at не трогаем)
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE query_group_card SET measure_task_id = NULL "
            + "WHERE group_id = :groupId AND card_id = :cardId", nativeQuery = true)
    int releaseMeasure(@Param("groupId") UUID groupId, @Param("cardId") UUID cardId);

    // «Карточки нет»: карточка выбывает из группы, больше не парсим
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE query_group_card SET state = 'gone', gone_at = :now, gone_reason = :reason, "
            + "measure_task_id = NULL WHERE group_id = :groupId AND card_id = :cardId",
            nativeQuery = true)
    int markGone(@Param("groupId") UUID groupId, @Param("cardId") UUID cardId,
                 @Param("reason") String reason, @Param("now") OffsetDateTime now);

    // Задача замера без ответа дольше срока: снимаем отметку, карточка уйдёт на замер заново
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE query_group_card SET measure_task_id = NULL "
            + "WHERE measure_task_id IS NOT NULL AND measure_requested_at < :before", nativeQuery = true)
    int releaseStaleMeasures(@Param("before") OffsetDateTime before);

    // Не удавалось замерить дольше срока: выбывает по причине stale
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE query_group_card m SET state = 'gone', gone_at = :now, gone_reason = 'stale', "
            + "measure_task_id = NULL FROM query_group g "
            + "WHERE g.id = m.group_id AND g.status = 'active' AND m.state = 'live' "
            + "AND m.last_ok_at < :staleBefore", nativeQuery = true)
    int markStaleGone(@Param("staleBefore") OffsetDateTime staleBefore, @Param("now") OffsetDateTime now);

    // Задач замера в работе у группы
    @Query(value = "SELECT count(*) FROM query_group_card "
            + "WHERE group_id = :groupId AND state = 'live' AND measure_task_id IS NOT NULL",
            nativeQuery = true)
    long countPendingMeasures(@Param("groupId") UUID groupId);

    // Живых карточек, которым в этом раунде ещё не сделан замер
    @Query(value = "SELECT count(*) FROM query_group_card WHERE group_id = :groupId AND state = 'live' "
            + "AND last_ok_at < :cycleStart AND last_ok_at >= :staleBefore", nativeQuery = true)
    long countUnmeasured(@Param("groupId") UUID groupId, @Param("cycleStart") OffsetDateTime cycleStart,
                         @Param("staleBefore") OffsetDateTime staleBefore);
}