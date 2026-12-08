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
import org.hibernate.annotations.UuidGenerator;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Карточка в составе группы. state: live — карточка в группе и участвует в недельном замере;
 * gone — «карточки нет» (цену не получить: страница удалена, нет в наличии), её больше
 * не парсят, а группе нужен донабор. Сбои парсера и сети состояние не меняют.
 *
 * last_ok_at — последний замер с ценой в недельном цикле: недельный планировщик парсит
 * только карточки, которые парсились на прошлой неделе. measure_task_id — задача замера
 * в работе: по ней результат находит свою карточку группы.
 */
@Entity
@Table(name = "query_group_card")
@Getter
@Setter
public class QueryGroupCardEntity {

    public static final String LIVE = "live";
    public static final String GONE = "gone";

    @Id
    @UuidGenerator
    @Column(nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "group_id", nullable = false)
    private QueryGroupEntity group;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "card_id", nullable = false)
    private CardEntity card;

    @Column(nullable = false)
    private String state = LIVE;

    @Column(name = "added_at", nullable = false)
    private OffsetDateTime addedAt = OffsetDateTime.now();

    @Column(name = "gone_at")
    private OffsetDateTime goneAt;

    @Column(name = "gone_reason")
    private String goneReason;

    @Column(name = "last_ok_at")
    private OffsetDateTime lastOkAt;

    @Column(name = "measure_task_id")
    private UUID measureTaskId;

    @Column(name = "measure_requested_at")
    private OffsetDateTime measureRequestedAt;
}