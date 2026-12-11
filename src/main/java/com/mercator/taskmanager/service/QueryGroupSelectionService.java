package com.mercator.taskmanager.service;

import com.mercator.taskmanager.contract.Ozon.ExcludedCard;
import com.mercator.taskmanager.contract.Ozon.OzonCard;
import com.mercator.taskmanager.entity.CardEntity;
import com.mercator.taskmanager.entity.QueryGroupEntity;
import com.mercator.taskmanager.entity.QueryGroupStatus;
import com.mercator.taskmanager.redis.SelectResultMessage;
import com.mercator.taskmanager.redis.SelectTaskMessage;
import com.mercator.taskmanager.redis.SelectTaskProducer;
import com.mercator.taskmanager.repository.QueryGroupCardRepository;
import com.mercator.taskmanager.repository.QueryGroupRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Подбор карточек групп по запросам.
 *
 * Слот: подбор групп идёт по одному запросу за раз в каждой связке маркетплейс + категория +
 * регион (сейчас Ozon + Детская одежда + СПб). Отправили задачу группы - ждём ответа
 * select-timeout-minutes (3 часа). Ответа нет - слот свободен, уходит следующая группа,
 * а прежняя задача остаётся в очереди: если её ответ придёт позже, карточки записываются.
 * Совсем потерянной задача считается через lost-hours (24 ч): тогда она снимается,
 * группа снова ждёт отправки.
 *
 * Приоритета в очереди парсеров нет: задача группы - обычная отправка в общую очередь подбора.
 *
 * Донабор нужен в двух случаях:
 *  - первый подбор вернул меньше min-count (26): донабор сразу, не больше max-refill-attempts раз;
 *    не помогло - группа всё равно active: найденные карточки остаются, их меряет недельный
 *    замер, цены аналитика не показывает (карточек с ценой меньше минимума), а через неделю
 *    замер сам запускает новый донабор;
 *  - после недельного замера карточек в группе меньше target (40): донабор на недостающее
 *    (включает QueryGroupMeasureService, выставляя refill_needed), до target, не больше
 *    max-refill-attempts раз.
 * Набралось от 26 до 39 при первом подборе - группа active, донабора сейчас нет.
 *
 * Сколько карточек вернул каждый ответ подбора и сколько из них записано, пишется в лог
 * (handleResult), в том числе когда карточек мало или нет совсем.
 *
 * Когда подбор или донабор закончен, в группе ставится cycle_finished_at: по этой отметке
 * аналитика решает, что пора считать цены. Во время донабора отметка не обновляется.
 *
 * Цены: карточка пишется вместе с первым замером (CardWriteService.saveGroupCard),
 * в составе группы сразу ставится last_ok_at.
 */
@Service
public class QueryGroupSelectionService {

    private static final Logger log = LoggerFactory.getLogger(QueryGroupSelectionService.class);

    /** Детская одежда: без приставки Ozon подбирает взрослые вещи и одежду для животных. */
    static final String KIDS_CATEGORY = "kids_clothing";
    static final String KIDS_QUERY_PREFIX = "Детские";

    private final QueryGroupRepository groupRepository;
    private final QueryGroupCardRepository memberRepository;
    private final CardWriteService cardWriteService;
    private final SelectTaskProducer producer;
    private final int minCount;
    private final int maxRefillAttempts;
    private final long slotMinutes;
    private final long lostHours;
    private final long retryDelayMinutes;

    public QueryGroupSelectionService(QueryGroupRepository groupRepository,
                                      QueryGroupCardRepository memberRepository,
                                      CardWriteService cardWriteService,
                                      SelectTaskProducer producer,
                                      @Value("${taskmanager.group.min-count:26}") int minCount,
                                      @Value("${taskmanager.group.max-refill-attempts:3}") int maxRefillAttempts,
                                      @Value("${taskmanager.group.select-timeout-minutes:180}") long slotMinutes,
                                      @Value("${taskmanager.group.select-lost-hours:24}") long lostHours,
                                      @Value("${taskmanager.group.select-retry-delay-minutes:30}") long retryDelayMinutes) {
        this.groupRepository = groupRepository;
        this.memberRepository = memberRepository;
        this.cardWriteService = cardWriteService;
        this.producer = producer;
        this.minCount = minCount;
        this.maxRefillAttempts = maxRefillAttempts;
        this.slotMinutes = slotMinutes;
        this.lostHours = lostHours;
        this.retryDelayMinutes = retryDelayMinutes;
    }

    /** Один тик планировщика. */
    @Transactional
    public void tick(OffsetDateTime now) {
        releaseLost(now);
        Set<String> busy = busySlots(now);
        for (QueryGroupEntity g : waitingOldestFirst(now)) {
            if (busy.add(slotOf(g))) {            // слот связки свободен - отправляем и занимаем
                send(g, now);
            }
        }
    }

    /** Принадлежит ли результат подбора задаче какой-либо группы. */
    public boolean isSelectTask(UUID taskId) {
        return taskId != null && groupRepository.existsBySelectTaskId(taskId);
    }

    @Transactional
    public void handleResult(SelectResultMessage result) {
        QueryGroupEntity group = groupRepository.findBySelectTaskId(result.getTaskId()).orElse(null);
        if (group == null) {
            return;      // группа удалена или задача снята как потерянная
        }
        group.setSelectTaskId(null);

        if (Boolean.FALSE.equals(result.getOk())) {
            // сбой парсера или сети: не попытка донабора, повтор через паузу
            group.setError("Подбор не удался: " + result.getError());
            if (QueryGroupStatus.SELECTING.equals(group.getStatus())) {
                group.setStatus(QueryGroupStatus.NEW);
            }
            groupRepository.save(group);
            log.warn("Группа id={}: подбор не удался (parser_id={}), повтор через {} мин: {}",
                    group.getId(), result.getParserId(), retryDelayMinutes, result.getError());
            return;
        }

        int returned = result.getCards() == null ? 0 : result.getCards().size();
        int added = addCards(group, result);
        log.info("Группа id={}: ответ подбора (parser_id={}): вернулось {} карточек, "
                        + "новых записано {}, в группе теперь {}",
                group.getId(), result.getParserId(), returned, added,
                memberRepository.countLive(group.getId()));
        finish(group, added);
        groupRepository.save(group);
    }

    // ---------- Итог ответа ----------

    private void finish(QueryGroupEntity group, int added) {
        long live = memberRepository.countLive(group.getId());
        boolean first = QueryGroupStatus.SELECTING.equals(group.getStatus());   // ещё ни разу не набралась
        // первый подбор довольствуется минимумом, недельный донабор добирает до target
        long goal = first ? minCount : group.getTargetCount();
        group.setSelectRequestedAt(null);        // следующая отправка - без паузы
        group.setError(null);

        if (live >= goal) {
            group.setStatus(QueryGroupStatus.ACTIVE);
            group.setRefillNeeded(false);
            group.setRefillAttempts(0);
            group.setCycleFinishedAt(OffsetDateTime.now());   // цикл закончен: можно считать цены
            log.info("Группа id={}: набрано {} из {}", group.getId(), live, group.getTargetCount());
            return;
        }

        // цель не достигнута: донабор, пока есть попытки и выдача даёт новое
        if (added > 0 && group.getRefillAttempts() < maxRefillAttempts) {
            group.setStatus(first ? QueryGroupStatus.SELECTING : QueryGroupStatus.ACTIVE);
            group.setRefillNeeded(true);
            group.setRefillAttempts(group.getRefillAttempts() + 1);
            log.info("Группа id={}: набрано {} (цель {}), донабор {} из {}",
                    group.getId(), live, goal, group.getRefillAttempts(), maxRefillAttempts);
            return;
        }

        // донабор закончен: выдача исчерпана или попытки вышли
        group.setRefillNeeded(false);
        if (live >= minCount) {
            group.setStatus(QueryGroupStatus.ACTIVE);
            group.setCycleFinishedAt(OffsetDateTime.now());
            log.info("Группа id={}: итог {} карточек из {} - достаточно (минимум {})",
                    group.getId(), live, group.getTargetCount(), minCount);
        } else {
            // меньше минимума и при первом подборе, и при недельном донаборе: группа не падает.
            // Карточки остаются, недельный замер их меряет, а через неделю он же запускает донабор.
            // Цены аналитика не покажет: карточек с ценой меньше минимума.
            group.setStatus(QueryGroupStatus.ACTIVE);
            group.setCycleFinishedAt(OffsetDateTime.now());
            group.setError("В группе " + live + " карточек, меньше минимума " + minCount);
            log.warn("Группа id={}: в группе {} карточек, меньше минимума {} - active, "
                            + "повторный донабор через неделю",
                    group.getId(), live, minCount);
        }
    }

    // ---------- Слот и очередь групп ----------

    // Занятые слоты: связки маркетплейс + категория + регион, где есть задача группы,
    // отправленная меньше slotMinutes назад
    private Set<String> busySlots(OffsetDateTime now) {
        OffsetDateTime threshold = now.minusMinutes(slotMinutes);
        Set<String> busy = new HashSet<>();
        for (QueryGroupEntity g : groupRepository.findBySelectTaskIdIsNotNull()) {
            if (g.getSelectRequestedAt() != null && g.getSelectRequestedAt().isAfter(threshold)) {
                busy.add(slotOf(g));
            }
        }
        return busy;
    }

    // Ждущие отправки группы (новые и те, кому нужен донабор), самые старые первыми
    private List<QueryGroupEntity> waitingOldestFirst(OffsetDateTime now) {
        Map<UUID, QueryGroupEntity> waiting = new LinkedHashMap<>();
        for (QueryGroupEntity g : groupRepository.findByStatus(QueryGroupStatus.NEW)) {
            if (ready(g, now)) {
                waiting.put(g.getId(), g);
            }
        }
        for (QueryGroupEntity g : groupRepository.findByRefillNeededTrue()) {
            boolean working = QueryGroupStatus.ACTIVE.equals(g.getStatus())
                    || QueryGroupStatus.SELECTING.equals(g.getStatus());
            if (working && ready(g, now)) {
                waiting.put(g.getId(), g);
            }
        }
        return waiting.values().stream()
                .sorted(Comparator.comparing(QueryGroupEntity::getCreatedAt))
                .toList();
    }

    // Можно отправлять: задачи нет в работе и прошла пауза после прошлой неудачи
    private boolean ready(QueryGroupEntity g, OffsetDateTime now) {
        return g.getSelectTaskId() == null
                && (g.getSelectRequestedAt() == null
                || g.getSelectRequestedAt().isBefore(now.minusMinutes(retryDelayMinutes)));
    }

    // Слот группы: маркетплейс + категория + регион
    private static String slotOf(QueryGroupEntity g) {
        return g.getMarketplace().getId() + ":" + g.getCategory().getId() + ":" + g.getGeo().getId();
    }

    // Задача не вернулась за lostHours: снимаем, группа снова ждёт отправки
    private void releaseLost(OffsetDateTime now) {
        OffsetDateTime threshold = now.minusHours(lostHours);
        for (QueryGroupEntity g : groupRepository.findBySelectTaskIdIsNotNull()) {
            if (g.getSelectRequestedAt() != null && !g.getSelectRequestedAt().isBefore(threshold)) {
                continue;
            }
            producer.removeByTaskId(
                    producer.queueKey(g.getMarketplace().getTitle(), g.getGeo().getTitle()),
                    g.getSelectTaskId());
            log.warn("Группа id={}: ответ на задачу {} не пришёл за {} ч, задача снята",
                    g.getId(), g.getSelectTaskId(), lostHours);
            g.setSelectTaskId(null);
            g.setSelectRequestedAt(null);
            g.setError("Подбор не ответил за " + lostHours + " ч");
            if (QueryGroupStatus.SELECTING.equals(g.getStatus())) {
                g.setStatus(QueryGroupStatus.NEW);
            }
            groupRepository.save(g);
        }
    }

    // ---------- Отправка и запись ----------

    /**
     * Запрос подбора: у детской одежды перед запросом группы всегда стоит «Детские»
     * («Брюки флисовые Термобелье, флис» -> «Детские Брюки флисовые Термобелье, флис»).
     * Сам запрос группы не меняется, замеры идут по артикулам.
     */
    public static String selectionQuery(String category, String groupQuery) {
        return KIDS_CATEGORY.equals(category) ? KIDS_QUERY_PREFIX + " " + groupQuery : groupQuery;
    }

    private void send(QueryGroupEntity group, OffsetDateTime now) {
        List<ExcludedCard> exclude = new ArrayList<>();
        for (String sku : memberRepository.skusOfGroup(group.getId())) {
            ExcludedCard ex = new ExcludedCard();
            ex.setSku(sku);
            exclude.add(ex);
        }
        long live = memberRepository.countLive(group.getId());
        int count = (int) Math.max(1, group.getTargetCount() - live);

        UUID taskId = UUID.randomUUID();
        SelectTaskMessage task = new SelectTaskMessage();
        task.setTaskId(taskId);
        task.setSetId(null);
        task.setStratumId(null);
        task.setGeo(group.getGeo().getTitle());
        task.setMarketplace(group.getMarketplace().getTitle());
        task.setCategory(group.getCategory().getTitle());
        String query = selectionQuery(group.getCategory().getTitle(), group.getSearchQuery());
        task.setQuery(query);
        task.setCount(count);
        task.setIsSeasonal(false);
        task.setBaseShare(null);
        task.setExclude(exclude);

        producer.send(task);                      // общая очередь подбора, без приоритета

        if (QueryGroupStatus.NEW.equals(group.getStatus())) {
            group.setStatus(QueryGroupStatus.SELECTING);
            group.setCycleStartedAt(now);         // с этого дня идут недели
        }
        group.setSelectTaskId(taskId);
        group.setSelectRequestedAt(now);
        groupRepository.save(group);
        log.info("Группа id={}: отправлен подбор «{}», count={}, exclude={}, task_id={}",
                group.getId(), query, count, exclude.size(), taskId);
    }

    private int addCards(QueryGroupEntity group, SelectResultMessage result) {
        if (result.getCards() == null) {
            return 0;
        }
        Set<String> known = new HashSet<>(memberRepository.skusOfGroup(group.getId()));
        long live = memberRepository.countLive(group.getId());
        String geo = group.getGeo().getTitle();
        String parserId = result.getParserId() != null ? result.getParserId() : "";

        int added = 0;
        for (OzonCard card : result.getCards()) {
            if (live >= group.getTargetCount()) {
                break;
            }
            if (card.getSku() == null || !known.add(card.getSku())) {
                continue;
            }
            try {
                // карточка и первый замер (цена) пишутся сразу
                CardEntity saved = cardWriteService.saveGroupCard(group, geo, card, parserId);
                memberRepository.addMember(group.getId(), saved.getId());
                live++;
                added++;
            } catch (Exception e) {
                log.error("Группа id={}: карточка sku={} не записана: {}",
                        group.getId(), card.getSku(), e.getMessage(), e);
            }
        }
        return added;
    }
}