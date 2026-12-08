package com.mercator.taskmanager.integration;

import com.mercator.taskmanager.clickhouse.CardSnapshotRepository;
import com.mercator.taskmanager.clickhouse.MeasurementRepository;
import com.mercator.taskmanager.entity.CardEntity;
import com.mercator.taskmanager.entity.QueryGroupCardEntity;
import com.mercator.taskmanager.entity.QueryGroupEntity;
import com.mercator.taskmanager.entity.QueryGroupStatus;
import com.mercator.taskmanager.repository.CardRepository;
import com.mercator.taskmanager.repository.QueryGroupCardRepository;
import com.mercator.taskmanager.repository.QueryGroupRepository;
import com.mercator.taskmanager.service.ReferenceResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Группы по запросам: хранение группы и состава, маршрутизация по task_id замера
 * и главное правило - карточки групп не попадают в потоковый обход (IN_WORK).
 */
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class QueryGroupStorageTest extends PostgresTestBase {

    private static final String GEO = "Группы-тест";
    private static final String CATEGORY = "kids_clothing";

    @MockitoBean MeasurementRepository measurementRepository;
    @MockitoBean CardSnapshotRepository snapshotRepository;

    @Autowired ReferenceResolver references;
    @Autowired QueryGroupRepository groups;
    @Autowired QueryGroupCardRepository members;
    @Autowired CardRepository cards;

    private final String prefix = "QG" + System.nanoTime();

    @Test
    void groupIsSavedWithDefaults() {
        QueryGroupEntity group = group("платье для девочки");

        QueryGroupEntity saved = groups.findByExternalId(group.getExternalId()).orElseThrow();
        assertEquals(QueryGroupStatus.NEW, saved.getStatus());
        assertEquals(40, saved.getTargetCount());
        assertFalse(saved.isRefillNeeded());
        assertEquals(0, saved.getRefillAttempts());
        assertNull(saved.getSelectTaskId());
    }

    @Test
    void externalIdIsUnique() {
        QueryGroupEntity first = group("платье для девочки");

        QueryGroupEntity duplicate = newGroup("другой запрос");
        duplicate.setExternalId(first.getExternalId());

        assertThrows(DataIntegrityViolationException.class, () -> groups.saveAndFlush(duplicate));
    }

    @Test
    void sameCardCannotBeInGroupTwice() {
        QueryGroupEntity group = group("платье для девочки");
        CardEntity card = card("1");
        member(group, card);

        QueryGroupCardEntity again = new QueryGroupCardEntity();
        again.setGroup(group);
        again.setCard(card);

        assertThrows(DataIntegrityViolationException.class, () -> members.saveAndFlush(again));
    }

    @Test
    void memberStartsLiveAndIsFoundByMeasureTask() {
        QueryGroupEntity group = group("платье для девочки");
        QueryGroupCardEntity member = member(group, card("2"));
        UUID taskId = UUID.randomUUID();
        member.setMeasureTaskId(taskId);
        members.saveAndFlush(member);

        assertEquals(QueryGroupCardEntity.LIVE, member.getState());
        assertTrue(members.existsByMeasureTaskId(taskId));
        assertEquals(member.getId(), members.findByMeasureTaskId(taskId).orElseThrow().getId());
        assertFalse(members.existsByMeasureTaskId(UUID.randomUUID()));
    }

    @Test
    void goneCardsAreNotCountedAsLive() {
        QueryGroupEntity group = group("платье для девочки");
        member(group, card("3"));
        QueryGroupCardEntity gone = member(group, card("4"));
        gone.setState(QueryGroupCardEntity.GONE);
        members.saveAndFlush(gone);

        assertEquals(1, members.countByGroupIdAndState(group.getId(), QueryGroupCardEntity.LIVE));
        assertEquals(1, members.countByGroupIdAndState(group.getId(), QueryGroupCardEntity.GONE));
    }

    @Test
    void groupCardsAreNotInTheStreamingCrawl() {
        Short marketplaceId = references.marketplace("ozon").getId();
        long before = cards.countActiveInCategory(marketplaceId, CATEGORY);

        QueryGroupEntity group = group("платье для девочки");
        member(group, card("5"));
        member(group, card("6"));

        // карточки активны, но не в страте и не в нише: потоковый обход их не видит
        assertEquals(before, cards.countActiveInCategory(marketplaceId, CATEGORY));
    }

    // ---------- Данные теста ----------
    private QueryGroupEntity newGroup(String query) {
        QueryGroupEntity group = new QueryGroupEntity();
        group.setMarketplace(references.marketplace("ozon"));
        group.setCategory(references.category(CATEGORY));
        group.setGeo(references.geo(GEO));
        group.setExternalId(UUID.randomUUID());
        group.setSearchQuery(query);
        return group;
    }

    private QueryGroupEntity group(String query) {
        return groups.saveAndFlush(newGroup(query));
    }

    private CardEntity card(String suffix) {
        CardEntity card = new CardEntity();
        card.setMarketplaceId(references.marketplace("ozon").getId());
        card.setSku(prefix + suffix);
        card.setStatus("active");
        card.setFailedAttempts(0);
        return cards.saveAndFlush(card);
    }

    private QueryGroupCardEntity member(QueryGroupEntity group, CardEntity card) {
        QueryGroupCardEntity member = new QueryGroupCardEntity();
        member.setGroup(group);
        member.setCard(card);
        return members.saveAndFlush(member);
    }
}