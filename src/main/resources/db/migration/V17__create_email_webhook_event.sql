-- Event webhook Brevo nhận về: append-only, chỉ INSERT, không UPDATE/DELETE.
CREATE TABLE email_webhook_event (
    id          BIGSERIAL PRIMARY KEY,
    event       VARCHAR(50)  NOT NULL,   -- delivered / hard_bounce / deferred ... (giá trị payload Brevo)
    email       VARCHAR(255) NOT NULL,
    message_id  VARCHAR(255) NOT NULL,   -- trường "message-id" của payload Brevo
    ts_event    BIGINT,                  -- trường "ts_event": epoch GIÂY UTC (chú ý: không phải ms)
    raw         JSONB        NOT NULL,   -- payload gốc nguyên vẹn — debug/replay về sau
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    -- Khóa idempotent. Một email có NHIỀU event khác nhau (delivered + opened + ...)
    -- nên dedupe theo CẶP (message_id, event), không phải message_id một mình.
    CONSTRAINT uq_email_webhook_event UNIQUE (message_id, event)
);