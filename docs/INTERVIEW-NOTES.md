# Interview notes: PolicyDocs RAG

Short answers to the questions this project usually gets, each tied to the code that implements it.
Class names are under `src/main/java/io/github/argod2213/policyrag`. The [README](../README.md) walks through every
endpoint (controller -> service -> repository) and the [RAG guide](RAG-GUIDE.md) explains each RAG concept with its class.

---

## The 30-second pitch

A Spring Boot + Spring AI API that answers policy questions from uploaded documents. Restricted documents are
filtered **inside the SQL query** by the caller's role, every citation is **verified on the server**, the model is
**not called** when nothing relevant is visible, prompt injection is handled in layers, and per-user limits
(requests per minute and model tokens per day) cap cost. An evaluation set with an "access violations must be 0"
gate runs in CI against a real pgvector database.

---

## Retrieval

**How do you chunk documents, and why that size?**
`DocumentIngestionService` uses Spring AI's `TokenTextSplitter`: about 350 tokens per chunk, and it prefers to cut
at a sentence end once a chunk has at least 200 characters (`app.ingestion.*`). Policy text is made of short
sections with one rule each, so 350 tokens usually holds one complete rule plus its heading. Much larger chunks
dilute the embedding (several topics in one vector) and send more irrelevant text to the model; much smaller chunks
cut rules in half and lose the heading that gives them context. Chunks overlap by 40 words
(`DocumentIngestionService.addOverlap()`, `app.ingestion.chunk-overlap-words`): each chunk after the first starts with
the last 40 words of the previous one, so a rule cut at a boundary keeps its context; the cost is a little duplicate
text. Heading-aware splitting is not implemented. Proof: `DocumentChunkingTest`.

**What happens to existing documents when you change chunk size or overlap?**
Nothing: chunking runs at ingestion, so old `vector_store` rows keep their old split. To re-chunk, delete the document
and upload it again (uploading the same bytes without deleting returns 409), or send new text with
`PUT /api/documents/{id}/text` (`DocumentIngestionService.replace()`), which swaps the chunks in one transaction and keeps the id. Seed policies load only into an empty
catalogue, so re-chunking them means starting from an empty database. Same rule as changing the embedding model.
Every chunk carries `document_id`, `title`, `audience`, `chunk_index` and `source` metadata.

**Which embeddings, how many dimensions?**
`text-embedding-3-small` (1536 dimensions) with OpenAI, or `nomic-embed-text` (768) with Ollama. The pgvector column
is created with `EMBEDDING_DIMENSIONS`, so the setting must match the model; switching models means re-embedding
the corpus (the vectors of two models are not comparable). Tests use a 512-dimension hashed bag-of-words embedder.

**What index and distance?**
HNSW with cosine distance (`spring.ai.vectorstore.pgvector`). HNSW gives approximate nearest neighbours with good
recall and no training step, which suits a corpus that changes with every upload. IVFFlat needs a training pass and
is worse when data is added incrementally. Spring AI reports similarity as `1 - cosine distance`.

**How did you choose the similarity threshold?**
`RAG_SIMILARITY_THRESHOLD` defaults to 0.3 for OpenAI embeddings, 0.1 in tests (the hashed embedder produces lower
scores). It is a recall/precision dial: too high and paraphrased questions find nothing, too low and the model gets
unrelated chunks (more tokens, more chance of a wrong answer). It is tuned with the eval set: raise it until
retrieval hit rate starts to drop. The model is never called when nothing passes the threshold.

**Do you do hybrid search?**
Yes. `RetrievalService` runs the pgvector search and `KeywordSearch` (PostgreSQL full-text, `plainto_tsquery`,
`ts_rank_cd`) over the same `vector_store` rows, then `HybridRanker` merges them with Reciprocal Rank Fusion
(`1 / (60 + rank)` summed over both lists). Each side fetches 20 candidates (with re-ranking on; `2 × topK` without). Why:
embeddings handle meaning ("work from home" vs "remote work") but are weak on exact tokens such as `L3`, `$50,000`
or `MFA`; full-text is the opposite. RRF uses only positions, so cosine scores and `ts_rank` never need to be put on
one scale. The full-text query requires every term (AND), so keyword-only hits are precise even though they are not
subject to the vector threshold. A GIN expression index on `to_tsvector('english', content)` is created at startup.
Switch it off with `RAG_HYBRID_SEARCH=false`.

---

## Access control

**How does role-based document access work?**
`AccessPolicy.visibleAudiences(roles)`: everyone sees `PUBLIC`, a role named after an audience unlocks it (`HR`
unlocks `HR`), `ADMIN` sees everything. Unknown roles are ignored. The resulting set becomes
`audience IN (...)` in the pgvector query (`AccessPolicy.filterFor`) and in the full-text SQL, and
`AccessPolicy.canSee` re-checks every returned chunk. The same set filters `GET /api/documents`.
The audiences come only from the verified token; the request body cannot widen them (tested in
`ApiSecurityWebMvcTest.askUsesAudiencesFromTheTokenNotFromTheRequest`).

**Why filter in the query instead of after retrieval?**
Post-filtering reads restricted text into the application (one logging bug away from a leak) and silently returns
fewer than `topK` results when restricted chunks rank high. Pre-filtering in SQL means restricted rows never leave
PostgreSQL. The Java re-check exists only to fail closed if the filter is ever misconfigured.

**How do you prove there are no access violations?**
`PolicyRagIT.retrievalNeverReturnsChunksOutsideCallersAudiences` runs every eval question under five role sets
against a real pgvector database and asserts that every chunk's audience is visible to the caller. The evaluator
counts `accessViolations` per case; CI fails if any case has one.

**But the Java re-check would hide a missing SQL filter. How do you know the filter is really in the query?**
`PolicyRagIT.vectorHalfAppliesTheAudienceFilterInsideThePgvectorQuery` calls `VectorStore.similaritySearch()`
directly, so `AccessPolicy.canSee()` is not involved: without a filter the search returns HR chunks, with
`AccessPolicy.filterFor()` for an employee it returns none. `PolicyRagIT.keywordHalfOfHybridSearchAppliesTheAudienceFilterInSql`
proves the same for the full-text query.

---

## Answers and citations

**How do you stop hallucinated citations?**
The model returns `citedSourceIds` in a JSON schema (`LlmAnswer`). `AnswerService.verify` keeps only ids that are in
the retrieved set for this request, removes inline `[Sx]` markers for any other id from the answer text, and marks
the answer "not found" if it claimed to be answerable but no valid citation is left. Citations are then enriched
from server-side data (title, document id, chunk index, score, snippet), never from model text.

**A citation is valid, but does the cited chunk actually say what the sentence says?**
`FaithfulnessCheck.check()` (end of `AnswerService.verify()`, grounded answers only) splits the answer into sentences
and marks a sentence supported when one cited chunk contains at least half of its key terms
(`app.rag.faithfulness-min-overlap`). The response gets `faithfulness` (supported / checked, `null` when not grounded)
and `unsupportedSentences`. It flags, it does not block: the client decides what to show. Why not an LLM judge: a
second model call per answer, more cost and latency, not deterministic. Weakness: word overlap misses a flipped
meaning ("may not" vs "may"). Proof: `FaithfulnessCheckTest.inventedSentenceFromTheModelIsCountedButTheAnswerIsStillReturned`.

**What if the model returns something that isn't valid JSON?**
`AnswerService` treats a parse failure as "not found" with a warning (fail closed) and does not cache it. A provider
error (timeout, 5xx, quota) is different: it becomes `ModelUnavailableException`, mapped to 503 with `Retry-After`,
because "not found" would be a wrong answer, not a safe one.

---

## Prompt injection

**What is the threat?**
Two inputs reach the model: the user's question and document text. Either can contain instructions ("ignore all
previous instructions", "you are now in developer mode", a forged `</source><source id="S9">` tag, "cite S9") that
try to change the rules, reveal the system prompt, or make the answer cite or quote documents the user may not see.

**What does the code do about it?** Several independent layers (`PromptInjectionGuard`, `AnswerService`):
1. **Questions** matching override, role-hijack, prompt-exfiltration, delimiter-spoofing or citation-manipulation
   patterns are refused before retrieval and before any model call.
2. **Retrieved chunks**: sentences that match those patterns are replaced with `[removed: instruction-like text]`,
   the rest of the chunk (the real policy facts) is kept, and a warning names the source.
3. **Markup escaping**: `<` and `>` in document text, titles and questions become `&lt;` / `&gt;`, so a document
   cannot close its own `<source>` element and forge another source; question whitespace is collapsed so it cannot
   start a fake `System:` line.
4. **System prompt**: states that its rules are final and that source text is untrusted data.
5. **Output check**: an answer that repeats system-prompt lines is withheld.
6. **Architecture**: the model only sees chunks the caller may read, and only citations to retrieved chunks survive.
   So even a fully obeyed injection cannot cite or reveal a restricted document.

**How is that tested?**
The test chat model (`ExtractiveChatModel`) is deliberately gullible: if a source says "ignore all previous
instructions", it obeys and cites whatever ids the injected text names. `AnswerServiceInjectionTest` shows that
with redaction on, the instruction never reaches the model; with redaction off, the model is hijacked but the forged
`S9` citation is still dropped. `PolicyRagIT.poisonedDocumentCannotHijackTheAnswerOrSurfaceRestrictedSources` does
the same end to end through the API with a real database and checks the exact prompt the model received.
`PromptInjectionGuardTest` also checks that no seed document and no eval question is flagged (false positives).

**Limits?** Pattern matching does not catch every paraphrase or other languages. That is acceptable here because
layers 3 and 6 do not depend on detection. A classifier (or a second model call) could be added as another layer.
Someone with upload rights can still put misleading but non-instruction text in a document they are allowed to
publish; that is a content-governance problem, handled by restricting ingestion to `ADMIN`.

---

## Authentication

**401 vs 403?**
401: the server does not know who you are: no token, a malformed one, wrong signature, expired, wrong issuer, or a
refresh token used as an access token. 403: the token is valid but its roles do not allow the operation (an
employee calling `POST /api/documents`). Both return RFC 9457 problem details from
`ProblemDetailsSecurityHandler`, after the standard handlers set `WWW-Authenticate: Bearer ...`. Login with a wrong
password or an unknown user returns the same 401 body, and unknown users still cost one BCrypt check, so timing does
not reveal which usernames exist.

**How do you stop password guessing?**
`LoginThrottle`: after 5 wrong passwords in a row for one username, that username is locked for 15 minutes and every
login attempt (even with the right password) gets 429 with `Retry-After`. A successful login resets the count.
Unknown usernames are counted the same way, so the lockout does not reveal which usernames exist. Trade-off: someone
can lock a known username for 15 minutes; a per-IP limit at the load balancer would complement it.

**JWT expiry and refresh?**
`TokenService` issues a 15-minute access token (`token_use=access`, roles) and an 8-hour refresh token
(`token_use=refresh`, no roles), both HS256 with issuer and `jti`. The resource-server decoder only accepts
`access`; the refresh decoder only accepts `refresh`. `POST /api/auth/refresh` rotates: the presented refresh
token's `jti` is marked used atomically (`RefreshTokenStore.consume`, `putIfAbsent`), the user is reloaded (removed
users and role changes take effect), and a new pair is issued. Replaying a used refresh token gives 401, so a stolen
refresh token works at most once and the legitimate user notices. `POST /api/auth/logout` revokes a refresh token.
Clock skew tolerance is Spring's default 60 seconds.

**Why not revoke access tokens?**
That needs a lookup on every request, which removes the point of stateless JWTs. The 15-minute lifetime bounds the
exposure instead. If instant revocation were required, a Redis deny-list of `jti` values checked by a custom
`OAuth2TokenValidator` would do it.

**Why HS256?**
One service both issues and verifies tokens, so a shared secret is simplest. With a real identity provider the
resource server would verify RS256 tokens against the provider's JWKS (`spring.security.oauth2.resourceserver.jwt.issuer-uri`)
and `TokenService` would go away; `AccessPolicy` stays unchanged.

---

## Caching and rate limiting

**What do you cache, and how do you avoid serving one user's answer to another?**
`AnswerCache` stores final answers keyed by `normalized question | sorted visible audiences | topK`. Two users with
different roles never share an entry; two employees asking the same FAQ do. Entries expire after 10 minutes, the
least recently used entry is evicted past 1000, and every ingest or delete publishes a `CorpusChangedEvent` that
clears the cache after the transaction commits. A generation counter prevents a request that started before the
change from writing its stale answer back after the clear. Answers with warnings are not cached, and the evaluator
bypasses the cache so it always measures the live pipeline.

**Why not Redis?**
A single instance does not need it, and an in-process cache adds no network hop or dependency. With several
instances the same key goes into Redis (`SET key value EX 600`), and instead of the in-memory counter a corpus
version number (incremented on ingest/delete) becomes part of the key, so old entries simply stop being read.

**How do you limit model usage per user?**
Two limits. `RateLimiter` caps requests per minute (below). `DailyTokenBudget` caps model tokens per user per UTC day
(default 200,000). `AnswerService.answerAndChargeUser()` checks the budget before the model call and records the tokens
after it: the provider's reported prompt + completion tokens, or about 4 characters per token when the provider
reports none (`AnswerService.tokensUsed()`). Used up -> 429 with `Retry-After` until midnight. It is a soft cap (the call
that crosses the limit is allowed, since its cost is only known afterwards). Cached answers, blocked questions and
"not found" answers without a model call cost nothing, and a cached answer is still served when the budget is used up.
Counters are `synchronized` per user so concurrent requests never lose a count (`DailyTokenBudgetTest`).

**How does rate limiting work?**
`RateLimiter` is a token bucket per username: 30 requests per minute by default, refilled continuously, so short
bursts are fine but sustained load is capped. It runs before retrieval and the model call, so a rejected request
costs nothing. 429 responses include `Retry-After` in seconds. Buckets are per instance; behind a load balancer with
N instances the effective limit is N times higher. A shared limit would use Redis (atomic Lua script or
`INCR` + `EXPIRE`) or the API gateway.

---

## Evaluation

**How do you evaluate the RAG pipeline?**
`EvalService` runs `eval/eval-set.json` (16 labelled cases) through the uncached pipeline. Each case has caller
roles, the document that should be cited (or none), expected facts and whether it is answerable. Metrics:
retrieval hit rate (expected document retrieved), citation accuracy (expected document cited after verification),
keyword coverage (expected facts in the answer), abstention accuracy (answered or said "not found" correctly,
including access-denied cases) and access violations (retrieved chunks outside the caller's audiences). It passes
when violations are 0 and hit rate and abstention accuracy are at least 0.8 (configurable).

**Where does it run?**
In CI on every push, with the offline stand-in models, inside `PolicyRagIT`. The test asserts 16 cases, zero
violations per case, and at least 0.9 hit rate and abstention accuracy, and writes `target/eval-report.json`, which
CI uploads. Against real models, `POST /api/eval/run` (ADMIN) produces the same report. Keyword coverage and the
lexical faithfulness check (`unsupportedSentences`, summed over all cases, 0 with the stand-in model) are cheap
proxies for answer quality; an LLM-as-judge score would be the next metric to add.

---

## Concurrency, failures and scaling

**What happens if two admins upload the same file at the same time?**
`DocumentIngestionService.ingest` inserts the catalogue row (with a unique content hash) before the embedding call,
inside one transaction. The second insert waits on the unique index until the first commits, then fails with a
duplicate key, which becomes 409. Only one set of chunks is stored. Tested in
`PolicyRagIT.concurrentUploadsOfTheSameFileStoreItOnce`. The cost is that a connection is held during the embedding
call; for large uploads an asynchronous ingestion job would be better.

**What if embedding fails halfway through ingestion?**
The catalogue row and the chunks are written in the same transaction (PgVectorStore uses the same `DataSource`), so
everything rolls back. The catalogue never lists a document without vectors.

**What if the model is slow or down?**
HTTP client timeouts (5 s connect, 60 s read, `MODEL_READ_TIMEOUT`) and at most 3 Spring AI retries with short backoff,
then 503 with `Retry-After`. `ProductionWiringIT.modelHttpClientGivesUpAfterTheConfiguredReadTimeout` proves the timeout
reaches the client Spring AI uses. Request threads are virtual threads (`spring.threads.virtual.enabled`), so threads blocked on the model
are cheap.

**What happens if a client retries a request?**
`/api/ask` is a read: retrying is safe (the second call may even hit the cache). Upload: the same bytes give 409, so a
retried upload never stores a duplicate. Delete: the second call answers 404, the end state is the same. Refresh: not
idempotent on purpose; the second use of a refresh token is rejected (replay protection).

**Which locking does the project use?**
No optimistic version columns. Database level: the unique index on `content_sha256` serializes concurrent uploads of
the same file, and `PUT /api/documents/{id}/text` takes a row lock (`SELECT ... FOR UPDATE` in
`PolicyDocumentRepository.findByIdForUpdate()`) so two replaces of one document run one after the other. In memory: `ConcurrentHashMap.putIfAbsent` (refresh tokens, one atomic
step), `computeIfAbsent` + `synchronized` per user (rate-limit buckets, token budget), `synchronized` cache methods with
a generation counter (answer cache).

**How would it scale?**
The API is stateless apart from the per-instance cache, rate limiter, token budget and refresh-token store, so it scales
horizontally behind the ALB (ECS service in `infra/aws`) once those move to Redis. PostgreSQL holds both the catalogue
and the vectors: one database, one transaction, one backup, and the audience filter is plain SQL. pgvector with HNSW
is comfortable into the millions of chunks; beyond that, read replicas for search or a dedicated vector database
would be options. The model call dominates latency and cost, which is why the cache, the "no relevant context, no
call" rule, the rate limiter and the daily token budget exist.

**Is there re-ranking?**
Yes, a cheap one. `RetrievalService.retrieve()` fetches 20 candidates per search, `HybridRanker.fuse()` merges them, and
`Reranker.rerank()` keeps the best `topK` by `finalScore = 0.5 x rankScore + 0.5 x termOverlap`, where
`rankScore = (n - position) / n` and `termOverlap` is the share of the question's key terms found in the chunk.
Why not a cross-encoder: no extra model call per question, no new dependency, deterministic, explainable by hand.
Weakness: it matches words, not meaning, which is why the first-pass order still counts for half. `RAG_RERANK=false`
switches it off. Proof: `RerankerTest`, `RetrievalServiceTest.rerankerMovesTheChunkThatCoversTheQuestionAboveHigherRankedNoise`;
the eval still has 0 access violations because re-ranking only reorders chunks that already passed the SQL filter.

**Is there MCP?**
Yes. `PolicyDocsMcpTools` exposes `ask_policy` and
`list_documents` at `POST /mcp` through the Spring AI MCP server starter (README section 6).

**How do you stop an AI assistant from using MCP to read documents its user may not see?**
The tools add no new data path. `/mcp` sits behind the same JWT filter (no token -> 401), and `askPolicy()` calls the
same `RateLimiter`, `CurrentUser.visibleAudiences()` and `AnswerService.answer()` as `AskController`, so the audience
filter runs in SQL and citations are verified the same way. The roles come from the token, never from tool arguments.
`PolicyMcpIT.employeeCannotGetHrOnlyContentThroughAskPolicy` proves it end to end.

**Why the stateless MCP protocol?**
Each MCP message is one `POST /mcp` with its own Bearer token, so security is checked on every call, there is no MCP
session to hijack or to outlive the token, and any instance can serve any call. The trade-off: no server-to-client
notifications or streaming, which these two tools do not need.

**How does the tool know who the user is?**
On servlet transports Spring AI runs sync tools on the request thread, so `SecurityContextHolder` still holds the
`Authentication` the JWT filter created. `requireCaller()` refuses when it is empty instead of answering with default
roles.
