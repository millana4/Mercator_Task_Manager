package com.mercator.taskmanager.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/** Раз в тик отправляет подбор групп по запросам (одна задача за раз в каждой связке). */
@Component
public class QueryGroupScheduler {

    private static final Logger log = LoggerFactory.getLogger(QueryGroupScheduler.class);

    private final QueryGroupSelectionService selectionService;

    public QueryGroupScheduler(QueryGroupSelectionService selectionService) {
        this.selectionService = selectionService;
    }

    @Scheduled(fixedDelayString = "${taskmanager.group.scheduler-interval-ms:30000}")
    public void tick() {
        try {
            selectionService.tick(OffsetDateTime.now());
        } catch (Exception e) {
            log.error("Тик планировщика групп не выполнен: {}", e.getMessage(), e);
        }
    }
}