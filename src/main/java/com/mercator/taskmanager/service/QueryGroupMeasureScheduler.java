package com.mercator.taskmanager.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/** Недельный замер карточек групп: раз в минуту продвигает раунды и отправляет порцию замеров. */
@Component
public class QueryGroupMeasureScheduler {

    private static final Logger log = LoggerFactory.getLogger(QueryGroupMeasureScheduler.class);

    private final QueryGroupMeasureService measureService;

    public QueryGroupMeasureScheduler(QueryGroupMeasureService measureService) {
        this.measureService = measureService;
    }

    @Scheduled(fixedDelayString = "${taskmanager.group.measure-interval-ms:60000}")
    public void tick() {
        try {
            measureService.tick(OffsetDateTime.now());
        } catch (Exception e) {
            log.error("Тик недельного замера групп не выполнен: {}", e.getMessage(), e);
        }
    }
}