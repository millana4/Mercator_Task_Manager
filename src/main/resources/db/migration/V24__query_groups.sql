-- V24: группы по поисковым запросам («Мой ассортимент»).
-- query_group      — задание группы (приходит из сервиса аналитики): запрос, регион,
--                    ход подбора и недельного замера;
-- query_group_card — состав группы. Это НЕ niche_card и НЕ stratum_card: карточки групп
--                    не входят в потоковый обход (CardRepository.IN_WORK), их раз в неделю
--                    меряет отдельный планировщик групп.

-- ---------- 1. Группа ----------
CREATE TABLE query_group (
    id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    marketplace_id      smallint NOT NULL REFERENCES marketplace(id),
    category_id         smallint NOT NULL REFERENCES category(id),
    geo_id              smallint NOT NULL REFERENCES geo(id),
    external_id         uuid NOT NULL UNIQUE,      -- id группы в сервисе аналитики
    search_query        text NOT NULL,             -- запрос: уровень 4 + уровень 3
    target_count        integer NOT NULL DEFAULT 40,
    status              text NOT NULL DEFAULT 'new',
    error               text,                      -- причина статуса failed
    select_task_id      uuid,                      -- текущая задача подбора (первичного или донабора)
    select_requested_at timestamptz,               -- когда она отправлена
    refill_needed       boolean NOT NULL DEFAULT false,  -- после замера не хватило карточек
    refill_attempts     integer NOT NULL DEFAULT 0,      -- попыток донабора в текущем цикле
    cycle_started_at    timestamptz,               -- начало последнего недельного замера
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    deleted_at          timestamptz,
    CONSTRAINT query_group_count_check CHECK (target_count > 0),
    CONSTRAINT query_group_status_check
        CHECK (status IN ('new', 'selecting', 'active', 'failed', 'deleted'))
);
CREATE INDEX idx_query_group_status ON query_group(status);

-- ---------- 2. Состав группы ----------
CREATE TABLE query_group_card (
    id                   uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    group_id             uuid NOT NULL REFERENCES query_group(id) ON DELETE CASCADE,
    card_id              uuid NOT NULL REFERENCES card(id) ON DELETE CASCADE,
    state                text NOT NULL DEFAULT 'live',  -- live | gone (карточки нет: больше не парсим)
    added_at             timestamptz NOT NULL DEFAULT now(),
    gone_at              timestamptz,
    gone_reason          text,
    last_ok_at           timestamptz,                   -- последний замер с ценой в недельном цикле
    measure_task_id      uuid,                          -- задача замера в работе
    measure_requested_at timestamptz,
    CONSTRAINT query_group_card_unique UNIQUE (group_id, card_id),
    CONSTRAINT query_group_card_state_check CHECK (state IN ('live', 'gone'))
);
CREATE INDEX idx_query_group_card_group ON query_group_card(group_id, state);
-- по task_id результат замера находит свою карточку группы
CREATE UNIQUE INDEX idx_query_group_card_task ON query_group_card(measure_task_id)
    WHERE measure_task_id IS NOT NULL;