# Interview Q&A: PolicyDocs RAG

Every question below has a short answer in plain words, then **In this repo:** with the exact class, method, file
and test to open while explaining it. Classes live under `src/main/java/io/github/argod2213/policyrag/`, tests under
`src/test/java/io/github/argod2213/policyrag/`. Where the project does not do something, the answer says
**Not in this repo** and how it would be added.

Related docs: [README](../README.md) (endpoint-by-endpoint walkthrough), [INTERVIEW-NOTES](INTERVIEW-NOTES.md)
(longer answers), [RAG-GUIDE](RAG-GUIDE.md) (RAG concepts mapped to classes).

---

## 1. Project overview

**Q1. What does this project do, in one minute?**
It is a Spring Boot + Spring AI API that answers company-policy questions from uploaded documents (RAG). Each user
only gets answers from documents their role allows, every citation is checked on the server, and the model is not
called when nothing relevant is visible. Admins upload, replace and delete documents; the same features are offered
to AI assistants as MCP tools.
In this repo: `rag/AskController.ask()` -> `rag/AnswerService.answer()`; `document/DocumentController`;
`mcp/PolicyDocsMcpTools`; README section 1.

**Q2. What is the tech stack and why these choices?**
Java 21, Spring Boot 3.5, Spring AI (OpenAI or Ollama), PostgreSQL with pgvector, Flyway, Spring Security
(JWT resource server), Testcontainers. Postgres holds both the document catalogue and the vectors, so one
transaction covers both and the role filter is plain SQL.
In this repo: `pom.xml`; `src/main/resources/application.yml`; `db/migration/V1__policy_document.sql`.

**Q3. Walk me through one request end to end.**
`POST /api/ask` with a JWT: the controller rate-limits the user, takes the visible audiences from the token, and
calls the answer pipeline. The pipeline checks the cache, blocks injection-looking questions, retrieves chunks with
the audience filter inside SQL, calls the model with a JSON schema, verifies citations, checks faithfulness, then the
controller writes an audit row.
In this repo: `AskController.ask()`, `AnswerService.answer()`, `AnswerService.answerWithContext()`,
`RetrievalService.retrieve()`, `AnswerService.verify()`, `audit/QuestionAuditService.record()`;
test `PolicyRagIT.employeeGetsGroundedAnswerWithCitation`.

---

## 2. Architecture and design

**Q4. How is the code organised?**
Plain Spring layering by feature: controller -> service -> repository, with `access/`, `audit/`, `document/`,
`rag/`, `security/`, `web/`, `mcp/`, `eval/`, `config/` packages. Repositories are plain SQL with `JdbcClient`, so
every query can be read directly.
In this repo: README section 3 (project structure); `document/PolicyDocumentRepository`, `audit/QuestionAuditRepository`.

**Q5. Why JdbcClient and not JPA?**
The tables are small and the queries are simple; plain SQL shows exactly what runs (for example the `FOR UPDATE`
lock and the `UUID[]` search) with no hidden lazy loading. JPA would add entities and mapping for little gain.
In this repo: `PolicyDocumentRepository.insert()`, `PolicyDocumentRepository.findByIdForUpdate()`,
`QuestionAuditRepository.findPage()`.

**Q6. Why pgvector instead of a dedicated vector database?**
One database means one transaction (catalogue row + chunks commit together), one backup, and the access filter is
an ordinary `WHERE` on the chunk metadata. pgvector with an HNSW index is fine into millions of chunks; beyond that a
dedicated vector store could be swapped in behind Spring AI's `VectorStore` interface.
In this repo: `application.yml` (`spring.ai.vectorstore.pgvector`, `index-type: HNSW`, `COSINE_DISTANCE`);
`DocumentIngestionService.ingest()` (`vectorStore.add()` in the same `@Transactional`).

**Q7. How do you switch between OpenAI and a local model?**
`AI_PROVIDER=openai` or `ollama` picks the Spring AI auto-configuration; the code only uses the `ChatClient` and
`VectorStore` abstractions. `EMBEDDING_DIMENSIONS` must match the embedding model.
In this repo: `application.yml` (`spring.ai.model.chat`, `spring.ai.model.embedding`); `docker-compose.yml` (ollama profile).

---

## 3. Documents: upload, update, delete

**Q8. What happens when an admin uploads a document?**
The bytes are hashed (duplicate check), text is extracted (Tika for PDF/DOCX/HTML), cleaned, cut into ~350-token
chunks with a 40-word overlap, the catalogue row is inserted, then the chunks are embedded and stored, all in one
transaction. After commit the answer cache is cleared.
In this repo: `DocumentController.upload()`, `DocumentController.ingestText()`, `DocumentIngestionService.ingest()`,
`DocumentIngestionService.chunk()`, `DocumentIngestionService.addOverlap()`;
tests `PolicyRagIT.onlyAdminsCanIngestAndIngestedDocsAreSearchableByTheirAudience`, `PolicyRagIT.multipartUploadIsChunkedWithAudience`, `DocumentChunkingTest`.

**Q9. How do you update an existing document?**
`PUT /api/documents/{id}/text` replaces the content and keeps the id. Inside one transaction it locks the row,
chunks the new text first (a bad file changes nothing), deletes the old chunks, embeds and inserts the new ones, and
updates the row; if embedding fails everything rolls back and the old version stays searchable.
In this repo: `DocumentController.replaceText()`, `DocumentIngestionService.replace()`,
`PolicyDocumentRepository.findByIdForUpdate()`, `PolicyDocumentRepository.updateContent()`;
test `PolicyRagIT.replacingADocumentSwapsItsChunksAndKeepsItsId`.

**Q10. Why not just delete and re-upload?**
That works too, but the document gets a new id, so audit rows and links pointing at the old id break, and between
the two calls the document is missing. Replace does the swap atomically. Replace is text/Markdown only.
In this repo: `DocumentIngestionService.replace()` javadoc; README section 5.6b.

**Q11. How does delete keep the catalogue and the vectors consistent?**
Chunks (`vector_store` rows with that `document_id`) and the catalogue row are deleted in one `@Transactional`
method, so either both go or neither does. There is no foreign key because the link lives in JSON metadata.
In this repo: `DocumentIngestionService.delete()`; README section 4 (last paragraph).

**Q12. What if the uploaded file has no text (a scanned PDF)?**
Extraction gives blank text and the request fails with 400 before anything is stored. OCR is **not in this repo**;
it would be a step before `normalize()` (for example Tesseract through Tika's OCR parser).
In this repo: `DocumentIngestionService.ingest()` ("Document contains no extractable text"), `ApiExceptionHandler.badRequest()`.

---

## 4. Retrieval

**Q13. How do you chunk, and why 350 tokens with overlap?**
Policies are short sections with one rule each, so ~350 tokens usually holds a full rule plus its heading. The last
40 words of each chunk are repeated at the start of the next, so a rule cut at a boundary keeps its context.
In this repo: `DocumentIngestionService` constructor (`TokenTextSplitter`), `DocumentIngestionService.addOverlap()`;
`application.yml` `app.ingestion.*`; test `DocumentChunkingTest.eachChunkAfterTheFirstStartsWithTheLastWordsOfThePreviousOne`.

**Q14. Which embeddings and index?**
`text-embedding-3-small` (1536 dims) or `nomic-embed-text` (768), stored in a pgvector column with an HNSW index and
cosine distance. Changing the embedding model means re-embedding everything, because vectors from two models are not
comparable.
In this repo: `application.yml` (`spring.ai.openai.embedding`, `spring.ai.vectorstore.pgvector`); tests use
`support/HashingEmbeddingModel`.

**Q15. What is hybrid search and why use it?**
Vector search finds meaning ("work from home" = "remote work"), full-text search finds exact tokens (`L3`, `MFA`,
amounts). Both run over the same rows with the same audience filter and are merged with Reciprocal Rank Fusion,
which only uses rank positions, so the two score scales never need to match.
In this repo: `RetrievalService.retrieve()`, `KeywordSearch.search()`, `KeywordSearch.ensureIndex()`, `HybridRanker.fuse()`;
test `HybridRankerTest.chunkFoundByBothSearchesRanksFirst`.

**Q16. Is there re-ranking?**
Yes, a cheap lexical one: 20 candidates are fetched, then re-scored by 50% rank position and 50% question-term
overlap, and the best top-K are kept. A cross-encoder re-ranker is **not in this repo**; it would replace
`Reranker.rerank()` at the cost of an extra model call.
In this repo: `Reranker.rerank()`, `KeyTerms`; tests `RerankerTest`,
`RetrievalServiceTest.rerankerMovesTheChunkThatCoversTheQuestionAboveHigherRankedNoise`.

**Q17. What does the similarity threshold do?**
Vector hits below the threshold (0.3 for OpenAI) are dropped. When nothing the user may see passes, the answer is
"not found" and the model is not called at all, which saves cost and avoids guessing.
In this repo: `application.yml` `app.rag.similarity-threshold`; `AnswerService.answerWithContext()` step 3;
test `PolicyRagIT.modelIsNotCalledWhenNothingRelevantIsVisible`.

---

## 5. Answers, hallucination and citations

**Q18. How do you stop the model from inventing citations?**
The model must return JSON (`LlmAnswer`) with the source ids it used. The server keeps only ids that were actually
retrieved for this caller, strips other `[Sx]` markers from the text, and turns an "answerable" reply with no valid
citation into "not found". Citation details come from our own data, not from model text.
In this repo: `rag/LlmAnswer`, `AnswerService.verify()`, `AnswerService.stripUnverifiedMarkers()`;
test `AnswerServiceVerifyTest.keepsValidCitationsAndDropsHallucinatedOnes`.

**Q19. A citation is real, but does the chunk say what the sentence says?**
A faithfulness check marks a sentence as supported when one cited chunk contains at least half of its key terms; the
response carries a `faithfulness` score and `unsupportedSentences`. It flags, it does not block. An LLM-as-judge is
**not in this repo** (extra cost and not deterministic).
In this repo: `FaithfulnessCheck.check()`, called at the end of `AnswerService.verify()`;
test `FaithfulnessCheckTest.inventedSentenceFromTheModelIsCountedButTheAnswerIsStillReturned`.

**Q20. What if the model returns invalid JSON?**
That is bad output, not an outage: the answer becomes "not found" with a warning (fail closed), it is not cached,
and the estimated tokens are still charged.
In this repo: `AnswerService.answerWithContext()` (catch block), `AnswerService.isUnparseableOutput()`;
tests `AnswerServiceFailureTest.unparseableModelOutputFailsClosedAsNotFound`, `AnswerServiceFailureTest.failedAnswersAreNotCachedSoTheNextCallRetries`.

**Q21. How is the prompt built?**
A fixed system prompt with the grounding rules, and a user prompt with each chunk in a `<source id="S1">` block
followed by the question. Markup in documents is escaped so a document cannot fake a source tag.
In this repo: `PromptFactory.systemPrompt()`, `PromptFactory.userPrompt()`; test `PromptFactoryTest.numbersSourcesAndAppendsQuestion`.

---

## 6. Security and access control

**Q22. How does role-based document access work?**
Every document has one audience (PUBLIC, EMPLOYEE, HR, FINANCE, LEGAL). Roles from the JWT map to visible audiences
(everyone sees PUBLIC, `HR` unlocks HR, `ADMIN` sees all), and that set becomes `audience IN (...)` inside the
pgvector and full-text queries, so restricted chunks never leave the database.
In this repo: `access/AccessPolicy.visibleAudiences()`, `AccessPolicy.filterFor()`, `security/CurrentUser.visibleAudiences()`;
tests `AccessPolicyTest`, `PolicyRagIT.vectorHalfAppliesTheAudienceFilterInsideThePgvectorQuery`,
`PolicyRagIT.keywordHalfOfHybridSearchAppliesTheAudienceFilterInSql`.

**Q23. Why filter in SQL and not after retrieval?**
Post-filtering would pull restricted text into the app (one log line away from a leak) and return fewer than top-K
results. The Java re-check `AccessPolicy.canSee()` still runs on every chunk, only as a fail-closed backup.
In this repo: `RetrievalService.retrieve()`; test `RetrievalServiceTest.chunkOutsideTheCallersAudiencesIsDroppedEvenIfAQueryReturnsIt`.

**Q24. Can a user ask for more access in the request body?**
No. Audiences are computed only from the verified token's roles; the request has no audience field.
In this repo: `AskController.ask()`; test `ApiSecurityWebMvcTest.askUsesAudiencesFromTheTokenNotFromTheRequest`.

**Q25. 401 vs 403?**
401 means "we don't know who you are" (no token, bad signature, expired, wrong issuer, refresh token used as access
token). 403 means "we know you, but your role is not allowed" (an employee uploading a document). Both are returned
as RFC 9457 problem details.
In this repo: `security/ProblemDetailsSecurityHandler`, `SecurityConfig.apiSecurity()`;
tests `ApiSecurityWebMvcTest.missingTokenIs401WithBearerChallengeAndProblemBody`, `ApiSecurityWebMvcTest.employeeCannotIngestDeleteOrRunEval`.

**Q26. How do JWT login and refresh work?**
`POST /api/auth/token` checks the password with BCrypt and returns a 15-minute access token and an 8-hour refresh
token (HS256, `token_use` claim). Refresh rotates: the old refresh token's `jti` is consumed atomically, so a replayed
refresh token gets 401.
In this repo: `security/AuthController.token()`, `AuthController.refresh()`, `TokenService.issue()`, `TokenService.refresh()`,
`RefreshTokenStore.consume()`; tests `ApiSecurityWebMvcTest.refreshRotatesTokensAndRejectsReplay`, `RefreshTokenStoreTest.concurrentReplayHasExactlyOneWinner`.

**Q27. How do you stop password guessing?**
After 5 wrong passwords in a row a username is locked for 15 minutes (429 with `Retry-After`), even for the right
password. Unknown usernames are counted the same way so the lock does not reveal which users exist. A per-IP limit is
**not in this repo** (it belongs at the load balancer).
In this repo: `security/LoginThrottle.checkNotLocked()`, `LoginThrottle.recordFailure()`;
tests `LoginThrottleTest`, `ApiSecurityWebMvcTest.usernameIsLockedAfterFiveFailedLoginsEvenForTheRightPassword`.

**Q28. Can you revoke an access token?**
**Not in this repo**: access tokens are stateless and live 15 minutes. Instant revocation would need a deny-list of
`jti` values (for example in Redis) checked by a custom token validator on every request.
In this repo: `TokenService` (short TTL), `application.yml` `app.security.token-ttl`.

---

## 7. Prompt injection

**Q29. What is prompt injection here and how do you handle it?**
Text in a question or a document that tries to give the model new instructions ("ignore all previous
instructions"). Layers: suspicious questions are blocked before retrieval, instruction-like sentences in chunks are
redacted, markup is escaped, the system prompt says sources are untrusted, answers that repeat the system prompt are
withheld, and citation checks stop any injected reference to a document that was not retrieved.
In this repo: `rag/PromptInjectionGuard.scan()`, `PromptInjectionGuard.sanitize()`, `PromptInjectionGuard.leaksSystemPrompt()`;
tests `AnswerServiceInjectionTest`, `PolicyRagIT.poisonedDocumentCannotHijackTheAnswerOrSurfaceRestrictedSources`,
`PolicyRagIT.injectionAttemptInQuestionIsBlockedBeforeTheModel`.

**Q30. Doesn't pattern matching miss paraphrases?**
Yes, it can. That is why the most important layers (SQL audience filter and server-side citation checks) do not
depend on detecting the attack; even a fully obeyed injection cannot reveal a restricted document. False positives
are tested against all seed documents.
In this repo: `PromptInjectionGuardTest.noSeedDocumentOrEvalQuestionIsFlagged`,
`AnswerServiceInjectionTest.evenAHijackedModelCannotCiteASourceThatWasNotRetrieved`.

---

## 8. Database

**Q31. Which tables are there and why?**
`policy_document` (one row per document: title, audience, content hash, chunk count, who uploaded),
`vector_store` (one row per chunk with text, JSON metadata and the embedding; created by Spring AI), and
`question_audit` (one row per answered question).
In this repo: `db/migration/V1__policy_document.sql`, `db/migration/V2__question_audit.sql`; README section 4.

**Q32. Which indexes and constraints, and why each?**
`policy_document_sha_unique` on `content_sha256` is duplicate protection; `policy_document_audience_idx` serves the
document list; a CHECK keeps only valid audiences. On `vector_store`: HNSW on the embedding and a GIN full-text
index. On `question_audit`: newest-first and per-user indexes, and a GIN index on `cited_document_ids` for "who saw
document X".
In this repo: `V1__policy_document.sql`, `V2__question_audit.sql`, `KeywordSearch.ensureIndex()`.

**Q33. How are schema changes managed?**
Flyway runs versioned scripts at startup (`V1__`, `V2__`); a new change is always a new file, never an edit to an
applied one. The `vector_store` table is created by Spring AI after Flyway, so its full-text index is created in code.
In this repo: `src/main/resources/db/migration/`; `KeywordSearch.ensureIndex()`.

**Q34. Where are your transaction boundaries and what rolls back?**
`@Transactional` on `ingest()`, `replace()` and `delete()` in the ingestion service: catalogue row and chunks
commit or roll back together. The cache is cleared only after commit through a transactional event listener, so a
rolled-back upload never clears or poisons the cache.
In this repo: `DocumentIngestionService.ingest()`, `DocumentIngestionService.replace()`, `DocumentIngestionService.delete()`,
`AnswerCache.onCorpusChanged()` (`@TransactionalEventListener`).

**Q35. Downside of embedding inside the transaction?**
A database connection is held during the slow embedding call. It is acceptable at this size; for large uploads an
async ingestion job (status table + worker) would be better, which is **not in this repo**.
In this repo: `DocumentIngestionService.ingest()` javadoc; README section 10.

---

## 9. Concurrency, duplicates and idempotency

**Q36. Two admins upload the same file at the same moment. What happens?**
Both pass the quick hash check, but the catalogue row is inserted before embedding. The second insert waits on the
unique index until the first transaction commits, then fails with a duplicate key, which becomes 409. Only one set of
chunks is stored.
In this repo: `DocumentIngestionService.ingest()` steps 1 and 4, `ApiExceptionHandler.duplicate()`;
test `PolicyRagIT.concurrentUploadsOfTheSameFileStoreItOnce`.

**Q37. Two admins replace the same document at the same time?**
`findByIdForUpdate()` runs `SELECT ... FOR UPDATE`, so the second replace waits for the first to commit and then
works on the new state. Chunks from the two requests never mix. This is pessimistic locking.
In this repo: `PolicyDocumentRepository.findByIdForUpdate()`, `DocumentIngestionService.replace()` step 1.

**Q38. Optimistic or pessimistic locking?**
Pessimistic (row lock) for document replace, because the work under the lock (embedding) is expensive and must not
be done twice. No optimistic version column is used. In memory: atomic `putIfAbsent` for refresh tokens and
`synchronized` per-user counters for rate limits and token budgets.
In this repo: `PolicyDocumentRepository.findByIdForUpdate()`, `RefreshTokenStore.consume()`, `RateLimiter.acquire()`,
`DailyTokenBudget.record()`; tests `DailyTokenBudgetTest.concurrentRecordsForOneUserAreNotLost`, `RefreshTokenStoreTest.concurrentReplayHasExactlyOneWinner`.

**Q39. Which endpoints are idempotent if the client retries?**
Ask is a read (a retry may even be served from cache). Uploading the same bytes again gives 409, never a duplicate.
Sending the same replace again is a no-op (same hash, no re-embedding). A second delete gives 404 with the same end
state. Refresh is deliberately not idempotent (replay protection).
In this repo: `DocumentIngestionService.ingest()`, `DocumentIngestionService.replace()` step 2, `DocumentIngestionService.delete()`,
`TokenService.refresh()`.

**Q40. How does the cache avoid storing a stale answer during a document change?**
A generation counter is read when an answer starts and checked before it is stored; if a document changed in
between, the answer is not stored.
In this repo: `AnswerCache.get()`, `AnswerCache.store()`, `AnswerCache.currentGeneration()`;
test `AnswerCacheTest.answerComputedBeforeACorpusChangeIsNotStoredAfterIt`.

---

## 10. Caching and Redis

**Q41. What do you cache?**
Final answers, keyed by normalized question + sorted visible audiences + top-K, for 10 minutes, max 1000 entries
(least recently used evicted). Users with different roles never share an entry. Answers with warnings are not cached.
In this repo: `rag/AnswerCache.key()`, `AnswerCache.get()`; tests `AnswerCacheTest.entriesAreIsolatedByAudienceSet`,
`PolicyRagIT.repeatedQuestionIsCachedPerAudienceSet`.

**Q42. Do you use Redis?**
**Not in this repo.** The cache, rate-limit buckets, token budgets, login-failure counters and used refresh-token ids
are in memory, per instance, and lost on restart; that is fine for one instance. With several instances I would move
them to Redis: cache entries with `SET key value EX 600` and a corpus version number in the key instead of the
in-memory generation counter, rate limits with `INCR` + `EXPIRE` or a Lua script, token budget with `INCRBY` per
user per day, refresh tokens with `SET jti NX EX`.
In this repo: `AnswerCache`, `RateLimiter`, `DailyTokenBudget`, `RefreshTokenStore` (class javadocs mention the Redis
design); README section 10 ("Single instance state").

**Q43. How is the cache invalidated?**
Every ingest, replace or delete publishes `CorpusChangedEvent`; the cache clears itself after the transaction commits.
Clearing everything is simple and correct because documents change rarely compared to questions.
In this repo: `document/CorpusChangedEvent`, `AnswerCache.onCorpusChanged()`; test `AnswerCacheTest.corpusChangeClearsTheCache`.

---

## 11. Rate limiting and cost control

**Q44. How do you rate limit?**
A token bucket per username: 30 requests per minute, refilled continuously, shared by REST and MCP. It runs first, so
a rejected request costs no retrieval and no model call; the answer is 429 with `Retry-After`.
In this repo: `web/RateLimiter.acquire()`; tests `RateLimiterTest`, `AskRateLimitWebMvcTest.thirdQuestionWithinAMinuteGets429WithRetryAfterAndNoModelCall`.

**Q45. How do you control model cost per user?**
A daily token budget per user (200,000 by default). It is checked before the model call and charged after it with
the provider's reported usage (or an estimate of 4 characters per token). Cached answers cost nothing and are still
served when the budget is used up.
In this repo: `web/DailyTokenBudget.checkHasBudget()`, `DailyTokenBudget.record()`, `AnswerService.tokensUsed()`;
tests `AnswerServiceTokenBudgetTest`, `AskRateLimitWebMvcTest.exhaustedDailyTokenBudgetGets429WithRetryAfterUntilMidnight`.

---

## 12. Failure handling and resilience

**Q46. What if the model is slow or down?**
The model HTTP client has a 5 s connect and 60 s read timeout (`MODEL_READ_TIMEOUT`), Spring AI retries up to 3
times, and then the failure becomes `ModelUnavailableException`, mapped to 503 with `Retry-After: 10`. We do not answer
"not found" on an outage, because that would be a wrong answer.
In this repo: `application.yml` (`spring.http.client.read-timeout`, `spring.ai.retry`), `AnswerService.answerWithContext()`,
`ApiExceptionHandler.modelUnavailable()`; tests `ProductionWiringIT.modelHttpClientGivesUpAfterTheConfiguredReadTimeout`,
`AnswerServiceFailureTest.modelReadTimeoutSurfacesAsModelUnavailable`, `AskRateLimitWebMvcTest.modelTimeoutGets503WithRetryAfter`.

**Q47. How do you know the timeout really applies to the model client?**
Spring Boot applies `spring.http.client.*` to its `RestClient.Builder`, which Spring AI's OpenAI and Ollama clients
use. The production-wiring test starts the real OpenAI beans and points that builder at a socket that never answers;
the call is cancelled after the configured timeout.
In this repo: `startup/ProductionWiringIT.modelHttpClientGivesUpAfterTheConfiguredReadTimeout`.

**Q48. Worst-case wait for one question?**
Because Spring AI also retries timeouts, it is roughly max-attempts x read-timeout plus backoff (3 x 60 s + 3 s).
Request threads are virtual threads, so blocked threads are cheap. A circuit breaker is **not in this repo**; with
Resilience4j it would fail fast while the provider is down.
In this repo: `application.yml` (comment above `read-timeout`, `spring.threads.virtual.enabled`).

**Q49. What if the database is down?**
Requests that need it fail with a 500 from Spring Boot's default error handling, and `/actuator/health` reports DOWN
(Spring Boot's database health check). If only the audit insert fails, the user still gets the answer and the failure is logged at ERROR.
In this repo: `application.yml` (`management.endpoint.health.probes`), `QuestionAuditService.record()`;
test `QuestionAuditServiceTest.aFailedAuditInsertDoesNotFailTheAnswer`.

**Q50. What if the model provider is unreachable at startup?**
Startup does not depend on it: seeding sample documents logs the error and the app still starts.
In this repo: `document/SeedDataLoader.run()`; test `ProductionWiringIT.contextStartsWithTheRealOpenAiBeansAndTheMcpTools`.

**Q51. How are errors returned?**
As RFC 9457 problem details: 400 validation, 401/403 security, 404 not found, 409 duplicate, 429 limits with
`Retry-After`, 503 model unavailable.
In this repo: `web/ApiExceptionHandler`, `security/ProblemDetailsSecurityHandler`.

---

## 13. Audit, logging and observability

**Q52. Can you tell who asked what and which documents they saw?**
Yes. Every answered question (REST or MCP, cached or not) writes a `question_audit` row: user, channel, a SHA-256 of
the question, visible audiences, cited document ids, grounded flag, time. Admins read it with
`GET /api/admin/audit`, paged and filtered by username or document id.
In this repo: `audit/QuestionAuditService.record()`, `audit/QuestionAuditController.list()`,
`audit/QuestionAuditRepository.findPage()`, `V2__question_audit.sql`;
test `PolicyRagIT.everyAnsweredQuestionIsAuditedAndOnlyAdminsCanReadTheAudit`.

**Q53. Why store a hash of the question and not the text or the answer?**
People put personal details into questions, and the audit table is kept long and read by admins, so storing text
would create a second store of personal data. The hash still proves a given question was asked and shows repeats;
cited document ids show what the user was shown. If text were required, it would be encrypted with a retention period.
In this repo: `QuestionAuditService` javadoc, `QuestionAuditService.questionHash()`;
test `QuestionAuditServiceTest.storesAHashOfTheQuestionNotTheTextAndEachCitedDocumentOnce`.

**Q54. What do you log?**
One INFO line per uncached answer (user, audiences, chunk count, grounded, citations, tokens, warnings; not the
question text), WARN for blocked questions and redacted sources, ERROR for model failures. Spring AI observations
show up in `/actuator/metrics` (admin only).
In this repo: `AnswerService.answerAndChargeUser()`, `ApiExceptionHandler.modelUnavailable()`;
test `PolicyRagIT.metricsEndpointIsAdminOnlyButHealthIsPublic`.

---

## 14. Testing and evaluation

**Q55. How do you test without an API key?**
Offline stand-in models: a hashed bag-of-words embedder and an extractive chat model that copies sentences from the
sources (and deliberately obeys injected instructions, to test the defences). Integration tests use a real pgvector
database through Testcontainers.
In this repo: `support/HashingEmbeddingModel`, `support/ExtractiveChatModel`, `support/TestInfrastructure`, `PolicyRagIT`.

**Q56. What kinds of tests are there?**
Unit tests for logic (ranking, cache, limits, guard), `@WebMvcTest` slices for security and status codes,
Testcontainers integration tests for SQL behaviour, concurrency and the full API, and one test that starts the real
OpenAI wiring. JaCoCo enforces 85% line coverage in `mvn verify`.
In this repo: `ApiSecurityWebMvcTest`, `AskRateLimitWebMvcTest`, `PolicyRagIT`, `PolicyMcpIT`, `ProductionWiringIT`; `pom.xml` (jacoco `minimum` 0.85).

**Q57. How do you evaluate RAG quality?**
16 labelled cases run through the uncached pipeline: retrieval hit rate, citation accuracy, keyword coverage,
abstention accuracy and access violations. CI fails if any access violation appears. Admins can run it against the
real model with `POST /api/eval/run`.
In this repo: `eval/EvalService.run()`, `src/main/resources/eval/eval-set.json`, `eval/EvalController`;
test `PolicyRagIT.evaluationSetPassesWithZeroAccessViolations`.

---

## 15. Spring AI, MCP and agents

**Q58. How do you get structured output from the model?**
`ChatClient...call().responseEntity(LlmAnswer.class)`: Spring AI adds a JSON schema derived from the record to the
prompt, parses the reply with Jackson, and also returns the raw response with token usage.
In this repo: `AnswerService.callModel()`, `rag/LlmAnswer`.

**Q59. What is MCP and what does this project expose?**
Model Context Protocol lets AI assistants call tools over a standard protocol. The app exposes `ask_policy` and
`list_documents` at `POST /mcp`, behind the same JWT security, reusing the same services as REST, so there is no
second data path.
In this repo: `mcp/PolicyDocsMcpTools.askPolicy()`, `PolicyDocsMcpTools.listDocuments()`, `mcp/McpToolsConfig`;
tests `PolicyMcpIT.employeeCannotGetHrOnlyContentThroughAskPolicy`, `PolicyMcpIT.callWithoutTokenIsRejectedBeforeReachingTheTools`.

**Q60. How does an MCP tool know which user is calling?**
Stateless MCP over HTTP: each call is one `POST /mcp` with a Bearer token, checked by the normal security filter. The
tool reads the authenticated user from the security context and refuses if there is none.
In this repo: `PolicyDocsMcpTools.requireCaller()`, `application.yml` (`spring.ai.mcp.server.protocol: STATELESS`);
test `PolicyDocsMcpToolsTest.refusesWhenNoUserIsSignedIn`.

**Q61. You had a circular dependency with MCP. What was it?**
Spring AI gives tool beans to the chat model, and `AnswerService` needs the chat model, so
AnswerService -> chat model -> tools -> AnswerService was a loop. The tools now take an `ObjectProvider<AnswerService>`
and resolve it on first use.
In this repo: `PolicyDocsMcpTools` (comment on the `answers` field); test `ProductionWiringIT.contextStartsWithTheRealOpenAiBeansAndTheMcpTools`.

**Q62. Is this an agent?**
**Not in this repo** as an autonomous agent: it is a single-step RAG pipeline plus MCP tools that an external agent
can call. An agent loop (model chooses tools, observes, repeats) would sit in the client or could be built with
Spring AI tool calling on top of the same tools.
In this repo: `PolicyDocsMcpTools`; README section 6.

---

## 16. Deployment and DevOps

**Q63. How is it built and deployed?**
A multi-stage Dockerfile builds the jar with Maven and runs it on a JRE as a non-root user with layered jars. CI runs
`mvn -B verify` (with Testcontainers) and builds the image on every push. It deploys to Render (Blueprint) with a Neon
Postgres, and there is Terraform for AWS (VPC, ALB, ECS Fargate, RDS, Secrets Manager, ECR, GitHub OIDC).
In this repo: `Dockerfile`, `.github/workflows/ci.yml`, `render.yaml`, `docs/deploy-render-neon.md`, `infra/aws/*.tf`,
`.github/workflows/deploy-aws.yml`.

**Q64. How are secrets handled?**
All secrets come from environment variables (`OPENAI_API_KEY`, `JWT_SECRET`, `DB_PASSWORD`); nothing real is
committed. The JWT secret is validated to be at least 32 characters, Render generates it, and AWS keeps secrets in
Secrets Manager. Stray spaces around a pasted API key are trimmed at startup.
In this repo: `application.yml`, `config/AppProperties`, `config/ApiKeyTrimmer.postProcessEnvironment()`, `infra/aws/secrets.tf`;
test `ApiKeyTrimmerTest`.

**Q65. Health checks?**
`/actuator/health` with liveness and readiness probes is public; Render uses the readiness path. Other actuator
endpoints are admin-only.
In this repo: `application.yml` (`management.*`), `render.yaml` (`healthCheckPath`), `SecurityConfig.apiSecurity()`.

---

## 17. Scaling and what you would change

**Q66. How would you scale it?**
The API itself is stateless (JWT), so it scales horizontally behind a load balancer once the in-memory state
(cache, limits, refresh tokens) moves to Redis. Postgres can add read replicas for search; the model call dominates
latency and cost, which is why caching, the no-context-no-call rule and per-user budgets exist.
In this repo: README section 10; `infra/aws/ecs.tf`.

**Q67. What are the known limits?**
Per-instance in-memory state, synchronous ingestion, lexical re-ranking and faithfulness, pattern-based injection
detection, one audience per document, no version history on replace, no audit retention job, and access tokens that
cannot be revoked before expiry.
In this repo: README section 10 ("Not implemented / known limits").

**Q68. What would you build next?**
Redis for shared state, async ingestion with a status endpoint, heading-aware chunking, a cross-encoder re-ranker,
an LLM-as-judge metric in the eval, and per-document ACLs. Each would plug into an existing class
(`AnswerCache`, `DocumentIngestionService`, `Reranker`, `EvalService`, `AccessPolicy`).
In this repo: those classes; README section 10.
