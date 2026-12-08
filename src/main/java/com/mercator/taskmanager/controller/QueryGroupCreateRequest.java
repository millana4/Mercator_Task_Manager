package com.mercator.taskmanager.controller;

import java.util.UUID;

/**
 * Задание группы по поисковому запросу от сервиса аналитики.
 * marketplace / category / geo - названия из справочников ядра (ozon, clothing,
 * Санкт-Петербург). searchQuery - готовый запрос: уровень 4 + уровень 3.
 */
public record QueryGroupCreateRequest(
        UUID externalId,
        String marketplace,
        String category,
        String geo,
        String searchQuery) {
}