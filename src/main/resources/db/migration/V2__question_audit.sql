-- One row per answered question: who asked, when, through which channel (REST API or MCP), with
-- which audiences, and which documents the answer cited.
-- The question is stored as a SHA-256 hash, not as text, and the answer text is not stored:
-- questions can contain personal data, and this table is kept long and read by admins.
CREATE TABLE question_audit (
    id                  BIGSERIAL    PRIMARY KEY,
    username            VARCHAR(128) NOT NULL,
    channel             VARCHAR(16)  NOT NULL,
    question_sha256     CHAR(64)     NOT NULL,
    question_length     INTEGER      NOT NULL,
    audiences           VARCHAR(255) NOT NULL,
    cited_document_ids  UUID[]       NOT NULL,
    grounded            BOOLEAN      NOT NULL,
    asked_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT question_audit_channel_chk CHECK (channel IN ('API', 'MCP'))
);

-- Newest-first paging, overall and per user ("what did alice ask last week?").
CREATE INDEX question_audit_asked_at_idx ON question_audit (asked_at DESC);
CREATE INDEX question_audit_username_idx ON question_audit (username, asked_at DESC);
-- "Who was shown document X?" searches inside the array.
CREATE INDEX question_audit_cited_idx ON question_audit USING GIN (cited_document_ids);
