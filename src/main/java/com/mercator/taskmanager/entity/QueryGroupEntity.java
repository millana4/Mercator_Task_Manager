package com.mercator.taskmanager.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.annotations.UuidGenerator;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Группа по поисковому запросу — задание пользователя из сервиса аналитики.
 * Признаки те же, что у ниши: маркетплейс (канал Redis), категория (логика подбора), гео.
 * Референса и сета нет: состав — карточки, которые парсер нашёл по запросу.
 *
 * Состав — query_group_card (не niche_card и не stratum_card, поэтому потоковый обход
 * эти карточки не меряет). Ход подбора: select_task_id — текущая задача;
 * refill_needed / refill_attempts — донабор после недельного замера.
 */
@Entity
@Table(name = "query_group")
@Getter
@Setter
public class QueryGroupEntity {

    @Id
    @UuidGenerator
    @Column(nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "marketplace_id", nullable = false)
    private MarketplaceEntity marketplace;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "category_id", nullable = false)
    private CategoryEntity category;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "geo_id", nullable = false)
    private GeoEntity geo;

    // id группы в сервисе аналитики
    @Column(name = "external_id", nullable = false, unique = true)
    private UUID externalId;

    @Column(name = "search_query", nullable = false)
    private String searchQuery;

    @Column(name = "target_count", nullable = false)
    private Integer targetCount = 40;

    @Column(nullable = false)
    private String status = QueryGroupStatus.NEW;

    // причина статуса failed
    @Column
    private String error;

    @Column(name = "select_task_id")
    private UUID selectTaskId;

    @Column(name = "select_requested_at")
    private OffsetDateTime selectRequestedAt;

    @Column(name = "refill_needed", nullable = false)
    private boolean refillNeeded;

    @Column(name = "refill_attempts", nullable = false)
    private int refillAttempts;

    @Column(name = "cycle_started_at")
    private OffsetDateTime cycleStartedAt;

    @Column(name = "cycle_finished_at")
    private OffsetDateTime cycleFinishedAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    @Column(name = "deleted_at")
    private OffsetDateTime deletedAt;
}