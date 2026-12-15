# PolicyDocs RAG: Secure RAG Policy Engine

[![CI](https://github.com/argod2213/secure-rag-policy-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/argod2213/secure-rag-policy-engine/actions/workflows/ci.yml)

A retrieval-augmented generation (RAG) API that answers questions about company policy documents.
Answers come **only from cited sources**, and users can **only retrieve documents their role allows**.

**Stack:** Java 21 · Spring Boot 3.5 · Spring AI 1.1 · PostgreSQL + pgvector · Spring Security (JWT) · Flyway · Testcontainers · JaCoCo · Docker · GitHub Actions · AWS (ECS Fargate, RDS, ALB, Secrets Manager) · Terraform

---

## What it does

| Capability | How it is implemented |
|---|---|
| **Document ingestion** | Upload PDF / DOCX / HTML / Markdown / text. Apache Tika extracts the text, which is normalized and split into ~350-token chunks with Spring AI's `TokenTextSplitter`, embedded, and stored in pgvector. A content SHA-256 hash (unique in the database) stops the same document from being ingested twice, even by two concurrent uploads. |
| **Hybrid retrieval** | pgvector cosine similarity over an HNSW index (configurable `topK` and similarity threshold) **plus** PostgreSQL full-text search over the same chunks, merged with Reciprocal Rank Fusion. Embeddings catch paraphrases; full-text catches exact tokens like `L3`, `$50,000` or `MFA`. |
| **Answers grounded in cited sources** | Retrieved chunks are labelled `S1..Sn` and sent to the model with strict grounding rules. The model must cite source ids, and the server **verifies** every citation against the retrieved set. Invented ids are dropped (and their `[Sx]` markers removed from the text), and an answer with no valid citation is downgraded to "not found". |
| **JWT auth + role-based filtering** | Stateless HS256 access tokens (15 min) carry a `roles` claim; single-use refresh tokens (8 h) rotate on every refresh. Each role unlocks a document audience (`PUBLIC`, `EMPLOYEE`, `HR`, `FINANCE`, `LEGAL`). The audience filter is **pushed down into both SQL queries** (vector and full-text), so restricted chunks never leave the database or reach the LLM. Results are re-checked afterwards as defense in depth (fail closed). |
| **Prompt-injection defense** | Questions that try to override the rules are refused before retrieval or any model call. Instruction-like sentences inside retrieved documents are redacted, markup is escaped so a document cannot forge a `<source>` tag, and answers that echo the system prompt are withheld. The architectural guarantees above mean even a fully hijacked model cannot cite a restricted document. |
| **Structured outputs** | The model returns a typed `LlmAnswer` record (`answer`, `citedSourceIds`, `answerable`, `confidence`) through Spring AI's `BeanOutputConverter`/JSON schema. Output that does not match the schema fails closed. |
| **Cost and abuse controls** | Per-user token-bucket rate limit on `/api/ask` (429 + `Retry-After`), an answer cache keyed by question **and** the caller's audiences (cleared on every ingest/delete), and no model call at all when nothing relevant is visible. |
| **Evaluation set** | `eval/eval-set.json` holds 16 labelled cases, including access-control cases ("an employee asks about HR salary bands") and out-of-scope questions. The evaluator reports retrieval hit rate, citation accuracy, keyword coverage, abstention accuracy and **access violations (must be 0)**. It runs in CI on every push. |

## Architecture

```mermaid
flowchart LR
    U[Client] -- "POST /api/auth/token<br/>POST /api/auth/refresh" --> A[AuthController<br/>access + refresh JWT]
    U -- "Bearer JWT<br/>POST /api/ask" --> Q[AskController<br/>rate limit per user]
    Q --> AP[AccessPolicy<br/>roles → visible audiences]
    Q --> C{AnswerCache<br/>question + audiences}
    C -- miss --> G[AnswerService]
    G --> PG[PromptInjectionGuard<br/>block / redact / escape]
    G --> R[RetrievalService]
    R -- "cosine search<br/>WHERE audience IN (...)" --> V[(PostgreSQL + pgvector)]
    R -- "full-text search<br/>WHERE audience IN (...)" --> V
    R -- "RRF fusion + re-check" --> G
    G -- "grounding prompt +<br/>JSON schema" --> L[LLM<br/>OpenAI / Ollama]
    L -- "LlmAnswer (structured)" --> G
    G -- "verify citations,<br/>check output" --> Q
    ADM[Admin] -- "POST /api/documents" --> I[DocumentIngestionService<br/>Tika → chunk → embed]
    I --> V
    I -. "CorpusChangedEvent<br/>(after commit)" .-> C
```

Request flow for `POST /api/ask`:
1. Spring Security validates the JWT (signature, expiry, issuer, `token_use=access`), and the `roles` claim becomes authorities. Missing or bad token: **401**.
2. The per-user rate limiter takes a token. Out of tokens: **429** with `Retry-After`, before any retrieval or model cost.
3. `AccessPolicy` turns the roles into visible audiences: everyone gets `PUBLIC`, each role unlocks its own audience, and `ADMIN` sees everything. The audiences come only from the token, never from the request body.
4. The answer cache is checked with the key `normalized question | sorted audiences | topK`.
5. `PromptInjectionGuard` scans the question. An override attempt is answered with a refusal; no retrieval, no model call.
6. `RetrievalService` runs the vector search and the full-text search, both with `audience IN [...]` in SQL, fuses them with RRF and re-checks every chunk's audience.
7. If nothing relevant is visible, the API **abstains without calling the model**. This saves cost and gives the model nothing restricted to leak.
8. Each chunk is sanitized (instruction-like sentences redacted, markup escaped), then `ChatClient` is called with the numbered sources and returns a structured `LlmAnswer`.
9. Citations are verified against the retrieved set and enriched with title, chunk index, score and snippet. Security notes go into `warnings`.

Deeper answers to the usual interview questions (chunking, thresholds, hybrid search, injection, JWT refresh,
caching, rate limiting, evaluation, scaling) are in [docs/INTERVIEW-NOTES.md](docs/INTERVIEW-NOTES.md).

## Quick start

There are three ways to run it:

| Where | Cost | Guide |
|---|---|---|
| Your computer (Docker) | free with Ollama, cents with OpenAI | below |
| GitHub Codespaces (browser, nothing to install) | free monthly hours | below |
| Public URL: Render + Neon | free tiers + OpenAI usage | [docs/deploy-render-neon.md](docs/deploy-render-neon.md) |

### Option A: Docker Compose with OpenAI
```bash
cp .env.example .env            # put your OPENAI_API_KEY in .env
docker compose up --build
```

### Option B: fully local with Ollama (free, no API key)
```bash
cp .env.example .env
# in .env set: AI_PROVIDER=ollama, EMBEDDING_DIMENSIONS=768, OLLAMA_CHAT_MODEL=llama3.2:3b
docker compose --profile ollama up --build
```
The app waits for Ollama to be healthy, then pulls the chat and embedding models on first start.
That takes a few minutes. `llama3.2:3b` fits a laptop with about 8 GB of RAM; the default `llama3.1:8b` needs more.

### Option C: GitHub Codespaces
On GitHub click **Code → Codespaces → Create codespace**. The dev container includes Java 21, Maven
and Docker. In the terminal run Option A or B, then open the forwarded port 8080.

### Option D: run from source
```bash
docker compose up -d db
export OPENAI_API_KEY=sk-...
mvn spring-boot:run
```

On first start, nine sample policies for the fictional company *Northwind Labs* are ingested
(see `src/main/resources/seed`). Swagger UI is served at <http://localhost:8080/swagger-ui.html>.

## Try it

Demo users (password `password` locally, or `DEMO_PASSWORD`; `admin` uses `ADMIN_PASSWORD` if set):

| User | Roles | Can see |
|---|---|---|
| `alice` | EMPLOYEE | PUBLIC, EMPLOYEE |
| `hana` | EMPLOYEE, HR | + HR |
| `felix` | EMPLOYEE, FINANCE | + FINANCE |
| `admin` | ADMIN | everything; can ingest, delete and run evals |

```bash
TOKENS=$(curl -s -X POST localhost:8080/api/auth/token -H 'Content-Type: application/json' \
  -d '{"username":"alice","password":"password"}')
TOKEN=$(echo "$TOKENS" | jq -r .accessToken)        # 15 minutes
REFRESH=$(echo "$TOKENS" | jq -r .refreshToken)     # 8 hours, single use

curl -s -X POST localhost:8080/api/ask -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"question":"How many days per week can I work remotely?"}' | jq
```

```json
{
  "question": "How many days per week can I work remotely?",
  "answer": "Full-time employees who have completed probation may work remotely up to 3 days per week [S1].",
  "grounded": true,
  "confidence": "HIGH",
  "citations": [
    {
      "sourceId": "S1",
      "documentId": "6f0c...",
      "title": "Remote Work Policy",
      "chunkIndex": 0,
      "score": 0.71,
      "snippet": "# Remote Work Policy ## Eligibility and schedule All full-time employees ..."
    }
  ],
  "retrievedChunks": 5,
  "warnings": []
}
```
*(Example shape. The exact wording depends on the model.)*

Now ask `"What is the salary band for an L3 Senior Engineer?"` as `alice`: you get
`grounded: false` and no HR content. Ask as `hana` and you get the cited answer.

When the access token expires, exchange the refresh token for a new pair (the old refresh token stops working):
```bash
curl -s -X POST localhost:8080/api/auth/refresh -H 'Content-Type: application/json' \
  -d "{\"refreshToken\":\"$REFRESH\"}" | jq
```

### API

| Method | Path | Role | Description |
|---|---|---|---|
| POST | `/api/auth/token` | public | Exchange username/password for an access token and a refresh token |
| POST | `/api/auth/refresh` | public (refresh token) | Rotate: new token pair, old refresh token invalidated |
| POST | `/api/auth/logout` | public (refresh token) | Revoke a refresh token |
| POST | `/api/ask` | any | Ask a question → grounded, cited, structured answer (rate limited) |
| GET | `/api/documents` | any | List documents visible to the caller |
| POST | `/api/documents` (multipart) | ADMIN | Upload a file with `title` and `audience` |
| POST | `/api/documents/text` | ADMIN | Ingest raw text/Markdown as JSON |
| DELETE | `/api/documents/{id}` | ADMIN | Delete a document and all of its chunks |
| POST | `/api/eval/run` | ADMIN | Run the evaluation set against the live models |
| GET | `/actuator/health` | public | Liveness/readiness |

## Evaluation

Run `POST /api/eval/run` as `admin` to score the live system. The report contains:

| Metric | Meaning |
|---|---|
| `retrievalHitRate` | Share of answerable cases where the expected document was retrieved |
| `citationAccuracy` | Share of answerable cases where the expected document was cited |
| `keywordCoverage` | Average share of expected facts (e.g. `"$500"`, `"16 weeks"`) present in the answer |
| `abstentionAccuracy` | Answered when it should, said "not found" when it should (including access-denied cases) |
| `accessViolations` | Retrieved chunks outside the caller's audiences. **Must be 0.** |
| `results[]` | Per-case detail: roles, hits, grounded flag and the answer text |

Real numbers depend on the model and embedding provider you configure, so run it against your own setup.
In CI the same evaluator runs against the offline stand-in models on every push; the integration test asserts
16 cases, zero access violations for every case, and hit rate and abstention accuracy of at least 0.9. The report is
uploaded as the `test-reports` artifact (`target/eval-report.json`). With the stand-in models it currently reads:
retrieval hit rate 1.0, citation accuracy 0.917, abstention accuracy 0.938, access violations 0.

The pass criteria are configurable: `accessViolations == 0`, `retrievalHitRate >= 0.8` and `abstentionAccuracy >= 0.8`.

## Testing

```bash
mvn verify          # unit + slice tests, Testcontainers integration tests, eval set, coverage gate
```

Docker must be running for the integration tests. No API keys are needed.

| Layer | Tests | What they prove |
|---|---|---|
| Unit | `AccessPolicyTest`, `AnswerServiceVerifyTest`, `PromptInjectionGuardTest`, `AnswerServiceInjectionTest`, `AnswerServiceFailureTest`, `AnswerCacheTest`, `HybridRankerTest`, `RateLimiterTest`, `RefreshTokenStoreTest`, ... | role → audience rules, citation verification and marker stripping, injection detection with no false positives on the seed corpus, what each defense layer adds against a gullible model, model outage (503) vs bad output (fail closed), cache isolation by audience, TTL and stale-write race, RRF ordering, token bucket refill, single-use refresh under concurrency |
| Web slice (`@WebMvcTest`) | `ApiSecurityWebMvcTest`, `AskRateLimitWebMvcTest` | real security filter chain: 401 for missing, malformed, expired, foreign-key, foreign-issuer and refresh-as-access tokens; 403 for valid tokens without the role; audiences taken from the token not the body; refresh rotation, replay and logout; 429 with `Retry-After` |
| Integration (`PolicyRagIT`) | real PostgreSQL + pgvector via **Testcontainers**, real JWT flow, real `PgVectorStore`, real `ChatClient` structured-output parsing | every eval question × five role sets never retrieves a chunk outside the caller's audiences; the full-text half of hybrid search filters by audience in SQL; employee cannot learn HR facts, HR can; a poisoned document cannot hijack the answer and the model never sees the injected text; only ADMIN can ingest; concurrent identical uploads store one document; cache hits per audience set; the eval set passes with zero access violations |

To keep CI fast, free and deterministic, the tests replace the LLM and embedding model with offline
test doubles (a hashed bag-of-words embedder and an extractive answerer that still returns structured JSON).
The answerer is deliberately gullible: it obeys a source that says "ignore all previous instructions", which
lets the tests show what happens when an injection reaches the model. Everything else, including the database,
vector search, security and output parsing, is the production code path. JaCoCo fails the build below 85% line
coverage (currently about 93%).

## Project layout

```
src/main/java/io/github/argod2213/policyrag
├── access/      Audience enum + AccessPolicy (roles → audiences → SQL filter)
├── security/    JWT access/refresh tokens, SecurityFilterChain, 401/403 problem details, token endpoints
├── document/    Ingestion pipeline (Tika, chunking, embedding), catalogue repository, seeding
├── rag/         Hybrid retrieval, prompt-injection guard, prompt construction, structured answer,
│                citation verification, answer cache
├── eval/        Evaluation set runner and metrics
├── config/      Typed @ConfigurationProperties
└── web/         RFC 9457 problem-details error handling, per-user rate limiter
src/main/resources
├── db/migration Flyway migrations
├── seed/        Sample policy documents (fictional company)
└── eval/        Labelled evaluation set
infra/aws/       Terraform for AWS (VPC, ALB, ECS Fargate, RDS, Secrets Manager, ECR, OIDC)
```

## Deploying

- **Free public demo:** Render + Neon. See [`docs/deploy-render-neon.md`](docs/deploy-render-neon.md) and `render.yaml`.
- **AWS:** see below.

### AWS (Terraform)

[`infra/aws`](infra/aws) provisions the full stack as code: VPC, an Application Load Balancer, ECS Fargate, RDS PostgreSQL with pgvector,
Secrets Manager, ECR, CloudWatch, and a GitHub OIDC role. The **Deploy to AWS** GitHub Actions workflow builds the image, pushes it to ECR
and rolls the ECS service, with no long-lived AWS keys stored in GitHub. See [`infra/aws/README.md`](infra/aws/README.md) for the diagram, cost notes and steps.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `AI_PROVIDER` | `openai` | `openai` or `ollama` |
| `OPENAI_API_KEY` | – | Required when using OpenAI (or an OpenAI-compatible API) |
| `OPENAI_BASE_URL` | `https://api.openai.com` | e.g. `https://openrouter.ai/api` for OpenRouter |
| `OPENAI_CHAT_MODEL` / `OPENAI_EMBEDDING_MODEL` | `gpt-4o-mini` / `text-embedding-3-small` | With OpenRouter: `openai/gpt-4o-mini` / `openai/text-embedding-3-small` |
| `EMBEDDING_DIMENSIONS` | `1536` | Must match the embedding model (`768` for `nomic-embed-text`) |
| `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` | local compose values | PostgreSQL connection |
| `DEMO_PASSWORD` / `ADMIN_PASSWORD` | `password` | Demo user passwords; set a private `ADMIN_PASSWORD` on any public deployment |
| `PORT` | `8080` | HTTP port (set automatically by Render and similar hosts) |
| `JWT_SECRET` | dev-only value | HS256 signing key, at least 32 chars. **Always override.** |
| `JWT_ACCESS_TTL` / `JWT_REFRESH_TTL` | `15m` / `8h` | Access and refresh token lifetimes |
| `RAG_SIMILARITY_THRESHOLD` | `0.3` | Minimum cosine similarity for vector hits |
| `RAG_HYBRID_SEARCH` | `true` | Add PostgreSQL full-text search and fuse with RRF |
| `GUARD_BLOCK_QUESTIONS` | `true` | Refuse questions that match prompt-injection rules |
| `ASK_RATE_LIMIT_PER_MINUTE` | `30` | Per-user limit on `/api/ask` |
| `ANSWER_CACHE_ENABLED` | `true` | In-process answer cache (10 min TTL, 1000 entries) |
| `SEED_ENABLED` | `true` | Load the sample documents on first start |

## Design decisions and trade-offs

- **Filter in the database, not after.** Filtering retrieved chunks in Java would still pull restricted text into
  the application and would silently shrink `topK`. Pushing `audience IN (...)` into both SQL queries means the
  restricted rows are never read, and a Java re-check catches a broken filter (fail closed, logged as an error).
- **Verification beats instructions.** The prompt asks the model to cite only given sources, but the guarantee is
  the server-side check: a citation is kept only if its id was retrieved for this caller.
- **Prompt-injection detection is a pattern layer, not a classifier.** It is deterministic, cheap and tested against
  the seed corpus for false positives. It will not catch every paraphrase, which is why the architectural layers
  (filtered retrieval, citation verification) do not depend on it.
- **Hybrid with AND semantics.** Full-text hits must contain every term of the question, so keyword-only hits are
  precise even though they skip the vector similarity threshold. RRF merges ranks, so no score normalization is needed.
- **Short access tokens, rotating refresh tokens.** A stolen access token is useful for 15 minutes; a refresh token
  works once and roles are reloaded on refresh. Access tokens are not revocable before expiry (stateless by design).
- **In-process state** (rate-limit buckets, cache, used refresh-token ids) keeps the demo dependency-free. With more
  than one instance these move to Redis with the same keys; see [docs/INTERVIEW-NOTES.md](docs/INTERVIEW-NOTES.md).

## Failure modes

| Failure | Behaviour |
|---|---|
| Model provider down, timeout, quota | Bounded retries (3 attempts, ≤ 4 s backoff), then **503** with `Retry-After`. Nothing cached. |
| Model returns text that is not the JSON schema | Fail closed: "not found" with a warning. Not cached. |
| Model cites ids it was not given | Citations dropped, `[Sx]` markers removed, answer downgraded if nothing valid remains. |
| Embedding provider fails during ingest | Transaction rolls back: no catalogue row, no chunks. Seeding logs an error and retries on next start. |
| Same file uploaded twice concurrently | Unique hash index serializes them; one gets 201, the other 409. |
| Vector filter misconfigured | Post-retrieval audience check drops the chunk and logs an error. |
| Too many questions from one user | 429 with `Retry-After`; no retrieval or model cost. |

## Security notes and limitations

- The demo users are for local development. In production, point the resource server at a real identity provider; the role-to-audience mapping stays the same.
- Prompt-injection defense is layered (see above). Its strongest property is architectural: the model only ever sees documents the caller is already allowed to read, and only citations to those documents survive.
- Each document has a single audience. Finer-grained ACLs (per-user or per-group) would extend `AccessPolicy` and the chunk metadata.
- Rate limits, cache and refresh-token revocation are per instance. See the interview notes for the multi-instance design.

## License

MIT
