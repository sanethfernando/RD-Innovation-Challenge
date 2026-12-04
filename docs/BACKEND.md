# Backend Document: Spring Boot + Java + MySQL

Replaces the FastAPI/SQLite choices in `EXECUTION_PLAN.md`. The feature logic, prompts and scoring rules there still apply.
This file is the **API contract** for `rd-web`. All JSON is **camelCase**.

## 1. Stack

| Part | Choice |
|---|---|
| Language / runtime | Java 21 |
| Framework | Spring Boot 4.2 (Spring MVC), Maven wrapper (`mvnw`) |
| Database | Local MySQL 8.0 (`MySQL80` service) |
| Persistence | Spring Data JPA (Hibernate), JSON columns |
| Validation | Jakarta Bean Validation |
| LLM client | Spring `RestClient` to Ollama `/api/chat` |
| JSON | Jackson 3 (Boot 4 default, package `tools.jackson.*`) |
| File parsing | Apache PDFBox 3 (PDF), Apache POI `poi-ooxml` (DOCX) |
| Tests | JUnit 5, `MockRestServiceServer`, Postman CLI |

No Spring Security (no login is required), no Lombok needed (use records), no Spring AI (one HTTP call does the job).

## 2. Setup

Generate the project at https://start.spring.io: Maven, Java 21, Boot 4.2.0, group `com.codenova`, artifact `backend`,
dependencies **Spring Web, Spring Data JPA, Validation, MySQL Driver**. Unzip into `backend/`, then add to `pom.xml`
(use the latest 3.x PDFBox and 5.x POI):

```xml
<dependency><groupId>org.apache.pdfbox</groupId><artifactId>pdfbox</artifactId><version>3.0.5</version></dependency>
<dependency><groupId>org.apache.poi</groupId><artifactId>poi-ooxml</artifactId><version>5.4.1</version></dependency>
```

Database (run in MySQL Workbench or the MySQL command-line client as root):

```sql
CREATE DATABASE recruitment CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'recruit_app'@'localhost' IDENTIFIED BY '<choose-a-password>';
GRANT ALL PRIVILEGES ON recruitment.* TO 'recruit_app'@'localhost';
```

`src/main/resources/application.yml` (committed; holds **no secrets**):

```yaml
server:
  port: 8080
spring:
  config:
    import: optional:file:.env[.properties]
  datasource:
    url: jdbc:mysql://localhost:3306/recruitment
    username: ${DB_USER:recruit_app}
    password: ${DB_PASSWORD}
  jpa:
    hibernate:
      ddl-auto: update        # hackathon only; no migrations
    open-in-view: false
  servlet:
    multipart:
      max-file-size: 5MB
      max-request-size: 6MB
llm:
  chat-url: ${LLM_CHAT_URL}
  model: gemma4:26b
  api-key: ${LLM_API_KEY:}
  timeout-seconds: 120
  max-retries: 3
  max-concurrency: 2
  num-ctx: 16384
```

`backend/.env` (git-ignored; commit a `.env.example` with empty values):

```properties
DB_USER=recruit_app
DB_PASSWORD=
LLM_CHAT_URL=
LLM_API_KEY=
```

Add `.env` and `target/` to `.gitignore`. Run from `backend/`: `.\mvnw.cmd spring-boot:run`

## 3. Package structure

```
com.codenova.backend
├── controller/   HealthController, DocumentController, ApplicantController, RecruiterController
├── dto/          request/response records
├── entity/       Document, Analysis, Roadmap, Evaluation, EvaluationCandidate, LlmCache
├── repository/   one JpaRepository per entity
├── service/      DocumentService, ParsingService, ExtractionService, GapAnalysisService,
│                 RoadmapService, EvaluationService, ScoringService, GraphService
├── llm/          LlmClient, LlmService, PromptRegistry, CircuitBreaker, LlmException
├── fallback/     FallbackExtractor, FallbackGap, FallbackRoadmap, SkillDictionary
├── error/        ApiException, GlobalExceptionHandler
└── config/       LlmProperties, RestClientConfig
src/main/resources/prompts/   <task>.txt (system prompt) and <task>.schema.json
```

## 4. Database

| Table | Columns |
|---|---|
| `documents` | id PK, kind (`CV`/`JD`), filename, text LONGTEXT, text_hash CHAR(64), char_count, extracted_json JSON, extraction_source, created_at; **unique (kind, text_hash)** |
| `analyses` | id PK, cv_document_id FK, jd_document_id FK, match_score, result_json JSON, source, created_at |
| `roadmaps` | id PK, analysis_id FK, timeframe_weeks, timeframe_label, hours_per_week, result_json JSON, source, created_at |
| `evaluations` | id PK, jd_document_id FK, result_json JSON, graph_json JSON, source, created_at |
| `evaluation_candidates` | id PK, evaluation_id FK, cv_document_id FK, display_name, deterministic_score, llm_score, final_score, rank_position, breakdown_json JSON |
| `llm_cache` | cache_key CHAR(64) PK, task, response_json JSON, created_at |

IDs are strings with a prefix (`doc_`, `ana_`, `rdm_`, `eva_`, `evc_`) plus 10 random hex characters.
`rank` is reserved in MySQL 8, so the column is `rank_position`.

```java
@Entity @Table(name = "documents",
    uniqueConstraints = @UniqueConstraint(columnNames = {"kind", "textHash"}))
public class Document {
    @Id private String id;
    @Enumerated(EnumType.STRING) private DocumentKind kind;
    private String filename;
    @Column(columnDefinition = "LONGTEXT") private String text;
    @Column(length = 64) private String textHash;
    private int charCount;
    @JdbcTypeCode(SqlTypes.JSON) private Map<String, Object> extractedJson;
    private String extractionSource;
    private Instant createdAt = Instant.now();
    // getters and setters
}
```

## 5. API collection

Base URL `http://localhost:8080`. Import `docs/postman/recruitment.postman_collection.json` into Postman.

| # | Method | Path | Purpose | Success | LLM | Screen |
|---|---|---|---|---|---|---|
| 1 | GET | `/api/health` | App and DB alive | 200 | No | - |
| 2 | GET | `/api/health/llm` | LLM status (cache 30 s) | 200 | Yes | Header |
| 3 | POST | `/api/documents` | Upload CV/JD | 201 | No | 2, 5 |
| 4 | GET | `/api/documents/{id}` | Document and profile | 200 | No | 2, 5 |
| 5 | POST | `/api/documents/{id}/extract` | Extract skills (`?force=true` re-runs) | 200 | Yes | 2, 5 (Retry) |
| 6 | DELETE | `/api/documents/{id}` | Delete unused document | 204 | No | 5 (Remove) |
| 7 | POST | `/api/applicant/analyses` | Gap analysis | 201 | Yes | 3 |
| 8 | GET | `/api/applicant/analyses/{id}` | Fetch analysis | 200 | No | 3 |
| 9 | POST | `/api/applicant/analyses/{id}/roadmaps` | Create roadmap | 201 | Yes | 4 |
| 10 | GET | `/api/applicant/analyses/{id}/roadmaps` | List roadmaps | 200 | No | 4 |
| 11 | POST | `/api/recruiter/evaluations` | Rank, compare, recommend | 201 | Yes | 6, 7 |
| 12 | GET | `/api/recruiter/evaluations/{id}` | Fetch evaluation | 200 | No | 6, 7 |
| 13 | POST | `/api/recruiter/evaluations/{id}/graph` | Build skill graph | 201 | Yes | 8 |
| 14 | GET | `/api/recruiter/evaluations/{id}/graph` | Fetch skill graph | 200 | No | 8 |

Side-by-side compare, candidate highlight and node details need **no extra API**; the frontend derives them from 11 and 13.

### Shared shapes

Every AI-backed response carries `meta`:

```json
{ "source": "llm", "attempts": 1, "durationMs": 8200, "warnings": [] }
```
`source` is `llm`, `cache` or `fallback`. `fallback` drives the yellow banner.

Every error:

```json
{ "error": { "code": "EMPTY_TEXT", "message": "No readable text. Is this a scanned PDF?", "details": {} } }
```

| Status | Code | When |
|---|---|---|
| 400 | `VALIDATION_ERROR` | Bad body or parameter, wrong document kind |
| 404 | `NOT_FOUND` | Unknown id |
| 409 | `DOCUMENT_IN_USE` | Delete of a document used by an analysis or evaluation |
| 413 | `FILE_TOO_LARGE` | Over 5 MB |
| 415 | `INVALID_FILE` | Not PDF/DOCX/TXT, or magic bytes do not match |
| 422 | `EMPTY_TEXT` / `PARSE_FAILED` | Under 200 characters (CV) or 100 (JD), or corrupt file |
| 500 | `INTERNAL` | Anything unhandled |

An LLM failure is **not** an error status: return the fallback result with `meta.source = "fallback"`.

### 5.1 Health

`GET /api/health` → `{ "status": "ok", "database": "ok" }`

`GET /api/health/llm` → `{ "status": "ok", "model": "gemma4:26b", "latencyMs": 2300 }`
(`status`: `ok`, `unavailable`, `misconfigured`)

### 5.2 Documents

`POST /api/documents` (`multipart/form-data`): `kind` = `CV` or `JD`; then **either** `file` **or** `text` (JD only, 100–20 000 characters).

```json
{ "id": "doc_7f3a9c21d0", "kind": "CV", "filename": "cv_sample.pdf", "charCount": 5821,
  "preview": "Software Engineer with 4 years...", "deduplicated": false, "warnings": [] }
```

`GET /api/documents/{id}` → the fields above (without `deduplicated`) plus `"profile": null | {...}`.

`POST /api/documents/{id}/extract`

```json
{ "documentId": "doc_7f3a9c21d0", "kind": "CV",
  "profile": { "name": "Candidate A", "headline": "Software Engineer", "totalYearsExperience": 4,
    "skills": [ { "name": "Python", "category": "language", "years": 4, "evidence": "Django REST APIs" } ],
    "experience": [], "education": [], "certifications": [], "summary": "..." },
  "meta": { "source": "llm", "attempts": 1, "durationMs": 8200, "warnings": [] } }
```

For a JD the profile is
`{ title, seniority, domain, minYearsExperience, skills:[{name, category, importance:"required"|"preferred"}], responsibilities, educationRequirements, certifications }`.

### 5.3 Applicant

`POST /api/applicant/analyses`

```json
{ "cvDocumentId": "doc_cv", "jdDocumentId": "doc_jd", "force": false }
```
`force: true` skips the cache ("Retry with AI"). Response (also returned by `GET /{id}`):

```json
{ "analysisId": "ana_21c9", "jdTitle": "Senior Backend Engineer", "matchScore": 64, "summary": "...",
  "have": [ { "requirement": "Python", "type": "skill", "evidence": "4 years of Django APIs", "strength": "strong" } ],
  "missing": [ { "requirement": "AWS", "type": "skill", "importance": "required", "priority": "high", "gapDetail": "..." } ],
  "experienceGap": { "requiredYears": 5, "candidateYears": 4 },
  "meta": { "source": "llm", "attempts": 1, "durationMs": 21000, "warnings": [] } }
```
`type`: skill, experience, education, certification. `strength`: strong, partial. `priority`: high, medium, low.

`POST /api/applicant/analyses/{id}/roadmaps`

```json
{ "timeframeValue": 3, "timeframeUnit": "months", "hoursPerWeek": 10 }
```
`timeframeUnit`: `weeks` or `months` (1 month = 4 weeks); result must be 1–52 weeks; `hoursPerWeek` 1–60.

```json
{ "roadmapId": "rdm_90a1", "analysisId": "ana_21c9", "timeframeWeeks": 12, "timeframeLabel": "3 months", "hoursPerWeek": 10,
  "phases": [ { "slot": 1, "startWeek": 1, "endWeek": 2, "title": "Cloud foundations on AWS",
      "focusSkills": ["AWS"], "objectives": ["..."], "activities": ["..."],
      "resources": [ { "name": "AWS Skill Builder", "type": "course" } ], "milestone": "..." } ],
  "finalOutcome": "...",
  "meta": { "source": "llm", "attempts": 1, "durationMs": 30000, "warnings": [] } }
```

`GET /api/applicant/analyses/{id}/roadmaps` → array of the object above, newest first.

### 5.4 Recruiter

`POST /api/recruiter/evaluations`

```json
{ "jdDocumentId": "doc_jd", "cvDocumentIds": ["doc_a", "doc_b", "doc_c"] }
```
2–10 unique CVs. Response (also returned by `GET /{id}`):

```json
{ "evaluationId": "eva_55", "jdDocumentId": "doc_jd", "jdTitle": "Senior Backend Engineer",
  "ranking": [ { "rank": 1, "candidateId": "doc_a", "name": "Candidate A", "finalScore": 82,
      "deterministicScore": 80.5, "llmScore": 85, "requiredMatched": 7, "requiredTotal": 8, "years": 6,
      "matchedRequired": ["Python"], "missingRequired": ["AWS"],
      "strengths": ["..."], "weaknesses": ["..."], "summary": "..." } ],
  "matrix": [ { "requirement": "Python", "importance": "required", "teamGap": false,
      "has": { "doc_a": true, "doc_b": true, "doc_c": true } } ],
  "recommendation": { "candidateId": "doc_a", "name": "Candidate A", "finalScore": 82, "reasoning": "...",
      "runnerUpId": "doc_b", "whyNotRunnerUp": ["..."], "risks": ["..."] },
  "meta": { "source": "llm", "attempts": 1, "durationMs": 45000, "warnings": [] } }
```
`llmScore` is null when the model failed for that candidate. `whyNotRunnerUp` is built in code from the
missing-skill and experience differences; `risks` are the top candidate's weaknesses.

`POST` and `GET /api/recruiter/evaluations/{id}/graph`

```json
{ "nodes": [ { "id": "skill:aws", "type": "skill", "label": "AWS", "importance": "required",
      "status": "gap", "heldBy": [], "domain": "Cloud & DevOps" } ],
  "links": [ { "source": "job", "target": "skill:aws", "type": "requires" } ],
  "stats": { "skills": 7, "required": 5, "gaps": 1, "domains": 3, "relations": 2 },
  "meta": { "source": "llm", "attempts": 1, "durationMs": 15000, "warnings": [] } }
```
Node `type`: job, candidate, skill, domain. Skill `status`: covered, gap, extra; `importance`: required, preferred, null.
Link `type`: requires, has, in_domain, related_to, prerequisite_of, alternative_to, part_of.

### 5.5 Accounts (optional)

Guests can call every endpoint above. With `Authorization: Bearer <token>`, endpoints 7 and 11 also add the result
to the user's history.

```json
POST /api/auth/register      { "name": "Ada", "email": "ada@example.com", "password": "at-least-8", "role": "RECRUITER" }   → 201
POST /api/auth/login         { "email": "ada@example.com", "password": "at-least-8" }                → 200
                             { "token": "…", "user": { "id": "usr_…", "email": "ada@example.com", "name": "Ada", "role": "RECRUITER" } }
POST /api/auth/logout        (Bearer)                                                               → 204
GET  /api/auth/me            (Bearer) → { "id", "email", "name", "role" }; 401 UNAUTHORIZED without a valid token
POST /api/auth/forgot-password { "email" } → 200 { "message", "resetToken": "…" | null }
POST /api/auth/reset-password  { "token", "password" } → 204; 400 if the token is unknown, used or expired
GET  /api/me/history         (Bearer) → [ { "kind": "analysis"|"evaluation", "id", "title", "detail", "score", "createdAt" } ]
```
Roles: `role` is `APPLICANT` (default) or `RECRUITER`. A logged-in user calling the other role's endpoints
(`/api/applicant/**`, `/api/recruiter/**`) gets 403 `FORBIDDEN`. Guests are not restricted.

Errors: 401 `UNAUTHORIZED` (wrong email or password, missing or expired token), 409 `EMAIL_TAKEN`.
`resetToken` is returned only when `AUTH_EXPOSE_RESET_TOKEN` is on (local demo without email) and the email exists.

## 6. LLM integration

Endpoint facts (probed 2026-12-04): Ollama native, no auth, `format` accepts a JSON schema, `think:false` works.
Only `gemma4:26b` may be used.

```java
@Component
public class LlmClient {
    private final RestClient http;
    private final LlmProperties props;

    public LlmClient(LlmProperties props) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofSeconds(props.timeoutSeconds()));
        this.http = RestClient.builder().requestFactory(factory).build();
        this.props = props;
    }

    public String chat(List<Map<String, String>> messages, Object schema, double temperature) {
        var body = Map.of(
            "model", props.model(), "messages", messages, "stream", false, "think", false,
            "format", schema,
            "options", Map.of("temperature", temperature, "num_ctx", props.numCtx()));
        var res = http.post().uri(props.chatUrl())
            .contentType(MediaType.APPLICATION_JSON)
            .headers(h -> { if (!props.apiKey().isBlank()) h.setBearerAuth(props.apiKey()); })
            .body(body).retrieve().body(ChatResponse.class);
        if (res == null || res.message() == null || res.message().content() == null
                || res.message().content().isBlank() || "length".equals(res.doneReason()))
            throw new LlmException("empty or truncated response", true);
        return res.message().content();
    }

    record ChatResponse(Message message, @JsonProperty("done_reason") String doneReason) {}
    record Message(String content) {}
}
```
Bind `LlmProperties` as a record with `@ConfigurationProperties("llm")` and add `@ConfigurationPropertiesScan` to the application class.

`LlmService.callJson(task, system, user, Class<T>)`, in this order:

1. Key = SHA-256 of model + prompt version + system + user. Return the `llm_cache` hit unless `force`.
2. If the circuit breaker is open (3 consecutive failures, 60 s cooldown), throw so the caller uses the fallback.
3. Acquire a `Semaphore(2)` permit; call the client.
4. Strip code fences, take the text from the first `{` to the last `}`, deserialize into the record, run the Bean Validator.
5. Invalid output: append the bad reply plus "fix this error: ..." and retry.
6. Timeout, connection error, 429 or 5xx: retry after 1 s, 2 s, 4 s. Other 4xx: stop at once.
7. After 3 attempts throw `LlmException`; the domain service catches it and returns the rule-based result.

Deserialize leniently (ignore unknown fields, map unknown enum values to a default). Do **not** hold a
`@Transactional` open across an LLM call.

Prompts P1–P6, gap reconciliation, scoring formula, roadmap time slots and fallbacks are in
`EXECUTION_PLAN.md` §3, §4.5. Rename their JSON keys to camelCase in the schema files.

## 7. Errors, files, security

- `@RestControllerAdvice` maps `ApiException`, `MethodArgumentNotValidException`,
  `MaxUploadSizeExceededException` and a catch-all to the error shape. Also handle missing parameters and
  unreadable JSON as 400, so the catch-all does not turn them into 500.
- Check magic bytes (`%PDF`, `PK\x03\x04`); parse in memory; store text only, never the file.
- PDF: `Loader.loadPDF(bytes)` + `PDFTextStripper`. DOCX: `XWPFDocument`, read paragraphs **and** tables.
- Never log CV text or LLM payloads.
- No CORS setup needed: the Angular dev server proxies `/api`.

## 8. Build order and tests

1. Project, DB connection, health, error handler.
2. Documents API (upload, get, delete).
3. LLM client and service with retry tests.
4. Extract, analysis, roadmap.
5. Evaluation, graph.

To unblock the frontend, push stub controllers returning the sample JSON above during step 1.

Test: fenced JSON, wrong schema, timeout, 500, endpoint down, scoring order, roadmap slot counts.
Smoke test from the repo root with the app running:

```bash
postman collection run docs/postman/recruitment.postman_collection.json --working-dir docs
```
