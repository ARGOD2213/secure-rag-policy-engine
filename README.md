# PolicyDocs RAG: Secure RAG Policy Engine

[![CI](https://github.com/argod2213/secure-rag-policy-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/argod2213/secure-rag-policy-engine/actions/workflows/ci.yml)

This README is written as a **knowledge-transfer (KT) document**: read it top to bottom and you should be
able to open any class, explain what it does, and answer "what happens if...?" questions about it.

- RAG concepts from basic to advanced, each mapped to the code: **[docs/RAG-GUIDE.md](docs/RAG-GUIDE.md)**
- Short interview Q&A: **[docs/INTERVIEW-NOTES.md](docs/INTERVIEW-NOTES.md)**
- Interview question bank, each answer pointing to the class, method and test that show it: **[docs/INTERVIEW-QA.md](docs/INTERVIEW-QA.md)**

---

## 1. What the project does

PolicyDocs RAG is a REST API that answers employees' questions about company policy documents.
An admin uploads policies (PDF, DOCX, HTML, Markdown, text), each marked with an **audience**
(`PUBLIC`, `EMPLOYEE`, `HR`, `FINANCE`, `LEGAL`). A user asks a question; the API finds the relevant
passages **that this user's role is allowed to read**, sends only those to an LLM, and returns an answer
with **verified citations**. If nothing relevant is visible, it says "not found" without calling the model.

| Area | Technology |
|---|---|
| Language / framework | Java 21, Spring Boot 3.5 (web, validation, security, actuator, JDBC) |
| AI | Spring AI 1.1: `ChatClient`, `VectorStore` (pgvector), `TokenTextSplitter`, Tika reader; OpenAI or Ollama; MCP server (`@Tool` tools at `/mcp`) |
| Database | PostgreSQL 16 + pgvector (HNSW index, cosine distance) + PostgreSQL full-text search; Flyway |
| Security | Spring Security OAuth2 resource server, HS256 JWT access + refresh tokens, method security |
| Testing | JUnit 5, Mockito, AssertJ, `@WebMvcTest`, Testcontainers (`pgvector/pgvector:pg16`), JaCoCo (85% gate) |
| Delivery | Docker, Docker Compose, GitHub Actions CI, Terraform for AWS (ECS Fargate, RDS, ALB), Render blueprint |

---

## 2. Architecture

```mermaid
flowchart LR
    U[Client] -- "POST /api/auth/token<br/>/refresh, /logout" --> AUTH[AuthController<br/>LoginThrottle<br/>TokenService<br/>RefreshTokenStore]
    U -- "Bearer JWT<br/>POST /api/ask" --> ASK[AskController]
    ASK --> RL[RateLimiter<br/>requests / minute]
    ASK --> CU["CurrentUser + AccessPolicy<br/>roles -> audiences"]
    ASK --> AS[AnswerService]
    AS --> CACHE{AnswerCache<br/>question + audiences}
    CACHE -- miss --> BUD[DailyTokenBudget<br/>tokens / day]
    AS --> GUARD[PromptInjectionGuard]
    AS --> RS[RetrievalService]
    RS -- "vector search<br/>audience IN (...)" --> DB[("PostgreSQL<br/>vector_store + policy_document")]
    RS --> KS[KeywordSearch] -- "full-text search<br/>audience IN (...)" --> DB
    RS --> HR[HybridRanker<br/>RRF merge]
    RS --> RR[Reranker<br/>term-overlap re-score]
    AS -- "PromptFactory<br/>JSON schema" --> LLM[LLM<br/>OpenAI / Ollama]
    ADM[Admin] -- "POST /api/documents" --> DC[DocumentController]
    DC --> ING["DocumentIngestionService<br/>Tika -> chunk -> embed"]
    ING --> DB
    ING -. "CorpusChangedEvent<br/>after commit" .-> CACHE
    AI[AI assistant<br/>MCP client] -- "Bearer JWT<br/>POST /mcp" --> MCP[PolicyDocsMcpTools<br/>ask_policy, list_documents]
    MCP --> RL
    MCP --> CU
    MCP --> AS
```

**Components, one paragraph each**

- **`security/`** – Login (`AuthController`) checks the username/password (with `LoginThrottle` locking a username
  after 5 failures) and `TokenService` issues a 15-minute access token (with roles) and an 8-hour single-use refresh token. `SecurityConfig` makes every other endpoint
  require a valid access token. `ProblemDetailsSecurityHandler` writes the 401/403 bodies.
- **`access/`** – `AccessPolicy` is the single place that decides "which audiences can this caller see". It turns
  roles into audiences, builds the SQL filter, and re-checks retrieved chunks.
- **`rag/AskController` + `web/RateLimiter`** – The ask endpoint. It first takes a token from the user's
  rate-limit bucket (429 when empty), then calls `AnswerService`.
- **`rag/AnswerService`** – The pipeline: cache lookup, daily token budget, injection check on the question,
  retrieval, "not found" without the model when nothing is visible, sanitizing chunks, model call with structured
  output, leak check, citation verification.
- **`rag/RetrievalService`, `KeywordSearch`, `HybridRanker`, `Reranker`** – Hybrid retrieval: vector search (meaning) +
  full-text search (exact words), both filtered by audience **inside SQL**, merged with Reciprocal Rank Fusion, then
  re-ranked by how many of the question's key terms each chunk contains (20 candidates in, `topK` out).
- **`rag/PromptInjectionGuard`, `PromptFactory`** – Defends against instructions hidden in questions or documents,
  and builds the grounding prompt with numbered sources `S1..Sn`.
- **`rag/AnswerCache`, `web/DailyTokenBudget`** – Cost controls: cache answers per question + audience set; cap
  model tokens per user per day.
- **`document/`** – Ingestion (`DocumentIngestionService`): extract text with Tika, normalize, chunk, embed and
  store; duplicate protection through a unique SHA-256 hash; delete. `SeedDataLoader` loads 9 sample policies on
  first start.
- **`mcp/`** – `PolicyDocsMcpTools` exposes `ask_policy` and `list_documents` to AI assistants over MCP
  (`POST /mcp`, Spring AI MCP server). The tools call the same `RateLimiter`, `CurrentUser` and `AnswerService` as
  `/api/ask`, behind the same JWT security (section 6).
- **`eval/`** – `EvalService` runs 16 labelled questions through the real pipeline and reports retrieval hit
  rate, citation accuracy, keyword coverage, abstention accuracy and access violations.
- **PostgreSQL** – One database holds both the document catalogue (`policy_document`) and the chunks with their
  embeddings (`vector_store`), so ingestion is one transaction and the access filter is plain SQL.

---

## 3. Project structure

```
src/main/java/io/github/argod2213/policyrag
├── PolicyRagApplication.java          Spring Boot main class
├── access/
│   ├── Audience.java                  enum PUBLIC, EMPLOYEE, HR, FINANCE, LEGAL (+ safe parse)
│   └── AccessPolicy.java              roles -> visible audiences; SQL filter; post-retrieval re-check
├── audit/
│   ├── QuestionAuditController.java   GET /api/admin/audit (ADMIN): who asked what, which documents were cited
│   ├── QuestionAuditService.java      records one row per answered question (question stored as SHA-256)
│   ├── QuestionAuditRepository.java   plain SQL on table question_audit
│   └── QuestionAuditEntry.java        one audit row
├── config/
│   └── AppProperties.java             all app.* settings as typed, validated records
├── document/
│   ├── DocumentController.java        GET/POST/PUT/DELETE /api/documents
│   ├── DocumentIngestionService.java  ingest(), replace(), delete(): extract -> normalize -> chunk -> catalogue row -> embed + store
│   ├── PolicyDocumentRepository.java  plain SQL (JdbcClient) on table policy_document
│   ├── PolicyDocument.java            catalogue row record
│   ├── CorpusChangedEvent.java        "documents changed" event, clears the answer cache
│   ├── SeedDataLoader.java            loads src/main/resources/seed/*.md on first start
│   └── DuplicateDocumentException / DocumentNotFoundException   -> 409 / 404
├── eval/
│   ├── EvalController.java            POST /api/eval/run (ADMIN)
│   ├── EvalService.java               runs eval-set.json, computes the metrics
│   └── EvalCase.java, EvalReport.java one labelled case; the report
├── mcp/
│   ├── PolicyDocsMcpTools.java        MCP tools ask_policy / list_documents (reuse AnswerService, AccessPolicy)
│   └── McpToolsConfig.java            registers the @Tool methods with the Spring AI MCP server
├── rag/
│   ├── AskController.java             POST /api/ask
│   ├── AnswerService.java             the answer pipeline (7 steps) + citation verification
│   ├── RetrievalService.java          hybrid retrieval with the audience filter
│   ├── KeywordSearch.java             PostgreSQL full-text search + GIN index creation
│   ├── HybridRanker.java              Reciprocal Rank Fusion merge
│   ├── Reranker.java                  second pass: rank position + question-term overlap, keeps topK
│   ├── KeyTerms.java                  lower-case words minus filler words (Reranker, FaithfulnessCheck)
│   ├── FaithfulnessCheck.java         is each answer sentence backed by a cited chunk? (word overlap)
│   ├── PromptInjectionGuard.java      detection rules, redaction, escaping, leak check
│   ├── PromptFactory.java             system prompt + user prompt with <source id="S1"> blocks
│   ├── AnswerCache.java               in-memory cache keyed by question + audiences + topK
│   ├── LlmAnswer.java                 structured output the model must return (JSON schema)
│   ├── AnswerResponse.java            API response with citations and warnings
│   ├── RetrievedChunk.java            one retrieved chunk labelled S1, S2, ...
│   └── ModelUnavailableException.java model down -> 503
├── security/
│   ├── SecurityConfig.java            filter chain, JWT encoder/decoders, demo users
│   ├── AuthController.java            POST /api/auth/token, /refresh, /logout
│   ├── TokenService.java              issue / rotate / revoke tokens
│   ├── RefreshTokenStore.java         remembers used refresh-token ids (single use)
│   ├── LoginThrottle.java             locks a username after 5 failed logins (LoginLockedException -> 429)
│   ├── CurrentUser.java               JWT authorities -> visible audiences
│   └── ProblemDetailsSecurityHandler.java   401 / 403 as RFC 9457 problem details
└── web/
    ├── ApiExceptionHandler.java       exceptions -> problem details (400/404/409/429/503)
    ├── RateLimiter.java               per-user token bucket (requests per minute)
    ├── DailyTokenBudget.java          per-user model tokens per UTC day
    └── RateLimitExceededException / TokenBudgetExceededException   -> 429
src/main/resources
├── application.yml                    all configuration with env-var overrides
├── db/migration/V1__policy_document.sql   Flyway: pgvector extension + policy_document table
├── db/migration/V2__question_audit.sql    Flyway: question_audit table + indexes
├── seed/                              9 sample policies of a fictional company (front matter: title, audience)
└── eval/eval-set.json                 16 labelled evaluation questions
src/test/java/...                      unit, @WebMvcTest slice and Testcontainers integration tests (section 8)
infra/aws/                             Terraform (VPC, ALB, ECS Fargate, RDS pgvector, Secrets Manager, ECR, OIDC)
```

---

## 4. Database

Three tables. Flyway creates `policy_document` and `question_audit`; Spring AI's `PgVectorStore` creates `vector_store`
(`spring.ai.vectorstore.pgvector.initialize-schema: true`).

### `policy_document` – one row per uploaded document (the catalogue)

| Column | Type | Why it exists |
|---|---|---|
| `id` | `UUID` primary key | Document id; every chunk stores it in its metadata as `document_id` |
| `title` | `VARCHAR(255)` | Shown in citations and in the document list |
| `audience` | `VARCHAR(32)` + `CHECK (audience IN (...))` | Who may read it. The CHECK stops a bad value from ever being stored |
| `source_name`, `content_type` | text | Original file name and MIME type |
| `content_sha256` | `CHAR(64)` + **`UNIQUE` (`policy_document_sha_unique`)** | **Duplicate protection.** Same bytes = same hash; the unique constraint makes the database reject a second copy, even when two uploads run at the same moment |
| `chunk_count` | `INTEGER` | How many chunks were stored |
| `created_by`, `created_at` | text, `TIMESTAMPTZ` | Audit: who uploaded it and when |

Indexes: primary key on `id`; unique index from `policy_document_sha_unique` (also used by `findBySha256`);
`policy_document_audience_idx` on `audience` for `GET /api/documents` (`WHERE audience IN (...)`).

### `vector_store` – one row per chunk (created by Spring AI)

| Column | Type | Why it exists |
|---|---|---|
| `id` | `UUID` primary key | Chunk id |
| `content` | `text` | The chunk text sent to the model |
| `metadata` | `json` | `document_id`, `title`, `audience`, `chunk_index`, `source`. **`audience` is what the access filter reads** |
| `embedding` | `vector(N)` | The embedding; `N` = `EMBEDDING_DIMENSIONS` (1536 for OpenAI `text-embedding-3-small`, 768 for `nomic-embed-text`) |

Indexes:
- **HNSW on `embedding` with `vector_cosine_ops`** (created by Spring AI) – fast approximate nearest-neighbour search.
- **GIN on `to_tsvector('english', content)`** named `vector_store_content_fts_idx` – created at startup by
  `KeywordSearch.ensureIndex()` (it cannot be a Flyway migration because Spring AI creates the table after Flyway runs).

### `question_audit` – one row per answered question (V2__question_audit.sql)

| Column | Type | Why it exists |
|---|---|---|
| `id` | `BIGSERIAL` primary key | Row id; also the tie-breaker for newest-first paging |
| `username` | `VARCHAR(128)` | Who asked (from the JWT) |
| `channel` | `VARCHAR(16)` + `CHECK (channel IN ('API','MCP'))` | `POST /api/ask` or the MCP `ask_policy` tool |
| `question_sha256` | `CHAR(64)` | SHA-256 of the trimmed, lower-cased question. **Not the text**: questions can hold personal data |
| `question_length` | `INTEGER` | Size of the question, without storing it |
| `audiences` | `VARCHAR(255)` | The audiences the caller could see, e.g. `EMPLOYEE,PUBLIC` |
| `cited_document_ids` | `UUID[]` | Which documents the answer cited (what the user was shown). The answer text is not stored |
| `grounded` | `BOOLEAN` | Did the answer have a verified citation |
| `asked_at` | `TIMESTAMPTZ` | When |

Indexes: `question_audit_asked_at_idx` (newest first), `question_audit_username_idx` (`username, asked_at`) for
"what did this user ask", GIN `question_audit_cited_idx` on `cited_document_ids` for "who was shown document X".

There is no foreign key between `policy_document` and `vector_store` (the link is `metadata->>'document_id'`); consistency is kept by
writing and deleting both inside one transaction (see the document endpoints below).

---

## 5. API walkthrough

Handled errors (400, 401, 403, 404, 409, 429, 503) return RFC 9457 problem details (`application/problem+json`);
an unexpected error (e.g. database down) is a plain 500 from Spring Boot's default error handling. Demo users (password `password`):
`alice` (EMPLOYEE), `hana` (EMPLOYEE, HR), `felix` (EMPLOYEE, FINANCE), `admin` (ADMIN).

| Method | Path | Who can call |
|---|---|---|
| POST | `/api/auth/token` | anyone (credentials) |
| POST | `/api/auth/refresh` | anyone with a refresh token |
| POST | `/api/auth/logout` | anyone with a refresh token |
| POST | `/api/ask` | any authenticated user |
| GET | `/api/documents` | any authenticated user |
| POST | `/api/documents` (multipart) | ADMIN |
| POST | `/api/documents/text` | ADMIN |
| PUT | `/api/documents/{id}/text` | ADMIN |
| DELETE | `/api/documents/{id}` | ADMIN |
| POST | `/api/eval/run` | ADMIN |
| GET | `/api/admin/audit` | ADMIN |
| POST | `/mcp` (MCP tools `ask_policy`, `list_documents`) | any authenticated user (section 6) |
| GET | `/actuator/health`, `/actuator/info` | anyone (`/actuator/metrics` and other actuator endpoints: ADMIN) |

### 5.1 `POST /api/auth/token` – log in

Request / response:
```json
{ "username": "alice", "password": "password" }
```
```json
{ "accessToken": "eyJ...", "tokenType": "Bearer", "expiresIn": 900,
  "refreshToken": "eyJ...", "refreshExpiresIn": 28800, "roles": ["EMPLOYEE"] }
```

**Flow:** `AuthController.token()` -> `LoginThrottle.checkNotLocked()` -> `UserDetailsService.loadUserByUsername()`
(in-memory users from `SecurityConfig.userDetailsService()`) -> `PasswordEncoder.matches()` -> `TokenService.issue()`
1. `LoginThrottle.checkNotLocked(username)`: after 5 wrong passwords in a row this username is locked for 15 minutes
   -> 429 + `Retry-After`, even with the right password.
2. Load the user. Unknown user: still run one BCrypt check against a dummy hash, count a failure, then 401.
3. Compare the password with the BCrypt hash. Wrong: `LoginThrottle.recordFailure()`, 401 with the same message as an
   unknown user. Right: `LoginThrottle.recordSuccess()` resets the count.
4. `TokenService.issue()` builds two HS256 JWTs: access (`token_use=access`, `roles`, 15 min) and refresh
   (`token_use=refresh`, no roles, 8 h). Both have a random `jti` (token id).

**Interview angles**
- *Security:* same 401 body and similar timing for "no such user" and "wrong password", so usernames cannot be
  discovered. Passwords from config are hashed at startup; only BCrypt hashes are kept.
- *Validation:* `@NotBlank` on both fields; missing field -> 400.
- *Brute force:* `LoginThrottle` locks a username for 15 minutes after 5 consecutive failures. Failures for unknown
  usernames are counted too, so the 429 does not reveal which usernames exist. Trade-off: anyone who knows a username
  can lock it for 15 minutes (temporary on purpose); a per-IP limit at the load balancer would complement it.
- *Duplicates / concurrency:* logging in twice gives two independent token pairs. Failure counters are created with
  atomic `computeIfAbsent` and updated in `synchronized` methods, so concurrent wrong passwords are all counted.
- *Failure:* no database or model involved; nothing external can fail. Counters are in memory, per instance.

### 5.2 `POST /api/auth/refresh` – rotate tokens

Request: `{ "refreshToken": "eyJ..." }` -> response: a **new** pair, same shape as login.

**Flow:** `AuthController.refresh()` -> `TokenService.refresh()` -> `RefreshTokenStore.consume()` ->
`UserDetailsService.loadUserByUsername()` -> `TokenService.issue()`
1. Decode with the refresh decoder: signature, expiry, issuer and `token_use=refresh` (an access token is rejected).
2. `RefreshTokenStore.consume(jti)` marks the token id as used. If it was already used: 401.
3. Reload the user: deleted, disabled or locked -> 401; changed roles are picked up now.
4. Issue a new pair.

**Interview angles**
- *Duplicate requests / idempotency:* deliberately **not** idempotent. A refresh token works once; a replay gets 401.
  This limits a stolen refresh token to one use. Trade-off: a client that retries after a network error is logged out
  (no grace window is implemented).
- *Concurrency:* two refreshes with the same token at the same moment: `consume()` uses
  `ConcurrentHashMap.putIfAbsent`, one atomic step, so exactly one wins (proved by
  `RefreshTokenStoreTest.concurrentReplayHasExactlyOneWinner`).
- *Failure:* the used-token store is in memory: a restart forgets used ids (a used token could be replayed once
  more until it expires), and with several instances each has its own store. Production fix: Redis
  `SET jti 1 NX EX <ttl>`.
- *Security:* 401 for anything wrong with the token; roles are never trusted from the refresh token.

### 5.3 `POST /api/auth/logout` – revoke a refresh token

Request: `{ "refreshToken": "eyJ..." }` -> `204 No Content`.

**Flow:** `AuthController.logout()` -> `TokenService.revoke()` -> `RefreshTokenStore.consume()`

**Interview angles**
- *Idempotency:* logging out twice with the same (still valid) token returns 204 both times.
- *Limit:* access tokens are stateless and stay valid until they expire (max 15 min). Instant revocation would need
  a deny-list checked on every request (not implemented).

### 5.4 `POST /api/ask` – ask a question (the main endpoint)

Request (`topK` optional, 1..20, capped by `app.rag.max-top-k` = 10):
```json
{ "question": "How many days per week can I work remotely?", "topK": 5 }
```
Response:
```json
{
  "question": "How many days per week can I work remotely?",
  "answer": "Full-time employees who have completed probation may work remotely up to 3 days per week [S1].",
  "grounded": true,
  "confidence": "HIGH",
  "citations": [ { "sourceId": "S1", "documentId": "6f0c...", "title": "Remote Work Policy",
                   "chunkIndex": 0, "score": 0.71, "snippet": "# Remote Work Policy ..." } ],
  "retrievedChunks": 5,
  "warnings": [],
  "faithfulness": 1.0,
  "unsupportedSentences": 0
}
```
(Example shape; wording depends on the model.)

**Flow:** `AskController.ask()` -> `RateLimiter.acquire()` -> `CurrentUser.visibleAudiences()` ->
`AccessPolicy.visibleAudiences()` -> `AnswerService.answer()` -> `AnswerCache.get()` -> (cache miss)
`AnswerService.answerAndChargeUser()` -> `DailyTokenBudget.checkHasBudget()` -> `AnswerService.answerWithContext()`:
1. **JWT check** (Spring Security filter): no/invalid/expired token -> 401.
2. **Rate limit:** `RateLimiter.acquire(user)` takes one token from the user's bucket (30/min). Empty -> 429 + `Retry-After`.
3. **Audiences:** roles from the token -> `{PUBLIC, EMPLOYEE}` for alice. Never from the request body.
4. **Cache:** key `normalized question | sorted audiences | topK`. Hit -> return immediately (no tokens used).
5. **Daily token budget:** `DailyTokenBudget.checkHasBudget(user)`; used up -> 429 + `Retry-After` (until midnight UTC).
6. **Question guard:** `PromptInjectionGuard.scan()`; an override attempt ("ignore all previous instructions") gets
   a refusal answer with a warning. No retrieval, no model call.
7. **Retrieval:** `RetrievalService.retrieve()` runs the pgvector search (`VectorStore.similaritySearch`, filter from
   `AccessPolicy.filterFor()`) and `KeywordSearch.search()` (SQL with `audience IN (...)`), 20 candidates each, merges
   with `HybridRanker.fuse()`, re-ranks with `Reranker.rerank()` (`0.5 x rank position + 0.5 x question-term overlap`)
   and keeps `topK`, re-checks each chunk with `AccessPolicy.canSee()`, labels them `S1..Sn`.
8. **Abstain:** no chunks -> "I couldn't find this in the policy documents you have access to." **without a model call.**
9. **Sanitize sources:** `PromptInjectionGuard.sanitize()` redacts instruction-like sentences and escapes `<` `>`.
10. **Model call:** `AnswerService.callModel()` sends `PromptFactory.systemPrompt()` + `PromptFactory.userPrompt()`
    through `ChatClient...responseEntity(LlmAnswer.class)` (structured JSON output).
11. **Leak check:** `PromptInjectionGuard.leaksSystemPrompt()`; an answer repeating the rules is withheld.
12. **Citation check:** `AnswerService.verify()` keeps only cited ids that were retrieved, removes other `[Sx]`
    markers (`stripUnverifiedMarkers()`), downgrades "answerable but no valid citation" to "not found".
    **Faithfulness:** for a grounded answer, `FaithfulnessCheck.check()` counts sentences where no cited chunk holds at
    least half of the sentence's key terms -> `unsupportedSentences` and `faithfulness` (0..1; `null` when not
    grounded). It only reports: the answer is still returned.
13. **Charge tokens:** `DailyTokenBudget.record(user, tokens)`; the answer is cached if it has no warnings.

**Interview angles**
- *Duplicate requests:* the same question from users with the same audiences is served from `AnswerCache`. Two
  identical requests arriving at the same moment may both compute the answer (the slow part runs outside the lock);
  that wastes one model call but never returns a wrong answer. Asking is a read, so retrying is always safe.
- *Concurrency:* `AnswerCache` methods are `synchronized`; a generation counter stops a request that started
  before an ingest/delete from caching its stale answer afterwards. `RateLimiter` buckets and `DailyTokenBudget`
  counters are per user, `synchronized` per user, and created with atomic `computeIfAbsent`, so two requests can
  never both take the last token or lose a token count.
- *Transactions:* none; ask only reads (single SELECTs in autocommit mode).
- *Validation:* `question` `@NotBlank @Size(max = 2000)`, `topK` `@Min(1) @Max(20)` -> 400 problem detail.
- *Failure handling:* model down / timeout / quota -> Spring AI retries (3 attempts, up to 4 s backoff), then
  `ModelUnavailableException` -> **503 + `Retry-After: 10`**, nothing cached. Model returns non-JSON -> fail closed as
  "not found" with a warning. Database down -> the SQL call throws -> 500 (no special handling).
- *Caching:* see step 4; cleared after every ingest/delete commit (section 7).
- *Security:* 401 without a valid token; restricted chunks never leave the database; even a hijacked model cannot
  cite a document that was not retrieved for this caller.
- *Hallucination:* "not found" without a model call when nothing is retrieved, citation verification, and the
  faithfulness fields flag sentences that no cited chunk backs (word overlap, not an LLM judge).

### 5.5 `GET /api/documents` – list documents I can see

Response: array of `PolicyDocument` (`id`, `title`, `audience`, `sourceName`, `contentType`, `contentSha256`,
`chunkCount`, `createdBy`, `createdAt`).

**Flow:** `DocumentController.list()` -> `CurrentUser.visibleAudiences()` -> `PolicyDocumentRepository.findByAudienceIn()`
-> `SELECT * FROM policy_document WHERE audience IN (:audiences) ORDER BY title`

**Interview angles**
- *Security:* the same audience rule as retrieval, applied in SQL; alice never sees HR titles
  (`ApiSecurityWebMvcTest.documentListingIsScopedToTheCallersAudiences`, `PolicyRagIT.documentListIsFilteredByRole`).
- *Performance:* uses `policy_document_audience_idx`. *Not implemented:* pagination.

### 5.6 `POST /api/documents` (multipart) and `POST /api/documents/text` – ingest a document (ADMIN)

Multipart form fields: `file`, `title`, `audience`. JSON variant:
```json
{ "title": "Desk Booking Policy", "audience": "EMPLOYEE", "content": "# Desk booking\nHot desks are released at 10:00 ..." }
```
Response: `201 Created` with the `PolicyDocument`. Duplicate: `409` with `existingDocumentId` when known.

**Flow:** `DocumentController.upload()` / `ingestText()` -> `DocumentIngestionService.ingest()` (one `@Transactional`):
1. `sha256(content)` and `PolicyDocumentRepository.findBySha256()`: already stored -> 409 with its id.
2. `extractText()`: Markdown/text read as UTF-8; anything else (PDF, DOCX, HTML) through Apache Tika
   (`TikaDocumentReader`). `normalize()` cleans line endings, tabs and extra blank lines. Empty text -> 400.
3. `chunk()`: `TokenTextSplitter` cuts ~350-token chunks, `addOverlap()` repeats the last 40 words of each chunk at
   the start of the next (`app.ingestion.chunk-overlap-words`), and each chunk is stamped with `document_id`, `title`,
   `audience`, `chunk_index`, `source`. Chunking settings apply to new uploads only: after changing them, delete and
   re-upload documents to re-chunk them.
4. `PolicyDocumentRepository.insert()` writes the catalogue row **before** the embedding call.
5. `VectorStore.add(chunks)` calls the embedding model and inserts rows into `vector_store` (same transaction).
6. Publishes `CorpusChangedEvent`; `AnswerCache.onCorpusChanged()` clears the cache **after commit**.

**Interview angles**
- *Duplicates / idempotency:* uploading the same bytes again returns 409 instead of storing a second copy. The
  unique constraint `policy_document_sha_unique` is the real guarantee; the `findBySha256` check is only a fast path.
- *Concurrency (race condition):* two admins upload the same file at the same moment. Both pass step 1. The first
  `insert` takes the unique-index entry; the second `insert` **waits** on that index until the first transaction ends,
  then fails with `DuplicateKeyException` -> 409. Only one set of chunks is embedded and stored
  (`PolicyRagIT.concurrentUploadsOfTheSameFileStoreItOnce`). This is database-level locking through the unique
  index; no Java lock and no optimistic version column are needed.
- *Transactions:* row + chunks commit together. If embedding fails halfway, everything rolls back: the catalogue
  never lists a document without vectors. Trade-off: a DB connection is held during the embedding call.
- *Validation:* `title` not blank (max 255), `audience` must be a valid enum value, `content` not blank
  (max 500,000 chars), file not empty, max upload 20 MB -> 400.
- *Failure:* embedding provider down -> exception, transaction rolls back, nothing stored (500 to the caller).
- *Security:* `@PreAuthorize("hasRole('ADMIN')")`; an employee gets 403, no token gets 401.
- *Not implemented:* same title with different content is allowed (title is not unique); no version history of
  documents (`PUT .../text` overwrites, section 5.6b); ingestion is synchronous (no background job).

### 5.6b `PUT /api/documents/{id}/text` – replace a document's content (ADMIN)

Body: same JSON as `POST /api/documents/text`. Response: `200 OK` with the updated `PolicyDocument` (same `id`,
original `createdBy`/`createdAt`). Unknown id -> `404`; content that another document already has -> `409` with
`existingDocumentId`.

**Flow:** `DocumentController.replaceText()` -> `DocumentIngestionService.replace()` (one `@Transactional`):
1. `PolicyDocumentRepository.findByIdForUpdate()` reads the row with `SELECT ... FOR UPDATE` (404 if missing).
2. Same hash, title and audience as now -> return the row unchanged (no paid re-embedding).
   `findBySha256()`: the new bytes belong to another document -> 409.
3. `extractText()` + `normalize()` + `chunk()` **before** anything is deleted, so a bad file changes nothing (400).
4. `VectorStore.delete(document_id == id)` removes the old chunks, `VectorStore.add()` embeds and inserts the new ones.
5. `PolicyDocumentRepository.updateContent()` updates title, audience, hash and chunk count.
6. `CorpusChangedEvent(REPLACED)` -> `AnswerCache.onCorpusChanged()` clears the cache after commit.

**Interview angles**
- *Transactions / safe order:* delete-old and insert-new chunks and the row update commit together. If embedding fails
  (model down), everything rolls back and the old version is still searchable: no window with zero chunks or with old
  and new chunks mixed (other readers keep seeing the old committed chunks until commit).
- *Concurrency:* pessimistic lock. A second replace of the same id waits on the row lock until the first commits.
  A concurrent upload of the same new bytes is still stopped by the unique index `policy_document_sha_unique` -> 409.
- *Idempotency:* sending the same PUT twice: the second call sees the same hash and returns without re-embedding.
- *Why keep the id:* audit rows and links that point at the document stay valid. Delete + re-upload also works but
  gives a new id.
- *Proof:* `PolicyRagIT.replacingADocumentSwapsItsChunksAndKeepsItsId` (403 for employees, 404, only new chunks stored,
  empty file leaves the old chunks, 409 on another document's content).
- *Not implemented:* multipart replace (text/Markdown only), version history.

### 5.7 `DELETE /api/documents/{id}` – delete a document (ADMIN)

Response: `204 No Content`; unknown id -> `404`.

**Flow:** `DocumentController.delete()` -> `DocumentIngestionService.delete()` (`@Transactional`) ->
`PolicyDocumentRepository.findById()` -> `VectorStore.delete(document_id == id)` -> `PolicyDocumentRepository.deleteById()`
-> `CorpusChangedEvent` -> cache cleared after commit.

**Interview angles**
- *Transactions:* chunks and catalogue row are deleted together or not at all.
- *Idempotency:* the end state is idempotent (deleting twice leaves the same state); the second call answers 404.
- *Concurrency:* two concurrent deletes of the same id are not locked against each other; both may answer 204, and
  the result is still consistent (everything deleted once).
- *Caching:* cleared after commit, so no cached answer can cite the deleted document afterwards.

### 5.7b `GET /api/admin/audit` – document access audit (ADMIN)

Query parameters (all optional): `username`, `documentId`, `page` (default 0), `size` (default 50, max 200).
Response: `{ "page": 0, "size": 50, "entries": [ { "username": "felix", "channel": "API", "questionSha256": "...",
"questionLength": 52, "audiences": "EMPLOYEE,FINANCE,PUBLIC", "citedDocumentIds": ["..."], "grounded": true,
"askedAt": "..." } ] }`.

**Write path:** `AskController.ask()` and `PolicyDocsMcpTools.askPolicy()`, after the answer, call
`QuestionAuditService.record()` -> `QuestionAuditRepository.insert()` (table `question_audit`). Cached answers are
recorded too (the audit is about who saw what, not about model calls). A question that fails (429, 503, 400) is not
an answered question and gets no row.

**Read path:** `QuestionAuditController.list()` -> `QuestionAuditService.page()` -> `QuestionAuditRepository.findPage()`
(newest first, `LIMIT/OFFSET`).

**Interview angles**
- *Question hash, not text (privacy):* people type personal details into questions; the audit table lives long and is
  read by admins. The SHA-256 of the normalized question proves a given question was asked (hash it, compare) and
  shows repeats, without storing the words. The answer text is not stored either; `cited_document_ids` says what the
  user was shown. If compliance needed the text, it would be stored encrypted with a retention period.
- *Failure handling:* if the audit insert fails, `QuestionAuditService.record()` logs an ERROR and the user still gets
  the answer (it is already access-checked). A stricter rule could fail the request instead.
- *Security:* `@PreAuthorize("hasRole('ADMIN')")`: employee 403, no token 401. `size` above 200 -> 400 (Spring MVC
  method validation).
- *Proof:* `PolicyRagIT.everyAnsweredQuestionIsAuditedAndOnlyAdminsCanReadTheAudit`, `QuestionAuditServiceTest`,
  `PolicyDocsMcpToolsTest.askPolicyUsesTheTokensRolesAndChargesTheUser` (MCP channel).
- *Not implemented:* retention/clean-up job, total count in the page response, retrieved-but-not-cited chunk ids
  (retrieval is already audience-filtered, and a cached answer has no retrieval step).

### 5.8 `POST /api/eval/run` – evaluate the RAG pipeline (ADMIN)

Response: `EvalReport` with `cases`, `retrievalHitRate`, `citationAccuracy`, `keywordCoverage`,
`abstentionAccuracy`, `accessViolations`, `unsupportedSentences` (faithfulness check, reported only), `passed` and per-case `results`.

**Flow:** `EvalController.run()` -> `EvalService.run()` -> `EvalService.loadCases()` (`eval/eval-set.json`) ->
for each case `AccessPolicy.visibleAudiences(case.roles)` -> `AnswerService.answerWithContext()` (uncached) -> metrics.

**Interview angles**
- Uses the **uncached** pipeline so it measures the live system. Each run makes real model calls (16 at most); they
  are not charged to the admin's daily token budget.
- `passed` requires `accessViolations == 0`, `retrievalHitRate >= 0.8`, `abstentionAccuracy >= 0.8` (configurable).
- Metric definitions: see [docs/RAG-GUIDE.md](docs/RAG-GUIDE.md#18-evaluation).

### 5.9 Actuator and API docs

`/actuator/health` (with liveness/readiness probes) and `/actuator/info` are public; `/actuator/metrics` and any other
actuator endpoint require the ADMIN role (`PolicyRagIT.metricsEndpointIsAdminOnlyButHealthIsPublic`). Swagger UI: `/swagger-ui.html`, OpenAPI JSON: `/v3/api-docs` (public).

---

## 6. Using PolicyDocs from an AI assistant (MCP)

**MCP (Model Context Protocol)** is an open standard that lets an AI assistant (a chat app, an IDE agent or another
service) discover and call "tools" on a server. PolicyDocs is an MCP server: an assistant can call `ask_policy`
and `list_documents`, and gets **exactly the same answers the signed-in user would get from `/api/ask`**: same roles,
same citations, same limits. There is no second retrieval path.

| Piece | Where |
|---|---|
| Dependency | `org.springframework.ai:spring-ai-starter-mcp-server-webmvc` (version from the Spring AI BOM, 1.1.x) |
| Endpoint | `POST /mcp` (JSON-RPC 2.0, MCP "stateless streamable HTTP" transport) |
| Tools | `mcp/PolicyDocsMcpTools.java` (`@Tool` methods), registered in `mcp/McpToolsConfig.java` |
| Config | `spring.ai.mcp.server.*` in `application.yml` (`protocol: STATELESS`, `type: SYNC`) |
| Security | `SecurityConfig.apiSecurity()`: `/mcp` needs a valid Bearer access token, like every API endpoint |
| Startup wiring | `PolicyDocsMcpTools` gets `AnswerService` through an `ObjectProvider`. Spring AI gives every tool bean to the chat model, and `AnswerService` needs the chat model, so a direct constructor parameter is a loop and the app fails to start ("currently in creation") |

### Flow

```mermaid
sequenceDiagram
    participant A as AI assistant (MCP client)
    participant F as Spring Security JWT filter
    participant M as Spring AI MCP server (POST /mcp)
    participant T as PolicyDocsMcpTools
    participant S as RateLimiter / CurrentUser / AnswerService
    A->>F: POST /mcp  tools/call ask_policy  (Authorization: Bearer JWT)
    F-->>A: 401 problem detail if the token is missing, invalid or expired
    F->>M: token OK, Authentication stored for this request
    M->>T: askPolicy(question)  (same request thread)
    T->>S: RateLimiter.acquire(user)
    T->>S: CurrentUser.visibleAudiences(auth)  (roles from the token)
    T->>S: AnswerService.answer(question, null, audiences, user)
    S-->>T: AnswerResponse (answer, grounded, verified citations)
    T-->>M: result object
    M-->>A: JSON-RPC result, content[0].text = AnswerResponse as JSON
```

### Tools

**`ask_policy(question)`** – the MCP version of `POST /api/ask`.

**Flow:** `PolicyDocsMcpTools.askPolicy()` -> `requireCaller()` -> `RateLimiter.acquire()` ->
`CurrentUser.visibleAudiences()` -> `AnswerService.answer()` (then the same steps 4-13 as section 5.4).
1. Validate: `question` must not be blank and at most 2000 characters (the same limits as `AskRequest`).
2. `requireCaller()` reads the `Authentication` the JWT filter put in `SecurityContextHolder`. If there is none it
   throws: the tool never runs as an unknown user (fail closed).
3. `RateLimiter.acquire(user)` – the **same per-user bucket** as `/api/ask`, so REST and MCP together get one limit.
4. Audiences come from the token's roles, never from tool arguments (an assistant cannot ask for "HR" access).
5. `AnswerService.answer(...)` with the user name: answer cache, daily token budget, injection guard, audience-filtered
   retrieval, model call, citation verification. All unchanged.

Result (the tool returns `AnswerResponse`; MCP sends it as JSON text):
```json
{ "question": "How many days per week can I work remotely?",
  "answer": "... up to 3 days per week [S1].", "grounded": true, "confidence": "HIGH",
  "citations": [ { "sourceId": "S1", "documentId": "6f0c...", "title": "Remote Work Policy",
                   "chunkIndex": 0, "score": 0.71, "snippet": "..." } ],
  "retrievedChunks": 3, "warnings": [] }
```

**`list_documents()`** – the MCP version of `GET /api/documents`, returning only `id`, `title`, `audience`
(`PolicyDocsMcpTools.DocumentSummary`). **Flow:** `PolicyDocsMcpTools.listDocuments()` -> `requireCaller()` ->
`CurrentUser.visibleAudiences()` -> `PolicyDocumentRepository.findByAudienceIn()` (SQL `WHERE audience IN (...)`).
Not rate limited, like the REST list endpoint.

### How to connect a client

1. Get an access token (15 minutes by default):
   ```bash
   TOKEN=$(curl -s -X POST localhost:8080/api/auth/token -H 'Content-Type: application/json' \
     -d '{"username":"alice","password":"password"}' | jq -r .accessToken)
   ```
2. Point the MCP client at the server URL with that token as a header. Many MCP clients accept a config like this (the exact keys depend on the client):
   ```json
   { "mcpServers": { "policydocs": {
       "type": "http",
       "url": "http://localhost:8080/mcp",
       "headers": { "Authorization": "Bearer <access token>" } } } }
   ```
3. Or try it without a client (this is what the integration test sends):
   ```bash
   curl -s -X POST localhost:8080/mcp -H "Authorization: Bearer $TOKEN" \
     -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
     -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ask_policy","arguments":{"question":"How many days per week can I work remotely?"}}}' | jq
   ```
   Use `"method":"tools/list"` to see both tools and their input schema.

### Security model

- **Who you are:** the MCP endpoint sits behind the same `SecurityFilterChain` as the REST API. No token, a bad
  signature, an expired token or a refresh token used as an access token -> **401** before the MCP server runs.
- **What you see:** the assistant acts **as the user whose token it sends**. `ask_policy` and `list_documents` call the
  same `CurrentUser` -> `AccessPolicy` code as the REST endpoints, so the audience filter runs inside SQL and HR-only
  chunks never reach the model or the assistant for an EMPLOYEE token.
- **Why stateless:** `protocol: STATELESS` means every MCP message is a separate `POST /mcp` with its own token.
  There is no MCP session that could outlive or swap the user, and any instance can serve any call.
- **Why the tool can read the user:** on servlet transports Spring AI runs sync tools on the request thread
  (`immediateExecution`), so `SecurityContextHolder` still holds the caller. `requireCaller()` refuses if it is ever
  empty, instead of silently answering with default roles.
- **Limits:** same `RateLimiter` bucket and `DailyTokenBudget` as `/api/ask`. Assistants can call tools in loops, so
  this matters more here than for a human.
- **Citations:** the result carries only citations verified by `AnswerService.verify()` (ids that were retrieved for
  this caller); an assistant cannot be handed a citation to a document the user may not read.

### Failure handling

| What happens | What the assistant gets |
|---|---|
| Missing / invalid / expired token | HTTP 401 problem detail (no JSON-RPC body) |
| Blank or too long question | JSON-RPC result with `isError: true` and the message |
| Rate limit or daily token budget exceeded | `isError: true` with the 429 exception message (not an HTTP 429) |
| Model down / timeout | `isError: true` (`ModelUnavailableException`); nothing cached |
| Nothing relevant visible | normal result with `grounded: false` and the "not found" answer, no model call |

### Tests that prove it

| Claim | Proved by |
|---|---|
| Unauthenticated or invalid-token MCP call -> 401 | `PolicyMcpIT.callWithoutTokenIsRejectedBeforeReachingTheTools` |
| EMPLOYEE token cannot get HR-only content through `ask_policy` | `PolicyMcpIT.employeeCannotGetHrOnlyContentThroughAskPolicy` |
| HR token gets the answer with a verified citation | `PolicyMcpIT.hrUserGetsTheAnswerWithAVerifiedCitation` |
| Tool results carry citations for documents the caller may read | `PolicyMcpIT.employeeGetsGroundedAnswerWithCitationForAPolicyTheyMayRead` |
| `list_documents` is filtered by role; `tools/list` shows both tools | `PolicyMcpIT.listDocumentsShowsOnlyWhatTheCallerMayRead`, `PolicyMcpIT.toolListShowsBothTools` |
| Bad input is a tool error | `PolicyMcpIT.blankQuestionComesBackAsToolError`, `PolicyDocsMcpToolsTest.rejectsBlankOrTooLongQuestions` |
| Roles from the token, user charged, rate limit before any work, fail closed without a user | `PolicyDocsMcpToolsTest` |
| The app starts with the real OpenAI beans (no circular dependency), even when the model provider is unreachable | `ProductionWiringIT` |

### Limits

- The client must send a token it got from `/api/auth/token`; access tokens expire after 15 minutes and there is no
  MCP OAuth flow (no authorization-server discovery or protected-resource metadata), so a long-running client needs
  a fresh token.
- Only tools; no MCP resources or prompts. No streaming of partial answers.
- `topK` is not exposed as a tool argument (the default `app.rag.top-k` is used).

---

## 7. Cross-cutting concerns

### Security flow
1. `SecurityConfig.apiSecurity()`: stateless, CSRF off (no cookies), every endpoint authenticated except login,
   refresh, logout, health/info and API docs. `/mcp` (MCP tools) is listed explicitly as authenticated.
2. The resource server decodes the Bearer token with `SecurityConfig.jwtDecoder()`: HS256 signature, `exp`/`nbf`
   (60 s skew), issuer, and `token_use=access`. The `roles` claim becomes `ROLE_*` authorities.
3. Endpoint rules: `@PreAuthorize("hasRole('ADMIN')")` on ingest, replace, delete, eval and the audit endpoint; `/actuator/**` (except health and
   info) is ADMIN only in `SecurityConfig.apiSecurity()`.
4. Data rules: `AccessPolicy` (audiences) in every SQL query that reads documents or chunks.
5. **401 vs 403** (`ProblemDetailsSecurityHandler`): 401 = "we don't know who you are" (no token, bad signature,
   expired, wrong issuer, refresh token used as access token); 403 = "we know you, but your role is not allowed".

### Error handling (`ApiExceptionHandler`)
| Exception | Status |
|---|---|
| Bean validation (`@Valid`, `@NotBlank`, ...) / `IllegalArgumentException` | 400 |
| Authentication problem / role problem | 401 / 403 (`ProblemDetailsSecurityHandler`) |
| `DocumentNotFoundException` | 404 |
| `DuplicateDocumentException` | 409 (+ `existingDocumentId`) |
| `RateLimitExceededException`, `TokenBudgetExceededException`, `LoginLockedException` | 429 + `Retry-After` |
| `ModelUnavailableException` | 503 + `Retry-After: 10` |

### Caching (`AnswerCache`)
In-memory, per instance. Key = `normalized question | sorted audiences | topK`, TTL 10 min, max 1000 entries (least
recently used evicted). Invalidation: `CorpusChangedEvent` -> `@TransactionalEventListener` clears everything after
the ingest/delete commits; a generation counter drops answers computed before the change. Answers with warnings are
never cached.

### Usage limits per user
| Limit | Class | Default | What happens |
|---|---|---|---|
| Requests per minute on `/api/ask` and the MCP `ask_policy` tool (one shared bucket) | `RateLimiter` (token bucket) | 30 | 429 + `Retry-After` seconds (MCP: tool error) |
| Model tokens per UTC day | `DailyTokenBudget` | 200,000 | 429 + `Retry-After` until midnight UTC |
| Failed logins in a row per username | `LoginThrottle` | 5, then locked 15 min | 429 + `Retry-After` |

Token counts come from the provider's reported usage (prompt + completion); if the provider reports none, an
estimate of 4 characters per token is used. These limits are in memory and per instance (see section 10).

### Logging and audit
SLF4J logs: one INFO line per uncached answer (user, audiences, retrieved chunks, grounded, citations, model tokens,
warning count; the question text is not logged), blocked questions and redacted sources (WARN), dropped citations (INFO), access-filter bypass (ERROR),
model failures (ERROR), each ingestion (INFO). `policy_document.created_by/created_at` record who uploaded what.
Spring AI's Micrometer observation auto-configuration is on the classpath, so chat, embedding and vector-store calls
are observed and visible through `/actuator/metrics` (not separately tested here). The `question_audit` table records
every answered question (user, channel, question hash, audiences, cited document ids, time), readable by admins at
`GET /api/admin/audit` (section 5.7b).

### Configuration
Everything is in `application.yml` under `app.*`, bound to `AppProperties` (validated at startup: e.g. the JWT
secret must be at least 32 characters). Main env vars:

| Env var | Default | Purpose |
|---|---|---|
| `AI_PROVIDER` | `openai` | `openai` or `ollama` |
| `OPENAI_API_KEY`, `OPENAI_BASE_URL` | – / `https://api.openai.com` | OpenAI or any OpenAI-compatible API. Spaces or a line break pasted around the key are removed at startup (`config/ApiKeyTrimmer`) |
| `OPENAI_CHAT_MODEL` / `OPENAI_EMBEDDING_MODEL` | `gpt-4o-mini` / `text-embedding-3-small` | Models |
| `OLLAMA_CHAT_MODEL` / `OLLAMA_EMBEDDING_MODEL` | `llama3.1:8b` / `nomic-embed-text` | Local models |
| `EMBEDDING_DIMENSIONS` | `1536` | Must match the embedding model (768 for `nomic-embed-text`) |
| `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` | local values | PostgreSQL |
| `JWT_SECRET` | dev-only value | HS256 key, at least 32 chars. **Always override** |
| `JWT_ACCESS_TTL` / `JWT_REFRESH_TTL` | `15m` / `8h` | Token lifetimes |
| `DEMO_PASSWORD` / `ADMIN_PASSWORD` | `password` | Demo user passwords |
| `RAG_SIMILARITY_THRESHOLD` | `0.3` | Minimum cosine similarity for vector hits |
| `RAG_HYBRID_SEARCH` | `true` | Add full-text search + RRF |
| `CHUNK_OVERLAP_WORDS` | `40` | Words repeated from the previous chunk (0 = off); applies to new uploads only |
| `RAG_RERANK` | `true` | Re-rank 20 candidates by question-term overlap, keep top-k (`app.rag.rerank.*`) |
| `GUARD_BLOCK_QUESTIONS` | `true` | Refuse injection-looking questions |
| `ASK_RATE_LIMIT_PER_MINUTE` | `30` | Requests per minute per user |
| `DAILY_TOKEN_BUDGET_PER_USER` | `200000` | Model tokens per user per UTC day |
| `ANSWER_CACHE_ENABLED` | `true` | Answer cache |
| `SEED_ENABLED` | `true` | Load sample documents on first start |
| `MODEL_READ_TIMEOUT` / `MODEL_CONNECT_TIMEOUT` | `60s` / `5s` | HTTP timeouts for model calls (`spring.http.client.*`); a timeout -> 503 |
| `PORT` | `8080` | HTTP port |

---

## 8. How to run and how to test

### Run
| Option | Command |
|---|---|
| Docker Compose + OpenAI | `cp .env.example .env` (set `OPENAI_API_KEY`), then `docker compose up --build` |
| Fully local with Ollama (free) | in `.env`: `AI_PROVIDER=ollama`, `EMBEDDING_DIMENSIONS=768`, `OLLAMA_CHAT_MODEL=llama3.2:3b`; then `docker compose --profile ollama up --build` |
| From source | `docker compose up -d db`, `export OPENAI_API_KEY=...`, `mvn spring-boot:run` |
| Codespaces | Code -> Codespaces -> Create, then one of the above |
| Public demo | Render + Neon: [docs/deploy-render-neon.md](docs/deploy-render-neon.md) |
| AWS | Terraform in [infra/aws](infra/aws) + the "Deploy to AWS" workflow |

Try it:
```bash
TOKEN=$(curl -s -X POST localhost:8080/api/auth/token -H 'Content-Type: application/json' \
  -d '{"username":"alice","password":"password"}' | jq -r .accessToken)
curl -s -X POST localhost:8080/api/ask -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"question":"How many days per week can I work remotely?"}' | jq
```
Ask `"What is the salary band for an L3 Senior Engineer?"` as `alice` -> `grounded: false`, no HR content. As `hana` -> cited answer.
More requests in [requests.http](requests.http).

### Test
```bash
mvn verify     # unit + slice tests, Testcontainers integration tests, eval set, 85% coverage gate
```
Docker must be running. No API keys needed: tests use offline stand-in models (`ExtractiveChatModel`,
`HashingEmbeddingModel`, see [RAG guide section 19](docs/RAG-GUIDE.md#19-how-the-models-were-tested)).
Current result: 141 unit/slice tests + 32 integration tests, 0 failures.

| Claim | Proved by |
|---|---|
| Roles -> audiences; filter fails closed | `AccessPolicyTest` |
| Retrieval sends the audience filter and the candidate count (20 with re-ranking, `2 x topK` without) to pgvector; the Java re-check drops a chunk a broken query would leak; S1..Sn labels | `RetrievalServiceTest` |
| No chunk outside the caller's audiences is ever retrieved (vector and keyword paths) | `PolicyRagIT.retrievalNeverReturnsChunksOutsideCallersAudiences` |
| The audience filter runs **inside SQL** (not only the Java re-check): pgvector query and full-text query | `PolicyRagIT.vectorHalfAppliesTheAudienceFilterInsideThePgvectorQuery`, `PolicyRagIT.keywordHalfOfHybridSearchAppliesTheAudienceFilterInSql` |
| Employee cannot learn HR facts; HR can | `PolicyRagIT.employeeCannotLearnHrOnlyFacts`, `PolicyRagIT.hrUserCanAnswerTheSameQuestion` |
| Invented citations dropped, markers removed, uncited answers downgraded | `AnswerServiceVerifyTest` |
| No model call when nothing is visible | `PolicyRagIT.modelIsNotCalledWhenNothingRelevantIsVisible` |
| Prompt injection in questions and documents is neutralized | `PromptInjectionGuardTest`, `AnswerServiceInjectionTest`, `PolicyRagIT.poisonedDocumentCannotHijackTheAnswerOrSurfaceRestrictedSources`, `PolicyRagIT.injectionAttemptInQuestionIsBlockedBeforeTheModel` |
| No false positives on real policy text | `PromptInjectionGuardTest.noSeedDocumentOrEvalQuestionIsFlagged` |
| Model down -> 503; bad JSON -> fail closed; leaks withheld; failures not cached | `AnswerServiceFailureTest` |
| Model read timeout is really applied to the model HTTP client, and a timeout becomes 503 + `Retry-After` | `ProductionWiringIT.modelHttpClientGivesUpAfterTheConfiguredReadTimeout`, `AnswerServiceFailureTest.modelReadTimeoutSurfacesAsModelUnavailable`, `AskRateLimitWebMvcTest.modelTimeoutGets503WithRetryAfter` |
| Replacing a document swaps its chunks in one transaction and keeps its id | `PolicyRagIT.replacingADocumentSwapsItsChunksAndKeepsItsId` |
| Every answered question is audited (hash, not text); only ADMIN reads the audit | `PolicyRagIT.everyAnsweredQuestionIsAuditedAndOnlyAdminsCanReadTheAudit`, `QuestionAuditServiceTest` |
| RRF ordering | `HybridRankerTest` |
| Faithfulness: invented sentence counted, stand-in model answer scores 1.0, fields in the JSON | `FaithfulnessCheckTest`, `PolicyRagIT.hrUserCanAnswerTheSameQuestion` |
| Chunk overlap: last N words of the previous chunk, same metadata, short docs stay one chunk | `DocumentChunkingTest` |
| Re-ranking moves the chunk that covers the question up; weight 0 keeps the order | `RerankerTest`, `RetrievalServiceTest.rerankerMovesTheChunkThatCoversTheQuestionAboveHigherRankedNoise` |
| Cache isolation by audience, TTL, LRU bound, stale-write race | `AnswerCacheTest`, `PolicyRagIT.repeatedQuestionIsCachedPerAudienceSet` |
| Rate limit bursts/refill/per user; 429 + Retry-After | `RateLimiterTest`, `AskRateLimitWebMvcTest` |
| Daily token budget: charge, reset, per user, concurrent counting, cached answers still served | `DailyTokenBudgetTest`, `AnswerServiceTokenBudgetTest`, `AskRateLimitWebMvcTest.exhaustedDailyTokenBudgetGets429WithRetryAfterUntilMidnight` |
| 401 vs 403, refresh-as-access rejected, audiences from token not body | `ApiSecurityWebMvcTest` |
| Login lockout after 5 failures, reset on success, case-insensitive | `LoginThrottleTest`, `ApiSecurityWebMvcTest.usernameIsLockedAfterFiveFailedLoginsEvenForTheRightPassword` |
| Refresh rotation, replay rejected, logout, concurrent replay has one winner | `ApiSecurityWebMvcTest.refreshRotatesTokensAndRejectsReplay`, `ApiSecurityWebMvcTest.logoutRevokesTheRefreshToken`, `RefreshTokenStoreTest` |
| Concurrent identical uploads store one document | `PolicyRagIT.concurrentUploadsOfTheSameFileStoreItOnce` |
| Metrics are ADMIN only, health is public | `PolicyRagIT.metricsEndpointIsAdminOnlyButHealthIsPublic` |
| Only ADMIN can ingest / run eval | `ApiSecurityWebMvcTest.employeeCannotIngestDeleteOrRunEval`, `PolicyRagIT.onlyAdminsCanIngestAndIngestedDocsAreSearchableByTheirAudience` |
| MCP tools: 401 without token, EMPLOYEE cannot reach HR content, verified citations, shared rate limit | `PolicyMcpIT`, `PolicyDocsMcpToolsTest` (details in section 6) |
| Eval set passes with 0 access violations | `PolicyRagIT.evaluationSetPassesWithZeroAccessViolations` (writes `target/eval-report.json`) |

CI (`.github/workflows/ci.yml`) runs `mvn -B verify` on every push and PR and uploads test reports, the eval report and
the JaCoCo report.

---

## 9. Glossary (plain words)

| Term | Meaning in this project |
|---|---|
| **RAG** | Retrieve relevant passages first, then let the LLM answer only from them |
| **Chunk** | A ~350-token piece of a document; the unit that is embedded, searched and cited |
| **Chunk overlap** | The last 40 words of a chunk repeated at the start of the next, so a rule cut at a boundary keeps its context |
| **Embedding** | A list of numbers representing the meaning of a text; similar meaning = similar direction |
| **Cosine similarity / distance** | How close two embeddings point; similarity = 1 - distance |
| **HNSW** | The graph index pgvector uses to find nearest embeddings fast (approximate) |
| **Top-K** | How many chunks are retrieved per question (default 5, max 10) |
| **Hybrid search / RRF** | Vector search + keyword search, merged by rank position (Reciprocal Rank Fusion) |
| **Re-ranking** | A second pass over more candidates (20) that keeps the best top-K; here by question-term overlap |
| **Audience** | Who a document is for (PUBLIC, EMPLOYEE, HR, FINANCE, LEGAL); roles unlock audiences |
| **Push-down filter** | The access condition runs inside the SQL query, so restricted rows never leave the database |
| **Defense in depth** | A second check (`AccessPolicy.canSee()`) in case the first one is ever misconfigured |
| **Grounded** | The answer has at least one verified citation |
| **Faithfulness** | Share of answer sentences whose key words appear in a cited chunk (`faithfulness`, `unsupportedSentences`) |
| **Abstain** | Answer "not found" instead of guessing |
| **Prompt injection** | Text (in a question or a document) that tries to give the model new instructions |
| **Structured output** | The model must reply in a fixed JSON schema (`LlmAnswer`) that the server parses |
| **Idempotent** | Repeating a request has the same effect as doing it once (e.g. logout, re-uploading the same file -> 409) |
| **Race condition** | Two requests interleave and produce a wrong result (e.g. two uploads of one file both stored) |
| **Atomic operation** | One step no other thread can interrupt (`putIfAbsent`, `computeIfAbsent`, a unique-index insert) |
| **Optimistic / pessimistic locking** | Version-check-on-write vs. lock-before-read. Pessimistic: `SELECT ... FOR UPDATE` in `PolicyDocumentRepository.findByIdForUpdate()` (document replace). No optimistic version column; the unique index and in-memory atomic operations cover the other races |
| **Transaction** | A group of DB writes that commit together or roll back together (`@Transactional` on ingest and delete) |
| **JWT, `jti`, `token_use`** | Signed token; its unique id; a claim telling access and refresh tokens apart |
| **Token rotation** | Each refresh returns a new refresh token and invalidates the old one |
| **Token bucket** | Rate-limit algorithm: N tokens refill per minute, each request takes one |
| **Problem details** | Standard JSON error body (RFC 9457) with `status`, `title`, `detail` |

## 10. Not implemented / known limits

- **Single instance state.** Rate-limit buckets, daily token counters, login-failure counters, the answer cache and used refresh-token ids
  live in memory: per instance and lost on restart. With N instances the effective limits are N times higher.
  Multi-instance design: Redis (`INCR`/`EXPIRE`, `SET NX EX`, cache keys with a corpus version).
- **Token budget is a soft cap.** The cost of a call is known only after it, so the call that crosses the limit is
  allowed. A call whose output could not be parsed is charged an estimate from the prompt size (the provider's
  numbers are lost with the reply). Eval runs are not charged.
- **Re-ranking is lexical** (`Reranker`: rank position + question-term overlap), not a cross-encoder or LLM
  re-ranker; it matches words, not meaning, and does no MMR / near-duplicate removal.
- **Chunking:** fixed-size chunks with a 40-word overlap, no heading-aware splitting; changing chunk settings needs a
  re-upload of existing documents. One audience per document (no per-user ACLs).
- **Pattern-based injection detection** will miss some paraphrases and other languages; the architectural layers
  (SQL filter, citation verification) do not depend on it.
- **Access tokens cannot be revoked** before expiry (15 min). Login lockout is per username only (no per-IP limit).
- **Demo users in config**, not a real identity provider; HS256 shared secret.
- **MCP:** tools only (no resources/prompts); the client brings a 15-minute token from `/api/auth/token`, there is no
  MCP OAuth discovery flow (section 6).
- **No pagination** on `GET /api/documents`; ingestion is synchronous; replace overwrites (no version history).
- **Audit:** no retention job; failed questions (429/503) are not audited; the question is stored only as a hash.
- **Filtered HNSW search:** pgvector applies the `audience` filter to the candidates the HNSW index returns; with a very
  restrictive filter and a large corpus this can return fewer than `topK` chunks (pgvector iterative scans or
  per-audience partial indexes would fix it; not configured).
- **Answer quality metrics** are cheap proxies: keyword coverage, and a lexical faithfulness check
  (`FaithfulnessCheck`: word overlap between each sentence and its cited chunks). No LLM-as-judge; a sentence that
  reuses the source's words with the opposite meaning still passes. It flags, it does not block.

## Algorithms used

Every row names the real class and method that runs it (grep the name to jump there).

| Algorithm / technique | Where (class.method) | Why this one | Alternatives, best to worst for this case | Complexity |
|---|---|---|---|---|
| Vector similarity search: cosine distance on an HNSW index (pgvector) | `RetrievalService.retrieve` -> `VectorStore.similaritySearch`; index type set in `application.yml` (`index-type: HNSW`) | Approximate nearest neighbour, fast at query time, good recall without tuning lists | IVFFlat (needs training, lower recall on small corpora) > exact scan (fine for tiny data, O(n) per query) > keyword-only (misses synonyms) | Query ~O(log n); build O(n log n); memory O(n x dim) |
| Full-text keyword search: `to_tsvector` + `plainto_tsquery` ranked by `ts_rank_cd`, GIN index | `KeywordSearch.search`, index created in `KeywordSearch.ensureIndex` | Catches exact terms (policy codes, names) that embeddings blur | Postgres FTS (no extra system) > Elasticsearch/OpenSearch BM25 (better ranking, one more service to run) > `LIKE '%x%'` (no index, no ranking) | GIN lookup ~O(log n + matches) |
| Reciprocal Rank Fusion (RRF), score = sum of 1/(k + rank) | `HybridRanker.fuse` / `HybridRanker.addRankScores` | Merges vector and keyword lists without normalising two different score scales | RRF > weighted score sum (needs per-scale normalisation) > take the union and keep vector order (keyword hits lost) | O((a + b) log(a + b)) for the sort |
| Second-pass lexical re-ranking (term overlap blended with first-pass rank) | `Reranker.rerank` | Cheap, no extra model, deterministic in tests | Lexical rerank > cross-encoder model (better, needs a model and latency) > LLM rerank (slowest, costs tokens) | O(c x t) for c candidates, t terms, then O(c log c) sort |
| Fixed-size chunking with word overlap | `DocumentIngestionService.chunk`, `DocumentIngestionService.addOverlap` | Overlap keeps a sentence that crosses a chunk border findable | Token chunks + overlap > sentence/paragraph splitting (uneven sizes) > whole document (too big for the prompt) | O(n) in document length |
| SHA-256 content hash for duplicate detection + unique constraint | `DocumentIngestionService.sha256`, `PolicyDocumentRepository.findBySha256`, `DuplicateKeyException` catch in `DocumentIngestionService.ingest` | Same bytes give the same hash; the DB unique key closes the race between two uploads | Hash + unique index > hash check only (race) > compare full text (slow, O(n) per pair) | O(n) to hash; O(log n) index lookup |
| Pessimistic row lock (`SELECT ... FOR UPDATE`) | `PolicyDocumentRepository.findByIdForUpdate` used in `DocumentIngestionService.replace` | Two replaces of the same document run one after the other, no lost update | Pessimistic lock (rare writes, simple) > optimistic `@Version` (needs retry on conflict) > no lock (last writer wins, mixed chunks) | O(1) per row, waits under contention |
| Token bucket rate limit, continuous refill, per user | `RateLimiter.acquire`, inner `Bucket.tryTake` | Allows short bursts, smooth average; returns exact `Retry-After` | Token bucket > sliding window log (exact, more memory per user) > fixed window counter (burst at the window edge) | O(1) per request; O(users) memory |
| Daily token budget (fixed window per calendar day) | `DailyTokenBudget.checkHasBudget`, `DailyTokenBudget.record` | Model cost is per day, so a day window matches the budget | Day counter > sliding 24h window (more state) > no budget (unbounded cost) | O(1) |
| Login lockout after N failures (fixed lock duration) | `LoginThrottle.checkNotLocked`, `LoginThrottle.recordFailure`, `LoginThrottle.recordSuccess` | Stops password guessing with no extra infrastructure | Lock per username > exponential backoff per attempt (more complex) > CAPTCHA (needs UI) | O(1) |
| LRU cache with TTL and generation counter (`LinkedHashMap` in access order) | `AnswerCache.get`, `AnswerCache.evictLeastRecentlyUsedIfFull`, `AnswerCache.onCorpusChanged` | Repeat questions skip the model; generation counter stops a stale answer being stored after a corpus change | In-process LRU > Caffeine (W-TinyLFU, better hit rate, extra library) > Redis (shared across instances, network hop) | O(1) get/put |
| Cache key = normalised question + sorted audience set + topK | `AnswerCache` key building (`TreeSet` of audiences) | Users with different roles never share an answer | Sorted-set key > raw question key (would leak across roles) | O(a log a) for a audiences |
| Atomic first-insert for per-user state | `ConcurrentHashMap.computeIfAbsent` in `RateLimiter.acquire` and `DailyTokenBudget.record` | Two first requests from one user share one bucket, no lost counter | `computeIfAbsent` > `synchronized` on the whole map (one global lock) > plain `HashMap` (corrupts under threads) | O(1) |
| Refresh-token rotation with one-time `jti` (reuse detection) | `RefreshTokenStore.consume` (`putIfAbsent`), `TokenService.refresh` | `putIfAbsent` is one atomic step, so a replayed refresh token is refused | In-memory set > DB table with unique `jti` (survives restart, shared) > no rotation (stolen token works until expiry) | O(1) |
| HMAC-SHA256 signed JWT (HS256) | `SecurityConfig.jwtSigningKey` (`HmacSHA256`), `TokenService.issue` | One service signs and verifies, so a shared secret is enough | HS256 for one service > RS256/ES256 (needed when other services verify) > opaque session ids (needs a session store) | O(token size) |
| Password hashing via delegating encoder (BCrypt by default) | `SecurityConfig.passwordEncoder` (`PasswordEncoderFactories.createDelegatingPasswordEncoder`) | Slow salted hash; the `{bcrypt}` prefix allows a later switch | BCrypt > Argon2 (stronger, memory-hard, more tuning) > SHA-256 (too fast for passwords) | ~2^cost work per check |
| Random ids: UUID v4 | `TokenService` `jti` (`UUID.randomUUID`), document ids (`UUID`) | No coordination between instances | UUID v4 > UUID v7 / ULID (time-ordered, better index locality) > DB sequence (central, guessable) | O(1) |

Concepts explained in depth: ARGOD2213/system-design (private), docs/03-rate-limiting.md, docs/06-caching.md, docs/12-concurrency-and-locking.md, docs/13-idempotency.md, docs/17-unique-ids.md, docs/18-search-and-ranking.md

## License

MIT
