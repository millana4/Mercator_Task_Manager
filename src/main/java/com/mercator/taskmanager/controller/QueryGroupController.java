package com.mercator.taskmanager.controller;

import com.mercator.taskmanager.entity.QueryGroupEntity;
import com.mercator.taskmanager.entity.QueryGroupStatus;
import com.mercator.taskmanager.service.QueryGroupService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Задания групп по поисковым запросам от сервиса аналитики.
 *
 * POST   /api/v1/query_groups              - принять задание (202), повторная отправка идемпотентна
 * DELETE /api/v1/query_groups/{externalId} - удалить группу (мягко)
 */
@RestController
@RequestMapping("/api/v1/query_groups")
public class QueryGroupController {

    private final QueryGroupService groupService;

    public QueryGroupController(QueryGroupService groupService) {
        this.groupService = groupService;
    }

    @PostMapping
    public ResponseEntity<?> create(@RequestBody QueryGroupCreateRequest request) {
        try {
            QueryGroupEntity group = groupService.create(request);
            return ResponseEntity.accepted().body(Map.of(
                    "groupId", group.getId().toString(),
                    "externalId", group.getExternalId().toString(),
                    "status", group.getStatus()
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/{externalId}")
    public ResponseEntity<?> delete(@PathVariable("externalId") UUID externalId) {
        if (!groupService.delete(externalId)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Группа не найдена: " + externalId));
        }
        return ResponseEntity.ok(Map.of(
                "externalId", externalId.toString(),
                "status", QueryGroupStatus.DELETED
        ));
    }
}