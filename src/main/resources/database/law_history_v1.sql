BEGIN;

CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;
CREATE SCHEMA IF NOT EXISTS law_history;

CREATE TABLE IF NOT EXISTS law_history.version (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    law_id text NOT NULL,
    mst text NOT NULL,
    effective_on date NOT NULL,
    name text NOT NULL,
    status text NOT NULL,
    publication_on date,
    publication_number text,
    document_hash text NOT NULL,
    UNIQUE (mst, effective_on)
);

CREATE INDEX IF NOT EXISTS law_history_version_lookup
    ON law_history.version (law_id, effective_on DESC, publication_on DESC);

CREATE TABLE IF NOT EXISTS law_history.coverage (
    law_id text NOT NULL,
    starts_on date NOT NULL,
    ends_on date NOT NULL,
    CHECK (starts_on <= ends_on),
    PRIMARY KEY (law_id, starts_on, ends_on)
);

CREATE TABLE IF NOT EXISTS law_history.article (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    law_id text NOT NULL,
    content_hash text NOT NULL,
    body jsonb NOT NULL,
    title text NOT NULL,
    search_text text NOT NULL,
    UNIQUE (law_id, content_hash)
);

-- 가지번호는 '제10조의2' 형식으로 표시합니다.
UPDATE law_history.article
SET title = regexp_replace(title, '^제([0-9]+)의([0-9]+)조', '제\1조의\2')
WHERE title ~ '^제[0-9]+의[0-9]+조';

CREATE INDEX IF NOT EXISTS law_history_article_title_trgm
    ON law_history.article USING gin (title public.gin_trgm_ops);

CREATE INDEX IF NOT EXISTS law_history_article_text_trgm
    ON law_history.article USING gin (search_text public.gin_trgm_ops);

CREATE TABLE IF NOT EXISTS law_history.version_article (
    version_id bigint NOT NULL REFERENCES law_history.version(id),
    position integer NOT NULL CHECK (position > 0),
    article_id bigint NOT NULL REFERENCES law_history.article(id),
    source_metadata jsonb NOT NULL,
    PRIMARY KEY (version_id, position)
);

CREATE INDEX IF NOT EXISTS law_history_version_article_lookup
    ON law_history.version_article (article_id, version_id);

CREATE OR REPLACE FUNCTION law_history.store_document(document jsonb)
RETURNS bigint
LANGUAGE plpgsql
AS $$
DECLARE
    version_id bigint;
    stored_hash text;
BEGIN
    -- 동일한 판본의 동시 실행을 직렬화합니다.
    PERFORM pg_advisory_xact_lock(hashtextextended(
        (document->>'mst') || ':' || (document->>'effective_on'), 0));
    SELECT v.id, v.document_hash INTO version_id, stored_hash
    FROM law_history.version v
    WHERE v.mst = document->>'mst' AND v.effective_on = (document->>'effective_on')::date;

    IF FOUND THEN
        IF stored_hash <> document->>'document_hash' THEN
            RAISE EXCEPTION '이미 저장된 판본의 조문 또는 출처가 변경되었습니다. MST %, 시행일 %',
                document->>'mst', document->>'effective_on';
        END IF;
        RETURN version_id;
    END IF;

    INSERT INTO law_history.version
        (law_id, mst, effective_on, name, status, publication_on, publication_number, document_hash)
    VALUES
        (document->>'law_id', document->>'mst', (document->>'effective_on')::date,
         document->>'name', document->>'status', (document->>'publication_on')::date,
         document->>'publication_number', document->>'document_hash')
    RETURNING id INTO version_id;

    INSERT INTO law_history.article (law_id, content_hash, body, title, search_text)
    SELECT document->>'law_id', item->>'hash', item->'body',
           regexp_replace(item->>'title', '^제([0-9]+)의([0-9]+)조', '제\1조의\2'),
           item->>'text'
    FROM jsonb_array_elements(document->'articles') item
    ORDER BY item->>'hash'
    ON CONFLICT (law_id, content_hash) DO NOTHING;

    INSERT INTO law_history.version_article (version_id, position, article_id, source_metadata)
    SELECT version_id, item.position::integer, a.id, item.value->'metadata'
    FROM jsonb_array_elements(document->'articles') WITH ORDINALITY item(value, position)
    JOIN law_history.article a
        ON a.law_id = document->>'law_id' AND a.content_hash = item.value->>'hash';

    RETURN version_id;
END;
$$;

COMMIT;
