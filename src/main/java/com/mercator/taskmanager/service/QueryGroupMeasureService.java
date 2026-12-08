package com.mercator.taskmanager.service;

import com.mercator.taskmanager.contract.Ozon.OzonCard;
import com.mercator.taskmanager.entity.QueryGroupEntity;
import com.mercator.taskmanager.entity.QueryGroupStatus;
import com.mercator.taskmanager.redis.ParseResultMessage;
import com.mercator.taskmanager.redis.ParseTaskMessage;
import com.mercator.taskmanager.redis.ParseTaskProducer;
import com.mercator.taskmanager.repository.QueryGroupCardRepository;
import com.mercator.taskmanager.repository.QueryGroupCardRepository.DueMember;
import com.mercator.taskmanager.repository.QueryGroupCardRepository.MemberRef;
import com.mercator.taskmanager.repository.QueryGroupRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Недельный замер карточек групп по запросам.
 *
 * Раунд: группа простаивает (цикл закончен, донабор и подбор не идут) и с прошлого старта
 * прошло round-interval-days (7) - в группе фиксируется старт раунда. Мерим живые карточки,
 * чей последний успешный замер был до старта раунда (карточки, добавленные донабором в этот
 * раунд, уже с ценой). Задачи замера идут в общую очередь парсинга без приоритета,
 * порциями по batch-per-tick.
 *
 * Ответ парсера:
 *  - цена есть: замер и снимок пишутся в ClickHouse, у карточки в группе обновляется last_ok_at;
 *  - «карточки нет» (product_not_found, 404, нет в наличии без цены): карточка выбывает
 *    из группы навсегда (state gone), больше не парсим; сама карточка не трогается -
 *    она может быть нужна нише;
 *  - сбой (антибот, ошибка парсера, сеть, expired, invalid_request): карточка остаётся,
 *    повтор не раньше чем через measure-retry-hours.
 *
 * Раунд закрывается, когда не осталось карточек без замера и задач в работе, либо через
 * round-timeout-days. Если живых карточек меньше target - включается донабор (его ведёт
 * QueryGroupSelectionService, он же ставит cycle_finished_at по итогу); иначе cycle_finished_at
 * ставится сразу.
 *
 * Карточка, которую не удавалось замерить stale-days (21) дней, выбывает по причине stale.
 *
 * Удалённая группа лишена состава, поэтому её карточки этот сервис не мерит.
 */
@Service
public class QueryGroupMeasureService {

    private static final Logger log = LoggerFactory.getLogger(QueryGroupMeasureService.class);

    private final QueryGroupRepository groupRepository;
    private final QueryGroupCardRepository memberRepository;
    private final CardWriteService cardWriteService;
    private final ParseTaskProducer parseProducer;
    private final long roundIntervalDays;
    private final long roundTimeoutDays;
    private final long staleDays;
    private final long measureTimeoutHours;
    private final long measureRetryHours;
    private final int batchPerTick;

    public QueryGroupMeasureService(QueryGroupRepository groupRepository,
                                    QueryGroupCardRepository memberRepository,
                                    CardWriteService cardWriteService,
                                    ParseTaskProducer parseProducer,
                                    @Value("${taskmanager.group.round-interval-days:7}") long roundIntervalDays,
                                    @Value("${taskmanager.group.round-timeout-days:3}") long roundTimeoutDays,
                                    @Value("${taskmanager.group.stale-days:21}") long staleDays,
                                    @Value("${taskmanager.group.measure-timeout-hours:24}") long measureTimeoutHours,
                                    @Value("${taskmanager.group.measure-retry-hours:6}") long measureRetryHours,
                                    @Value("${taskmanager.group.measure-batch-per-tick:10}") int batchPerTick) {
        this.groupRepository = groupRepository;
        this.memberRepository = memberRepository;
        this.cardWriteService = cardWriteService;
        this.parseProducer = parseProducer;
        this.roundIntervalDays = roundIntervalDays;
        this.roundTimeoutDays = roundTimeoutDays;
        this.staleDays = staleDays;
        this.measureTimeoutHours = measureTimeoutHours;
        this.measureRetryHours = measureRetryHours;
        this.batchPerTick = batchPerTick;
    }

    /** Один тик: снять зависшие задачи, начать раунды, отправить порцию замеров, закрыть раунды. */
    @Transactional
    public void tick(OffsetDateTime now) {
        OffsetDateTime staleBefore = now.minusDays(staleDays);

        memberRepository.releaseStaleMeasures(now.minusHours(measureTimeoutHours));
        int stale = memberRepository.markStaleGone(staleBefore, now);
        if (stale > 0) {
            log.warn("Группы: {} карточек не замерялись {} дн. - выбыли (stale)", stale, staleDays);
        }

        startRounds(now);
        groupRepository.flush();
        sendDue(now, staleBefore);
        closeRounds(now, staleBefore);
    }

    /** Принадлежит ли результат обхода задаче замера карточки группы. */
    public boolean isMeasureTask(UUID taskId) {
        return taskId != null && memberRepository.existsByMeasureTaskId(taskId);
    }

    @Transactional
    public void handleResult(ParseResultMessage result) {
        MemberRef ref = memberRepository.findMemberByMeasureTask(result.getTaskId()).orElse(null);
        if (ref == null) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now();
        OzonCard card = result.getCard();

        // Ответ без карточки: «карточки нет» или сбой
        if (Boolean.FALSE.equals(result.getOk()) || card == null) {
            if ("product_not_found".equals(result.getErrorCode())) {
                gone(ref, "product_not_found", now);
            } else {
                failure(ref, result);
            }
            return;
        }

        // Страница удалена (404)
        if ("not_found".equals(card.getButtonState())) {
            gone(ref, "not_found", now);
            return;
        }

        // Нет цены (в том числе нет в наличии): цену распарсить нельзя - «карточки нет»
        if (card.getPrice() == null || card.getPrice().getPrice() == null) {
            gone(ref, "no_price", now);
            return;
        }

        try {
            cardWriteService.writeMeasurementAndSnapshot(ref.getCardId(), result.getGeo(), card,
                    result.getParserId() != null ? result.getParserId() : "");
        } catch (Exception e) {
            log.error("Группа id={}, карточка {}: замер не записан: {}",
                    ref.getGroupId(), ref.getCardId(), e.getMessage(), e);
            memberRepository.releaseMeasure(ref.getGroupId(), ref.getCardId());
            return;
        }
        memberRepository.markMeasured(ref.getGroupId(), ref.getCardId(), now);
        log.info("Группа id={}: замер карточки {} записан (parser_id={})",
                ref.getGroupId(), ref.getCardId(), result.getParserId());
    }

    // ---------- Раунды ----------

    // Группа простаивает и прошла неделя с прошлого старта - начинаем раунд
    private void startRounds(OffsetDateTime now) {
        OffsetDateTime threshold = now.minusDays(roundIntervalDays);
        for (QueryGroupEntity g : groupRepository.findByStatus(QueryGroupStatus.ACTIVE)) {
            boolean idle = g.getSelectTaskId() == null && !g.isRefillNeeded()
                    && g.getCycleStartedAt() != null && g.getCycleFinishedAt() != null
                    && !g.getCycleFinishedAt().isBefore(g.getCycleStartedAt());
            if (idle && !g.getCycleStartedAt().isAfter(threshold)) {
                g.setCycleStartedAt(now);
                groupRepository.save(g);
                log.info("Группа id={}: начат недельный замер", g.getId());
            }
        }
    }

    private void sendDue(OffsetDateTime now, OffsetDateTime staleBefore) {
        List<DueMember> due = memberRepository.findDueForMeasure(
                staleBefore, now.minusHours(measureRetryHours), batchPerTick);
        Map<UUID, QueryGroupEntity> groups = new HashMap<>();
        for (DueMember d : due) {
            QueryGroupEntity g = groups.computeIfAbsent(d.getGroupId(),
                    id -> groupRepository.findById(id).orElse(null));
            if (g == null) {
                continue;
            }
            UUID taskId = UUID.randomUUID();
            ParseTaskMessage task = new ParseTaskMessage();
            task.setTaskId(taskId);
            task.setCardId(d.getCardId());
            task.setSku(d.getSku());
            task.setGeo(g.getGeo().getTitle());
            task.setMarketplace(g.getMarketplace().getTitle());
            parseProducer.send(task);            // общая очередь парсинга, без приоритета
            memberRepository.markMeasureSent(g.getId(), d.getCardId(), taskId, now);
        }
    }

    // Раунд закрывается, когда замерять больше нечего (или вышло время)
    private void closeRounds(OffsetDateTime now, OffsetDateTime staleBefore) {
        for (QueryGroupEntity g : groupRepository.findByStatus(QueryGroupStatus.ACTIVE)) {
            OffsetDateTime started = g.getCycleStartedAt();
            boolean inRound = g.getSelectTaskId() == null && !g.isRefillNeeded() && started != null
                    && (g.getCycleFinishedAt() == null || g.getCycleFinishedAt().isBefore(started));
            if (!inRound) {
                continue;
            }
            boolean timedOut = !started.plusDays(roundTimeoutDays).isAfter(now);
            if (!timedOut && (memberRepository.countPendingMeasures(g.getId()) > 0
                    || memberRepository.countUnmeasured(g.getId(), started, staleBefore) > 0)) {
                continue;                        // замеры ещё идут
            }
            long live = memberRepository.countLive(g.getId());
            if (live < g.getTargetCount()) {
                g.setRefillNeeded(true);         // донабор; цикл закончится по его итогу
                g.setRefillAttempts(0);
                log.info("Группа id={}: замер закончен, карточек {} из {} - нужен донабор",
                        g.getId(), live, g.getTargetCount());
            } else {
                g.setCycleFinishedAt(now);
                log.info("Группа id={}: замер закончен, карточек {} - цикл закончен", g.getId(), live);
            }
            groupRepository.save(g);
        }
    }

    // ---------- Исходы замера ----------

    private void gone(MemberRef ref, String reason, OffsetDateTime now) {
        memberRepository.markGone(ref.getGroupId(), ref.getCardId(), reason, now);
        log.info("Группа id={}: карточки {} нет ({}), убрана из группы",
                ref.getGroupId(), ref.getCardId(), reason);
    }

    private void failure(MemberRef ref, ParseResultMessage result) {
        memberRepository.releaseMeasure(ref.getGroupId(), ref.getCardId());
        log.warn("Группа id={}: замер карточки {} не удался (parser_id={}, {}), повтор через {} ч: {}",
                ref.getGroupId(), ref.getCardId(), result.getParserId(), result.getErrorCode(),
                measureRetryHours, result.getError());
    }
}