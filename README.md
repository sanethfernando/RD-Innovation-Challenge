# RD Innovation Challenge — AI Recruitment Backend

> **Frontend:** the web app lives in its own repository, [rd-web](https://github.com/sanethfernando/rd-web).
> This repository holds the Spring Boot backend, the API contract ([docs/BACKEND.md](docs/BACKEND.md)) and the plan
> ([docs/EXECUTION_PLAN.md](docs/EXECUTION_PLAN.md)).

A REST API that compares CVs with job descriptions using the `gemma4:26b` model, and keeps working when the model
does not. It serves two dashboards:

- **Applicants** upload a CV and a job description, see which requirements they meet and which they miss, and get
  a week-by-week learning roadmap for a timeframe they choose.
- **Recruiters** upload one job description and 2–10 CVs, get a ranking with a skill matrix and a recommendation,
  and explore a skill knowledge graph of the candidates.

## Features

| Feature | Endpoint(s) | AI step |
|---|---|---|
| Upload a CV or JD (PDF, DOCX, TXT or pasted JD text), deduplicated by content | `POST /api/documents` | — |
| Extract a structured profile: skills, experience, education | `POST /api/documents/{id}/extract` | P1 / P2 |
| Gap analysis: what the applicant has and misses, with a match score | `POST /api/applicant/analyses` | P3 |
| Time-bound roadmap (1–52 weeks, fixed time slots) | `POST /api/applicant/analyses/{id}/roadmaps` | P4 |
| Rank 2–10 candidates, skill matrix, recommendation and runner-up comparison | `POST /api/recruiter/evaluations` | P5 |
| Skill knowledge graph: job, candidates, skills, domains, skill relations | `POST /api/recruiter/evaluations/{id}/graph` | P6 |
| Health of the app, the database and the model | `GET /api/health`, `GET /api/health/llm` | ping |

Every AI-backed response carries `meta.source` (`llm`, `cache` or `fallback`), so the UI can tell the user when it
is showing rule-based results.

## System architecture

```mermaid
flowchart LR
    subgraph Browser["rd-web (browser)"]
        UI["Applicant and recruiter dashboards"]
    end

    subgraph BE["Spring Boot backend (single process)"]
        RT["Controllers<br/>documents · applicant · recruiter · health"]
        PR["ParsingService<br/>PDFBox · Apache POI · txt"]
        DS["Domain services<br/>extraction · gap analysis · roadmap slots<br/>scoring · evaluation · graph"]
        LS["LlmService<br/>prompt registry · retries · JSON repair<br/>validation · cache · circuit breaker"]
        FB["Rule-based fallbacks<br/>skill dictionary · set matching<br/>template roadmap · dictionary domains"]
        DB[("MySQL 8<br/>recruitment")]
        RT --> PR
        RT --> DS
        DS --> LS
        LS -. "on failure" .-> FB
        DS --> FB
        DS --> DB
        LS --> DB
    end

    UI -- "REST/JSON + multipart (/api)" --> RT
    LS -- "HTTPS, Ollama /api/chat (URL from .env)" --> G[["gemma4:26b"]]
```

The model is asked for judgement only (reading documents, comparing, planning, grouping). Everything that can be
computed is computed in code: parsing, skill matching, scores, ranking, the matrix, roadmap time slots and the graph
structure.

## AI flow

```mermaid
flowchart LR
    P["Parse<br/>PDF/DOCX/TXT → text"] --> E["Extract<br/>P1 CV · P2 JD"]
    E --> A["Analyse<br/>P3 gap · P5 ranking · P6 graph"]
    A --> R["Plan<br/>P4 roadmap"]
```

| Flow | Model calls |
|---|---|
| Upload | 0 |
| Extract | 1 per document, stored with the document; later requests reuse it |
| Gap analysis | P3, plus P1/P2 for any document not yet extracted (at most 3) |
| Roadmap | 1 (P4) |
| Evaluation | 1 P5 call for all candidates together, plus P1/P2 for documents not yet extracted |
| Skill graph | 1 (P6) |

Identical requests are answered from the `llm_cache` table without calling the model.

## LLM integration and resilience

`LlmService.callJson(task, input, type, force)`:

1. Builds the cache key: SHA-256 of model, prompt version, system prompt and input. Unless `force` is set, a cache
   hit returns at once (`meta.source = "cache"`).
2. Fails fast while the **circuit breaker** is open (3 consecutive failures open it for 60 s).
3. Calls Ollama `/api/chat` with the prompt's JSON schema as `format`, at most 2 calls at a time (fair semaphore),
   120 s timeout.
4. Extracts the JSON object (strips think blocks, code fences and prose; tolerates trailing commas and single quotes),
   maps it to a Java record and validates it with Jakarta Bean Validation.
5. On invalid output it **re-prompts with the error** (the repair counts as an attempt). On transport errors it
   **retries** after 1 s and 2 s. Configuration errors (401/403/404) are not retried. One call never runs past
   **4 minutes**: an attempt starts only if it could finish (at its full 120 s timeout) within that budget, so a
   call that timed out once is not retried.
6. On success the result is cached. After 3 failed attempts the caller builds a **rule-based fallback** instead:
   an LLM failure is never an HTTP error.

After every call, domain code checks the output: unknown skills and candidate ids are dropped, forgotten
requirements are added, claims without CV evidence are moved to "missing", roadmap phases are fitted to the time
slots, and graph relations must connect known skills.

| Failure | Detection | Handling | User sees |
|---|---|---|---|
| Endpoint down, refused, DNS | transport exception | retry ×3 with backoff, then the circuit opens for 60 s | Rule-based results, `meta.source = "fallback"` and a warning |
| Timeout (120 s) | read timeout | no retry once the 4-minute budget cannot fit another attempt, then fallback | Same |
| 429 / 5xx | status code | retry with backoff, then fallback | Same |
| 401 / 403 / 404 | status code | no retry (configuration error) | Same; `/api/health/llm` shows `misconfigured` |
| Fences, prose or think blocks around JSON | JSON extractor | stripped locally | Normal result |
| Wrong structure or missing keys | mapping or validation error | repair re-prompt with the error | Normal result or fallback |
| Unknown enum value | record constructors | coerced to a safe default | Normal result |
| Unknown skill or candidate, wrong phase count | domain post-validation | dropped, reconciled or filled from the template | Normal result plus a warning |

## Prompts

System prompts live in [backend/src/main/resources/prompts](backend/src/main/resources/prompts), each with a JSON
schema next to it. All are version `v1`; the version is part of the cache key.

| # | Task | Temperature | Input | Output |
|---|---|---|---|---|
| P1 | `cv_extract` | 0.1 | CV text | name, headline, years, skills with evidence, experience, education, certifications (no contact details) |
| P2 | `jd_extract` | 0.1 | JD text | title, seniority, domain, minimum years, skills with importance, responsibilities, education |
| P3 | `gap_analysis` | 0.1 | JD profile, CV profile, deterministic pre-match | summary, `have`, `missing` |
| P4 | `roadmap` | 0.4 | timeframe, fixed slots, prioritized gaps, existing skills, target role | one phase per slot, final outcome |
| P5 | `candidate_evaluation` | 0.1 | role profile, candidates by id (no names) with deterministic match | fit score, strengths, weaknesses, recommendation |
| P6 | `skill_relations` | 0.1 | job domain, skill labels | domain groups, relations between skills |

## Data model

```mermaid
erDiagram
    documents ||--o{ analyses : "CV and JD"
    analyses ||--o{ roadmaps : has
    documents ||--o{ evaluations : "JD"
    evaluations ||--o{ evaluation_candidates : ranks
    documents ||--o{ evaluation_candidates : "CV"
    documents {
        string id PK
        string kind "CV or JD"
        string filename
        longtext text
        string text_hash "unique with kind"
        json extracted_json
    }
    analyses {
        string id PK
        int match_score
        json result_json
    }
    roadmaps {
        string id PK
        int timeframe_weeks
        json result_json
    }
    evaluations {
        string id PK
        json result_json
        json graph_json
    }
    evaluation_candidates {
        string id PK
        int rank_position
        double final_score
        json breakdown_json
    }
    llm_cache {
        string cache_key PK
        string task
        json response_json
    }
```

Files are parsed in memory and only their text is stored. Tables are created by Hibernate (`ddl-auto: update`).

## API reference

Base URL `http://localhost:8080`. The full contract, with request and response bodies, is in
[docs/BACKEND.md §5](docs/BACKEND.md#5-api-collection).

| # | Method | Path | Success |
|---|---|---|---|
| 1 | GET | `/api/health` | 200 |
| 2 | GET | `/api/health/llm` | 200 |
| 3 | POST | `/api/documents` | 201 |
| 4 | GET | `/api/documents/{id}` | 200 |
| 5 | POST | `/api/documents/{id}/extract` | 200 |
| 6 | DELETE | `/api/documents/{id}` | 204 |
| 7 | POST | `/api/applicant/analyses` | 201 |
| 8 | GET | `/api/applicant/analyses/{id}` | 200 |
| 9 | POST | `/api/applicant/analyses/{id}/roadmaps` | 201 |
| 10 | GET | `/api/applicant/analyses/{id}/roadmaps` | 200 |
| 11 | POST | `/api/recruiter/evaluations` | 201 |
| 12 | GET | `/api/recruiter/evaluations/{id}` | 200 |
| 13 | POST | `/api/recruiter/evaluations/{id}/graph` | 201 |
| 14 | GET | `/api/recruiter/evaluations/{id}/graph` | 200 |
| 15 | POST | `/api/auth/register` | 201 |
| 16 | POST | `/api/auth/login` | 200 |
| 17 | POST | `/api/auth/logout` | 204 |
| 18 | GET | `/api/auth/me` | 200 |
| 19 | POST | `/api/auth/forgot-password` | 200 |
| 20 | POST | `/api/auth/reset-password` | 204 |
| 21 | GET | `/api/me/history` | 200 |

**Accounts are optional.** Endpoints 1–14 work for guests. When a request carries `Authorization: Bearer <token>`
(from register or login), the analysis or evaluation it creates is also added to that user's history (21).

Errors share one shape, `{"error": {"code", "message", "details"}}`, with the codes `VALIDATION_ERROR` (400),
`UNAUTHORIZED` (401), `FORBIDDEN` (403, wrong role for a workspace), `NOT_FOUND` (404), `DOCUMENT_IN_USE` and `EMAIL_TAKEN` (409), `FILE_TOO_LARGE` (413), `INVALID_FILE` (415), `EMPTY_TEXT` and
`PARSE_FAILED` (422) and `INTERNAL` (500).

## Setup

### Prerequisites

- Java 21 or newer (the Maven wrapper downloads Maven)
- MySQL 8 running locally on port 3306
- Network access to an Ollama server that serves `gemma4:26b`

### Database

Run as the MySQL root user, choosing your own password:

```sql
CREATE DATABASE recruitment CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'recruit_app'@'localhost' IDENTIFIED BY '<choose-a-password>';
GRANT ALL PRIVILEGES ON recruitment.* TO 'recruit_app'@'localhost';
```

Any account with full rights on `recruitment` works; set it in `DB_USER` and `DB_PASSWORD`.

### Run the backend

```powershell
cd backend
Copy-Item .env.example .env   # then fill in the values
.\mvnw.cmd spring-boot:run
```

On macOS or Linux: `cp .env.example .env` and `./mvnw spring-boot:run`. The API listens on port 8080; check it with
`GET http://localhost:8080/api/health`.

### Environment variables

Put these in `backend/.env` (git-ignored). Real environment variables override the file.

| Variable | Required | Meaning |
|---|---|---|
| `DB_USER` | no (default `recruit_app`) | MySQL user |
| `DB_PASSWORD` | yes | MySQL password |
| `LLM_CHAT_URL` | yes | Full URL of the Ollama chat endpoint, ending in `/api/chat` |
| `LLM_API_KEY` | no | Sent as a bearer token if the endpoint needs one |
| `AUTH_EXPOSE_RESET_TOKEN` | no (default `true`) | Return the reset token in the forgot-password response (demo without email) |

The model, timeout (120 s), retries (3), concurrency (2) and context size are in
[application.yml](backend/src/main/resources/application.yml).

## Running tests

Unit and controller tests (no database or model needed):

```powershell
cd backend
.\mvnw.cmd test
```

Smoke test against the running app with the Postman collection
[docs/postman/recruitment.postman_collection.json](docs/postman/recruitment.postman_collection.json). It uploads the
sample files, runs every endpoint in order (ids are passed along in collection variables) and checks the error cases.
Run it from the repository root:

```powershell
postman collection run docs/postman/recruitment.postman_collection.json --working-dir docs
```

or with newman: `npx newman run docs/postman/recruitment.postman_collection.json --working-dir docs`.
To import it into the Postman app, set the working directory to `docs` so the file uploads find `samples/`.

**Failure injection:** start the app with an unreachable model, for example
`$env:LLM_CHAT_URL="http://127.0.0.1:9"`, then post an analysis with `"force": true`. The response is still 201,
with `meta.source = "fallback"` and the warning "AI analysis unavailable…", and `GET /api/health/llm` reports
`unavailable`.

## Demo walkthrough

The synthetic samples in [docs/samples](docs/samples) are made up and contain no real personal data.

1. **Applicant:** upload `jd_backend.txt` (JD) and `cv_applicant.txt` (CV), run a gap analysis, then roadmaps of
   3 months (6 phases) and 4 weeks (4 phases). AWS and Docker show up as the main gaps.
2. **Recruiter:** with the same JD, evaluate `cv_strong`, `cv_medium`, `cv_weak` and `cv_offdomain`. The ranking is
   strong > medium > weak > off-domain, and the strong candidate is recommended. Then build the skill graph.

## Security and privacy

- **Optional accounts.** Passwords are hashed with salted PBKDF2-HMAC-SHA256 (210 000 iterations, JDK only).
  Login returns a random 256-bit token; only its SHA-256 hash is stored, and it expires after 7 days. Logout
  deletes it, and a password reset signs the user out everywhere. Unknown emails and wrong passwords get the same
  error, and "forgot password" answers the same way whether or not the email exists.
- **Password reset without email.** There is no mail server in this demo, so with `AUTH_EXPOSE_RESET_TOKEN=true`
  (the default) the forgot-password response carries the one-time reset token (valid 30 minutes) and the web app
  shows the reset link. Set it to `false` wherever real email delivery is added.
- Secrets (database password, model URL and key) live only in `backend/.env`, which is git-ignored;
  `.env.example` has empty values. The API never returns them and the browser never talks to the model.
- Uploads are checked by extension, magic bytes and size (5 MB); text is capped (12 000 characters for a CV, 8 000
  for a JD); at most 10 CVs per evaluation. Files are parsed in memory, never written to disk and never executed.
- Logs record the task, outcome, attempt and duration of each model call, never document text or model payloads.
- The CV extraction prompt does not extract contact details. Documents are treated as untrusted data: every prompt
  tells the model to ignore instructions inside them, output must match a strict schema, and 60 % of each
  candidate's final score is computed in code.
- The evaluation prompt identifies candidates by id only and tells the model to ignore name, gender, age and
  nationality. Years of experience count only when the CV is in the job's field.
- Documents that are not used by an analysis or evaluation can be deleted (`DELETE /api/documents/{id}`).
- No CORS configuration: the frontend's dev server proxies `/api`.

## Known limitations

- No rate limiting on login, and no roles: any user can open both workspaces.
- Results are reachable by anyone who has their id (ids are random); history only lists them per user.
- Scanned PDFs have no text layer and are rejected with `EMPTY_TEXT`; there is no OCR.
- Model calls run inside the HTTP request. A slow model can make a request take minutes; there is no job queue.
- Skill matching uses a built-in dictionary of about 200 skills with aliases plus whole-word text search. Skills
  outside the dictionary match only by exact name. Names that are also everyday words (REST, Excel, Node, Spring…)
  match in text only when capitalized as the technology, but a capitalized proper noun ("Spring 2023",
  "Oracle Hotel") can still match.
- Education counts as met when the CV lists any degree; the degree subject is not compared.
- The graph shows at most 60 skills and 80 relations.
- The LLM cache never expires. Use `force: true` (analysis) or `?force=true` (extract) to call the model again.
- The schema is managed by Hibernate `ddl-auto: update`; there are no migrations.
