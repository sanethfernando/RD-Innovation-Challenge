package com.codenova.backend.service;

import com.codenova.backend.common.Ids;
import com.codenova.backend.common.JsonStore;
import com.codenova.backend.dto.Meta;
import com.codenova.backend.dto.profile.CvProfile;
import com.codenova.backend.dto.profile.CvSkill;
import com.codenova.backend.dto.profile.Education;
import com.codenova.backend.dto.profile.Experience;
import com.codenova.backend.dto.profile.JdProfile;
import com.codenova.backend.dto.profile.JdSkill;
import com.codenova.backend.dto.recruiter.EvaluationRequest;
import com.codenova.backend.dto.recruiter.EvaluationResponse;
import com.codenova.backend.dto.recruiter.MatrixRow;
import com.codenova.backend.dto.recruiter.RankedCandidate;
import com.codenova.backend.dto.recruiter.Recommendation;
import com.codenova.backend.entity.Document;
import com.codenova.backend.entity.DocumentKind;
import com.codenova.backend.entity.Evaluation;
import com.codenova.backend.entity.EvaluationCandidate;
import com.codenova.backend.error.ApiException;
import com.codenova.backend.llm.LlmException;
import com.codenova.backend.llm.LlmResult;
import com.codenova.backend.llm.LlmService;
import com.codenova.backend.llm.Task;
import com.codenova.backend.llm.output.CandidateAssessment;
import com.codenova.backend.llm.output.EvaluationOut;
import com.codenova.backend.repository.EvaluationCandidateRepository;
import com.codenova.backend.repository.EvaluationRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ranks 2–10 CVs against one JD. Every candidate gets a rule-based score; the LLM adds a fit score and
 * commentary. The final score blends both, the ranking is computed in code, and the recommendation is
 * always the rank-1 candidate.
 */
@Service
public class EvaluationService {

    private static final int TOP = 3;

    private final DocumentService documents;
    private final ExtractionService extraction;
    private final LlmService llm;
    private final EvaluationRepository evaluations;
    private final EvaluationCandidateRepository candidates;
    private final ScoringService scoring;
    private final SkillMatcher matcher;
    private final JsonStore json;

    public EvaluationService(DocumentService documents, ExtractionService extraction, LlmService llm,
                             EvaluationRepository evaluations, EvaluationCandidateRepository candidates,
                             ScoringService scoring, SkillMatcher matcher, JsonStore json) {
        this.documents = documents;
        this.extraction = extraction;
        this.llm = llm;
        this.evaluations = evaluations;
        this.candidates = candidates;
        this.scoring = scoring;
        this.matcher = matcher;
        this.json = json;
    }

    private record Candidate(Document doc, CvProfile cv, CandidateFacts facts) {
    }

    public EvaluationResponse evaluate(EvaluationRequest request) {
        List<String> ids = request.cvDocumentIds();
        if (new HashSet<>(ids).size() != ids.size()) {
            throw ApiException.validation("cvDocumentIds must be unique");
        }
        Document jdDoc = documents.require(request.jdDocumentId(), DocumentKind.JD);
        List<String> warnings = new ArrayList<>();
        JdProfile jd = extraction.ensureJd(jdDoc, warnings);

        Map<String, Candidate> byId = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i++) {
            Document doc = documents.require(ids.get(i), DocumentKind.CV);
            CvProfile cv = extraction.ensureCv(doc, warnings);
            String name = displayName(cv, doc, i + 1);
            byId.put(doc.getId(), new Candidate(doc, cv, scoring.facts(doc.getId(), name, cv, doc.getText(), jd)));
        }

        long started = System.nanoTime();
        EvaluationOut out = null;
        Meta meta;
        try {
            LlmResult<EvaluationOut> result = llm.callJson(Task.CANDIDATE_EVALUATION, userMessage(jd, byId),
                    EvaluationOut.class, false);
            out = result.value();
            meta = result.meta();
        } catch (LlmException e) {
            meta = Meta.fallback(e.attempts(), (System.nanoTime() - started) / 1_000_000, List.of(e.fallbackWarning()));
        }

        Map<String, String> names = new LinkedHashMap<>();
        byId.values().forEach(c -> names.put(c.facts().candidateId(), c.facts().name()));
        Map<String, CandidateAssessment> assessments = new LinkedHashMap<>();
        if (out != null) {
            for (CandidateAssessment a : out.candidates()) {
                if (!byId.containsKey(a.candidateId())) {
                    warnings.add("Ignored AI output for unknown candidate " + a.candidateId());
                } else {
                    assessments.putIfAbsent(a.candidateId(), new CandidateAssessment(a.candidateId(), a.fitScore(),
                            a.strengths().stream().map(s -> named(s, names)).toList(),
                            a.weaknesses().stream().map(s -> named(s, names)).toList(), named(a.summary(), names)));
                }
            }
        }

        List<ScoredCandidate> scored = new ArrayList<>();
        for (Candidate c : byId.values()) {
            CandidateAssessment a = assessments.get(c.facts().candidateId());
            if (a == null && out != null) {
                warnings.add("AI score missing for " + c.facts().name() + "; using rule-based score");
            }
            scored.add(score(c.facts(), a));
        }
        scored.sort(ScoringService.RANKING);

        List<RankedCandidate> ranking = new ArrayList<>();
        for (int i = 0; i < scored.size(); i++) {
            ranking.add(ranked(i + 1, scored.get(i)));
        }
        List<MatrixRow> matrix = matrix(jd, scored, byId);
        Recommendation recommendation = recommend(scored, out, names);
        if (jd.skills().isEmpty()) {
            warnings.add("The job description contains no recognizable requirements");
        }

        String id = Ids.newId("eva");
        EvaluationResponse response = new EvaluationResponse(id, jdDoc.getId(), title(jd), ranking, matrix, recommendation,
                meta.withWarnings(warnings));
        String source = "cache".equals(meta.source()) ? "llm" : meta.source();
        evaluations.save(new Evaluation(id, jdDoc.getId(), json.write(response), source));
        candidates.saveAll(rows(id, scored));
        return response;
    }

    public EvaluationResponse get(String evaluationId) {
        return evaluations.findById(evaluationId)
                .map(e -> json.read(e.getResultJson(), EvaluationResponse.class))
                .orElseThrow(() -> ApiException.notFound("Evaluation", evaluationId));
    }

    private ScoredCandidate score(CandidateFacts facts, CandidateAssessment a) {
        Integer llmScore = a == null ? null : a.fitScore();
        List<String> strengths = a == null || a.strengths().isEmpty()
                ? facts.matchedRequired().stream().limit(TOP).map(s -> "Has " + s).toList()
                : a.strengths();
        List<String> weaknesses = a == null || a.weaknesses().isEmpty()
                ? facts.missingRequired().stream().limit(TOP).map(s -> "No evidence of " + s).toList()
                : a.weaknesses();
        String summary = a == null || a.summary().isBlank()
                ? "Matches " + facts.matchedRequired().size() + " of " + facts.requiredTotal() + " required skills; "
                        + yearsPhrase(facts.years()) + "."
                : a.summary();
        return new ScoredCandidate(facts, llmScore, scoring.finalScore(facts.deterministicScore(), llmScore),
                strengths, weaknesses, summary);
    }

    private static RankedCandidate ranked(int rank, ScoredCandidate s) {
        CandidateFacts f = s.facts();
        return new RankedCandidate(rank, f.candidateId(), f.name(), s.finalScore(), f.deterministicScore(), s.llmScore(),
                f.matchedRequired().size(), f.requiredTotal(), f.years(), f.matchedRequired(), f.missingRequired(),
                s.strengths(), s.weaknesses(), s.summary());
    }

    private List<MatrixRow> matrix(JdProfile jd, List<ScoredCandidate> ranked, Map<String, Candidate> byId) {
        List<JdSkill> ordered = new ArrayList<>(jd.skills());
        ordered.sort(Comparator.comparingInt(s -> "required".equals(s.importance()) ? 0 : 1));
        List<MatrixRow> rows = new ArrayList<>();
        for (JdSkill skill : ordered) {
            Map<String, Boolean> has = new LinkedHashMap<>();
            for (ScoredCandidate s : ranked) {
                Candidate c = byId.get(s.facts().candidateId());
                has.put(c.doc().getId(), matcher.has(c.cv(), c.doc().getText(), skill.name()));
            }
            boolean required = "required".equals(skill.importance());
            rows.add(new MatrixRow(skill.name(), skill.importance(), required && !has.containsValue(true), has));
        }
        return rows;
    }

    private static Recommendation recommend(List<ScoredCandidate> ranked, EvaluationOut out, Map<String, String> names) {
        ScoredCandidate top = ranked.get(0);
        ScoredCandidate next = ranked.get(1);
        CandidateFacts t = top.facts();
        CandidateFacts r = next.facts();

        String reasoning;
        if (out != null && t.candidateId().equals(out.recommendedCandidateId()) && !out.recommendationReasoning().isBlank()) {
            reasoning = named(out.recommendationReasoning(), names);
        } else {
            reasoning = t.name() + " covers " + t.matchedRequired().size() + "/" + t.requiredTotal()
                    + " required skills (vs " + r.matchedRequired().size() + "/" + r.requiredTotal() + " for " + r.name() + ")"
                    + (t.years() == null ? "." : " with " + years(t.years()) + " years of experience.");
            if (!top.strengths().isEmpty()) {
                String strengths = String.join("; ", top.strengths().subList(0, Math.min(2, top.strengths().size())));
                reasoning += " Strengths: " + strengths + (strengths.endsWith(".") ? "" : ".");
            }
        }

        List<String> why = new ArrayList<>();
        why.add(r.name() + " scores " + (top.finalScore() - next.finalScore()) + " points lower ("
                + next.finalScore() + " vs " + top.finalScore() + ")");
        List<String> lacking = r.missingRequired().stream().filter(t.matchedRequired()::contains).toList();
        if (!lacking.isEmpty()) {
            why.add(r.name() + " is missing required skills that " + t.name() + " has: " + String.join(", ", lacking));
        }
        if (t.years() != null && r.years() != null && !t.years().equals(r.years())) {
            why.add(r.name() + " has " + years(r.years()) + " years of experience vs " + years(t.years()));
        }

        List<String> risks = !top.weaknesses().isEmpty()
                ? top.weaknesses()
                : t.missingRequired().stream().map(s -> "No evidence of " + s).toList();
        return new Recommendation(t.candidateId(), t.name(), top.finalScore(), reasoning, r.candidateId(), why, risks);
    }

    private String userMessage(JdProfile jd, Map<String, Candidate> byId) {
        List<Map<String, Object>> entries = byId.values().stream()
                .sorted(Comparator.comparing((Candidate c) -> c.facts().candidateId()))
                .map(EvaluationService::promptEntry)
                .toList();
        return "ROLE (JSON): " + json.write(jd)
                + "\nCANDIDATES (JSON array; \"match\" is a deterministic exact-skill match computed by our system):\n"
                + json.write(entries);
    }

    private static Map<String, Object> promptEntry(Candidate c) {
        Map<String, Object> match = new LinkedHashMap<>();
        match.put("requiredMatched", c.facts().matchedRequired());
        match.put("requiredMissing", c.facts().missingRequired());
        match.put("score", c.facts().deterministicScore());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("candidateId", c.facts().candidateId());
        entry.put("years", c.cv().totalYearsExperience());
        entry.put("skills", c.cv().skills().stream().map(CvSkill::name).toList());
        entry.put("recentTitles", c.cv().experience().stream().map(Experience::title).limit(TOP).toList());
        entry.put("education", c.cv().education().stream().map(Education::degree).toList());
        entry.put("match", match);
        return entry;
    }

    private List<EvaluationCandidate> rows(String evaluationId, List<ScoredCandidate> ranked) {
        List<EvaluationCandidate> rows = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            ScoredCandidate s = ranked.get(i);
            CandidateFacts f = s.facts();
            Map<String, Object> breakdown = new LinkedHashMap<>();
            breakdown.put("reqCov", f.reqCov());
            breakdown.put("prefCov", f.prefCov());
            breakdown.put("exp", f.exp());
            breakdown.put("edu", f.edu());
            breakdown.put("matchedRequired", f.matchedRequired());
            breakdown.put("missingRequired", f.missingRequired());
            breakdown.put("strengths", s.strengths());
            breakdown.put("weaknesses", s.weaknesses());
            breakdown.put("summary", s.summary());
            rows.add(new EvaluationCandidate(Ids.newId("evc"), evaluationId, f.candidateId(), f.name(),
                    f.deterministicScore(), s.llmScore() == null ? null : s.llmScore().doubleValue(), s.finalScore(),
                    i + 1, json.write(breakdown)));
        }
        return rows;
    }

    /** The model only sees candidate ids (names are withheld to avoid bias); show people names instead. */
    private static String named(String text, Map<String, String> names) {
        String result = text;
        for (Map.Entry<String, String> e : names.entrySet()) {
            // "candidate <id>" becomes just the name, not "Candidate <name>".
            result = result.replaceAll("(?<![A-Za-z0-9_])(?:(?i:candidate)\s+)?" + Pattern.quote(e.getKey()) + "(?![A-Za-z0-9_])",
                    Matcher.quoteReplacement(e.getValue()));
        }
        return result;
    }

    private static String displayName(CvProfile cv, Document doc, int position) {
        if (cv.name() != null && !cv.name().isBlank()) {
            return cv.name().strip();
        }
        String filename = doc.getFilename();
        if (filename != null && !filename.isBlank()) {
            int dot = filename.lastIndexOf('.');
            String base = dot > 0 ? filename.substring(0, dot) : filename;
            if (!base.isBlank()) {
                return base;
            }
        }
        return "Candidate " + position;
    }

    private static String title(JdProfile jd) {
        return jd.title() == null || jd.title().isBlank() ? "Untitled role" : jd.title();
    }

    private static String yearsPhrase(Double years) {
        return years == null ? "years of experience unclear" : years(years) + " years of experience";
    }

    /** "6" for 6.0, "2.5" for 2.5. */
    private static String years(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }
}
