package com.mercator.taskmanager.entity;

/**
 * Статусы группы по поисковому запросу. Совпадают с ограничением
 * query_group_status_check в базе.
 */
public final class QueryGroupStatus {

    public static final String NEW = "new";             // задание принято, подбор не начат
    public static final String SELECTING = "selecting"; // задача подбора (или донабора) в работе
    public static final String ACTIVE = "active";       // состав набран, идёт недельный замер
    public static final String FAILED = "failed";       // подобрать не удалось
    public static final String DELETED = "deleted";     // группа удалена

    private QueryGroupStatus() {
    }
}