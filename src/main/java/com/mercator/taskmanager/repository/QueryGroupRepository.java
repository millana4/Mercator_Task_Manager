package com.mercator.taskmanager.repository;

import com.mercator.taskmanager.entity.QueryGroupEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Доступ к группам по поисковым запросам. */
@Repository
public interface QueryGroupRepository extends JpaRepository<QueryGroupEntity, UUID> {

    // Группа по id из сервиса аналитики.
    Optional<QueryGroupEntity> findByExternalId(UUID externalId);

    // Маршрутизация результатов подбора: принадлежит ли task_id задаче группы.
    boolean existsBySelectTaskId(UUID selectTaskId);

    Optional<QueryGroupEntity> findBySelectTaskId(UUID selectTaskId);

    // Группы в статусе - для планировщика.
    List<QueryGroupEntity> findByStatus(String status);

    // Группы с задачей подбора (в очереди или у парсера)
    List<QueryGroupEntity> findBySelectTaskIdIsNotNull();

    // Группы, которым нужен донабор
    List<QueryGroupEntity> findByRefillNeededTrue();
}