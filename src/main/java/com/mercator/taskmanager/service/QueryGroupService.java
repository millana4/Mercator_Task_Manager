package com.mercator.taskmanager.service;

import com.mercator.taskmanager.controller.QueryGroupCreateRequest;
import com.mercator.taskmanager.entity.QueryGroupEntity;
import com.mercator.taskmanager.entity.QueryGroupStatus;
import com.mercator.taskmanager.entity.SetEntity;
import com.mercator.taskmanager.repository.QueryGroupCardRepository;
import com.mercator.taskmanager.repository.QueryGroupRepository;
import com.mercator.taskmanager.repository.SetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Приём и удаление заданий групп по поисковым запросам.
 * Создание идемпотентно по externalId: повторная отправка того же задания
 * возвращает уже созданную группу.
 */
@Service
public class QueryGroupService {

    private static final Logger log = LoggerFactory.getLogger(QueryGroupService.class);

    static final int MAX_QUERY_LENGTH = 300;

    private final QueryGroupRepository groupRepository;
    private final QueryGroupCardRepository memberRepository;
    private final SetRepository setRepository;
    private final int targetCount;

    public QueryGroupService(QueryGroupRepository groupRepository,
                             QueryGroupCardRepository memberRepository,
                             SetRepository setRepository,
                             @Value("${taskmanager.group.target-count:40}") int targetCount) {
        this.groupRepository = groupRepository;
        this.memberRepository = memberRepository;
        this.setRepository = setRepository;
        this.targetCount = targetCount;
    }

    @Transactional
    public QueryGroupEntity create(QueryGroupCreateRequest req) {
        if (req.externalId() == null) {
            throw new IllegalArgumentException("Не указан externalId");
        }

        // ---------- 1. Повторная отправка - вернуть уже созданную ----------
        Optional<QueryGroupEntity> existing = groupRepository.findByExternalId(req.externalId());
        if (existing.isPresent()) {
            log.info("Группа external_id={} уже принята (id={}), повторная отправка",
                    req.externalId(), existing.get().getId());
            return existing.get();
        }

        // ---------- 2. Проверка полей ----------
        if (isBlank(req.marketplace()) || isBlank(req.category()) || isBlank(req.geo())) {
            throw new IllegalArgumentException("Не указаны marketplace, category или geo");
        }
        String query = normalizeQuery(req.searchQuery());
        if (query.isEmpty()) {
            throw new IllegalArgumentException("Не указан поисковый запрос");
        }
        if (query.length() > MAX_QUERY_LENGTH) {
            throw new IllegalArgumentException("Поисковый запрос длиннее " + MAX_QUERY_LENGTH + " символов");
        }

        // ---------- 3. Связка должна соответствовать существующему сету ----------
        List<SetEntity> sets = setRepository.findByMarketplaceTitleAndCategoryTitleAndGeoTitle(
                req.marketplace(), req.category(), req.geo());
        if (sets.isEmpty()) {
            throw new IllegalArgumentException("Нет сета для связки "
                    + req.marketplace() + " / " + req.category() + " / " + req.geo());
        }
        // справочники у всех сетов одной связки одинаковые - берём первый
        SetEntity set = sets.get(0);

        // ---------- 4. Сохранение ----------
        QueryGroupEntity group = new QueryGroupEntity();
        group.setMarketplace(set.getMarketplace());
        group.setCategory(set.getCategory());
        group.setGeo(set.getGeo());
        group.setExternalId(req.externalId());
        group.setSearchQuery(query);
        group.setTargetCount(targetCount);
        group.setStatus(QueryGroupStatus.NEW);
        QueryGroupEntity saved = groupRepository.save(group);

        log.info("Группа принята: id={}, external_id={}, {}/{}/{}, запрос «{}»",
                saved.getId(), saved.getExternalId(), req.marketplace(), req.category(),
                req.geo(), query);
        return saved;
    }

    /**
     * Мягкое удаление: статус deleted, состав группы очищается, задача подбора забывается
     * (её опоздавший результат будет пропущен). Карточки и их замеры остаются: ими могут
     * пользоваться другие группы.
     *
     * @return false - группа не найдена
     */
    @Transactional
    public boolean delete(UUID externalId) {
        QueryGroupEntity group = groupRepository.findByExternalId(externalId).orElse(null);
        if (group == null) {
            return false;
        }
        if (QueryGroupStatus.DELETED.equals(group.getStatus())) {
            return true;
        }

        long removed = memberRepository.deleteByGroupId(group.getId());
        group.setStatus(QueryGroupStatus.DELETED);
        group.setDeletedAt(OffsetDateTime.now());
        group.setSelectTaskId(null);
        group.setRefillNeeded(false);

        log.info("Группа удалена: id={}, external_id={}, убрано из состава: {}",
                group.getId(), externalId, removed);
        return true;
    }

    /** Запрос без лишних пробелов: «  платье   для девочки » -> «платье для девочки». */
    static String normalizeQuery(String query) {
        return query == null ? "" : query.trim().replaceAll("\\s+", " ");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}