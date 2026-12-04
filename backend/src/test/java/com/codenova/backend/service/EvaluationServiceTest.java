package com.codenova.backend.service;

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
import com.codenova.backend.entity.Document;
import com.codenova.backend.entity.DocumentKind;
import com.codenova.backend.entity.Evaluation;
import com.codenova.backend.entity.EvaluationCandidate;
import com.codenova.backend.error.ApiException;
import com.codenova.backend.error.ErrorCode;
import com.codenova.backend.fallback.SkillDictionary;
import com.codenova.backend.llm.LlmException;
import com.codenova.backend.llm.LlmResult;
import com.codenova.backend.llm.LlmService;
import com.codenova.backend.llm.Task;
import com.codenova.backend.llm.output.CandidateAssessment;
import com.codenova.backend.llm.output.EvaluationOut;
import com.codenova.backend.repository.EvaluationCandidateRepository;
import com.codenova.backend.repository.EvaluationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EvaluationServiceTest {

    private DocumentService documents;
    private ExtractionService extraction;
    private LlmService llm;
    private EvaluationRepository evaluations;
    private EvaluationCandidateRepository candidates;
    private final JsonStore json = new JsonStore(JsonMapper.builder().build());
    private EvaluationService service;

    private JdProfile jd = jd(new JdSkill("Python", "language", "required"), new JdSkill("Java", "language", "required"),
            new JdSkill("AWS", "cloud", "required"), new JdSkill("Docker", "tool", "preferred"));

    private static JdProfile jd(JdSkill... skills) {
        return new JdProfile("Senior Backend Engineer", "senior", null, 5.0, List.of(skills), List.of(), List.of(), List.of());
    }

    private static CvProfile cv(String name, double years, String... skills) {
        return new CvProfile(name, null, years,
                Arrays.stream(skills).map(s -> new CvSkill(s, "other", null, "")).toList(),
                List.of(new Experience("Engineer", "Acme", null, null, List.of())),
                List.of(new Education("BSc", "CS", null, null)), List.of(), "");
    }

    @BeforeEach
    void setUp() {
        documents = mock(DocumentService.class);
        extraction = mock(ExtractionService.class);
        llm = mock(LlmService.class);
        evaluations = mock(EvaluationRepository.class);
        candidates = mock(EvaluationCandidateRepository.class);
        SkillMatcher matcher = new SkillMatcher(new SkillDictionary());
        service = new EvaluationService(documents, extraction, llm, evaluations, candidates,
                new ScoringService(matcher), matcher, json);

        Document jdDoc = new Document("doc_j", DocumentKind.JD, null, "Senior Backend Engineer job", "hj");
        when(documents.require("doc_j", DocumentKind.JD)).thenReturn(jdDoc);
        when(extraction.ensureJd(eq(jdDoc), anyList())).thenAnswer(inv -> jd);
        candidate("doc_a", "a.pdf", cv("Candidate A", 6, "Python", "Java", "AWS", "Docker"));
        candidate("doc_b", "b.pdf", cv("Candidate B", 4, "Python", "Java"));
        candidate("doc_c", "c.pdf", cv("Candidate C", 2, "Python"));
        model("doc_a", "Because A is best.", assess("doc_a", 85), assess("doc_b", 70), assess("doc_c", 40));
    }

    private void candidate(String id, String filename, CvProfile profile) {
        Document doc = new Document(id, DocumentKind.CV, filename, "Profile text.", "h" + id);
        when(documents.require(id, DocumentKind.CV)).thenReturn(doc);
        when(extraction.ensureCv(eq(doc), anyList())).thenReturn(profile);
    }

    private static CandidateAssessment assess(String id, int score) {
        return new CandidateAssessment(id, score, List.of("Strong " + id), List.of("Weak " + id), "Summary " + id);
    }

    private void model(String recommended, String reasoning, CandidateAssessment... assessments) {
        when(llm.callJson(eq(Task.CANDIDATE_EVALUATION), anyString(), eq(EvaluationOut.class), eq(false)))
                .thenReturn(new LlmResult<>(new EvaluationOut(List.of(assessments), recommended, reasoning, "notes"),
                        Meta.llm(1, 3000)));
    }

    private static EvaluationRequest request(String... cvIds) {
        return new EvaluationRequest("doc_j", List.of(cvIds));
    }

    private static RankedCandidate byId(EvaluationResponse r, String id) {
        return r.ranking().stream().filter(c -> c.candidateId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void deterministicScores() {
        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(byId(r, "doc_a").deterministicScore()).isEqualTo(100.0);
        assertThat(byId(r, "doc_b").deterministicScore()).isEqualTo(62.7);
        assertThat(byId(r, "doc_b").requiredMatched()).isEqualTo(2);
        assertThat(byId(r, "doc_b").requiredTotal()).isEqualTo(3);
        assertThat(byId(r, "doc_b").missingRequired()).containsExactly("AWS");
    }

    @Test
    void ranksByFinalScore() {
        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(r.ranking()).extracting(RankedCandidate::candidateId).containsExactly("doc_a", "doc_b", "doc_c");
        assertThat(r.ranking()).extracting(RankedCandidate::rank).containsExactly(1, 2, 3);
        assertThat(byId(r, "doc_a").finalScore()).isEqualTo(94);
        assertThat(byId(r, "doc_a").llmScore()).isEqualTo(85);
        assertThat(byId(r, "doc_a").strengths()).containsExactly("Strong Candidate A");
        assertThat(r.jdTitle()).isEqualTo("Senior Backend Engineer");
        assertThat(r.meta().source()).isEqualTo("llm");
    }

    @Test
    void unknownAndMissingCandidatesUseDeterministicScore() {
        model("doc_a", "x", assess("doc_a", 85), assess("doc_b", 70), assess("zzz", 99));

        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        RankedCandidate c = byId(r, "doc_c");
        assertThat(c.llmScore()).isNull();
        assertThat(c.finalScore()).isEqualTo((int) Math.round(c.deterministicScore()));
        assertThat(c.strengths()).containsExactly("Has Python");
        assertThat(c.weaknesses()).containsExactly("No evidence of Java", "No evidence of AWS");
        assertThat(c.summary()).isEqualTo("Matches 1 of 3 required skills; 2 years of experience.");
        assertThat(r.meta().warnings()).contains("Ignored AI output for unknown candidate zzz",
                "AI score missing for Candidate C; using rule-based score");
    }

    @Test
    void duplicateAssessmentKeepsFirst() {
        model("doc_a", "x", assess("doc_a", 85), assess("doc_a", 10), assess("doc_b", 70), assess("doc_c", 40));

        assertThat(byId(service.evaluate(request("doc_a", "doc_b", "doc_c")), "doc_a").llmScore()).isEqualTo(85);
    }

    @Test
    void fitScoreIsClamped() {
        model("doc_a", "x", assess("doc_a", 140), assess("doc_b", -5), assess("doc_c", 40));

        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(byId(r, "doc_a").llmScore()).isEqualTo(100);
        assertThat(byId(r, "doc_b").llmScore()).isEqualTo(0);
    }

    @Test
    void recommendationIsRankOne() {
        model("doc_b", "B is best.", assess("doc_a", 85), assess("doc_b", 70), assess("doc_c", 40));

        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(r.recommendation().candidateId()).isEqualTo("doc_a");
        assertThat(r.recommendation().name()).isEqualTo("Candidate A");
        assertThat(r.recommendation().finalScore()).isEqualTo(94);
        assertThat(r.recommendation().reasoning()).startsWith("Candidate A covers 3/3 required skills")
                .contains("(vs 2/3 for Candidate B) with 6 years of experience.");
        assertThat(r.recommendation().runnerUpId()).isEqualTo("doc_b");
        assertThat(r.recommendation().whyNotRunnerUp()).containsExactly(
                "Candidate B scores 28 points lower (66 vs 94)",
                "Candidate B is missing required skills that Candidate A has: AWS",
                "Candidate B has 4 years of experience vs 6");
        assertThat(r.recommendation().risks()).containsExactly("Weak Candidate A");
    }

    @Test
    void usesModelReasoningWhenItAgrees() {
        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(r.recommendation().reasoning()).isEqualTo("Because A is best.");
    }

    @Test
    void modelTextShowsNamesNotIds() {
        model("doc_a", "doc_a beats doc_b on cloud skills.",
                new CandidateAssessment("doc_a", 85, List.of("Stronger than doc_b"), List.of("Weak"), "doc_a is senior"),
                assess("doc_b", 70), assess("doc_c", 40));

        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(r.recommendation().reasoning()).isEqualTo("Candidate A beats Candidate B on cloud skills.");
        assertThat(byId(r, "doc_a").strengths()).containsExactly("Stronger than Candidate B");
        assertThat(byId(r, "doc_a").summary()).isEqualTo("Candidate A is senior");
        assertThat(byId(r, "doc_b").strengths()).containsExactly("Strong Candidate B");
    }

    @Test
    void matrixMarksTeamGap() {
        jd = jd(new JdSkill("Python", "language", "required"), new JdSkill("Java", "language", "required"),
                new JdSkill("AWS", "cloud", "required"), new JdSkill("Docker", "tool", "preferred"),
                new JdSkill("Kubernetes", "tool", "required"));

        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(r.matrix()).extracting(MatrixRow::requirement)
                .containsExactly("Python", "Java", "AWS", "Kubernetes", "Docker");
        MatrixRow k8s = r.matrix().get(3);
        assertThat(k8s.teamGap()).isTrue();
        assertThat(k8s.has().values()).containsOnly(false);
        MatrixRow aws = r.matrix().get(2);
        assertThat(aws.teamGap()).isFalse();
        assertThat(aws.has()).containsEntry("doc_a", true).containsEntry("doc_b", false);
        assertThat(aws.has().keySet()).containsExactly("doc_a", "doc_b", "doc_c");
        assertThat(r.matrix().get(4).teamGap()).isFalse();
    }

    @Test
    void duplicateIdsRejected() {
        assertThatThrownBy(() -> service.evaluate(request("doc_a", "doc_a")))
                .isInstanceOf(ApiException.class)
                .hasMessage("cvDocumentIds must be unique")
                .extracting("code").isEqualTo(ErrorCode.VALIDATION_ERROR);
    }

    @Test
    void uploadOrderDoesNotMatter() {
        EvaluationResponse first = service.evaluate(request("doc_c", "doc_a", "doc_b"));
        EvaluationResponse second = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(first.ranking()).extracting(RankedCandidate::candidateId, RankedCandidate::finalScore)
                .isEqualTo(second.ranking().stream().map(c -> org.assertj.core.groups.Tuple.tuple(c.candidateId(), c.finalScore())).toList());
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llm, times(2)).callJson(eq(Task.CANDIDATE_EVALUATION), prompts.capture(), eq(EvaluationOut.class), eq(false));
        assertThat(prompts.getAllValues().get(0)).isEqualTo(prompts.getAllValues().get(1));
    }

    @Test
    void promptFollowsP5WithoutNames() {
        service.evaluate(request("doc_b", "doc_a"));

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).callJson(eq(Task.CANDIDATE_EVALUATION), prompt.capture(), eq(EvaluationOut.class), eq(false));
        String p = prompt.getValue();
        assertThat(p).startsWith("ROLE (JSON): ")
                .contains("\nCANDIDATES (JSON array; \"match\" is a deterministic exact-skill match computed by our system):\n")
                .contains("{\"candidateId\":\"doc_a\",\"years\":6.0,\"skills\":[\"Python\",\"Java\",\"AWS\",\"Docker\"],"
                        + "\"recentTitles\":[\"Engineer\"],\"education\":[\"BSc\"],"
                        + "\"match\":{\"requiredMatched\":[\"Python\",\"Java\",\"AWS\"],\"requiredMissing\":[]}}")
                .doesNotContain("Candidate A");
        assertThat(p.indexOf("\"doc_a\"")).isLessThan(p.indexOf("\"doc_b\""));
    }

    @Test
    void fallsBackWhenLlmFails() {
        when(llm.callJson(any(), anyString(), any(), anyBoolean()))
                .thenThrow(new LlmException(LlmException.Kind.UNAVAILABLE, "down", 3));

        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        assertThat(r.meta().source()).isEqualTo("fallback");
        assertThat(r.meta().warnings().get(0)).startsWith("AI analysis unavailable");
        assertThat(r.meta().warnings()).noneMatch(w -> w.startsWith("AI score missing"));
        assertThat(r.ranking()).allSatisfy(c -> {
            assertThat(c.llmScore()).isNull();
            assertThat(c.strengths()).isNotEmpty();
        });
        assertThat(r.ranking()).extracting(RankedCandidate::candidateId).containsExactly("doc_a", "doc_b", "doc_c");
        assertThat(r.recommendation().reasoning()).startsWith("Candidate A covers 3/3 required skills");
    }

    @Test
    void offDomainRanksBelowJuniorWithoutAi() {
        when(llm.callJson(any(), anyString(), any(), anyBoolean()))
                .thenThrow(new LlmException(LlmException.Kind.UNAVAILABLE, "down", 3));
        candidate("doc_j1", "junior.pdf", cv("Junior", 1, "Django"));
        candidate("doc_ch", "chef.pdf", cv("Chef", 7, "Chocolate tempering", "Menu costing"));

        EvaluationResponse r = service.evaluate(request("doc_ch", "doc_j1"));

        assertThat(r.ranking()).extracting(RankedCandidate::candidateId).containsExactly("doc_j1", "doc_ch");
    }

    @Test
    void jdWithNoSkillsStillEvaluates() {
        jd = new JdProfile("Generalist", "unknown", null, null, List.of(), List.of(), List.of(), List.of());

        EvaluationResponse r = service.evaluate(request("doc_a", "doc_b"));

        assertThat(r.ranking()).hasSize(2);
        assertThat(r.matrix()).isEmpty();
        assertThat(r.meta().warnings()).contains("The job description contains no recognizable requirements");
    }

    @Test
    void nameFallsBackToFilenameThenPosition() {
        candidate("doc_x", "jane_doe_cv.pdf", cv(" ", 3, "Python"));
        candidate("doc_y", null, cv(null, 3, "Python"));

        EvaluationResponse r = service.evaluate(request("doc_x", "doc_y"));

        assertThat(byId(r, "doc_x").name()).isEqualTo("jane_doe_cv");
        assertThat(byId(r, "doc_y").name()).isEqualTo("Candidate 2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void savesEvaluationAndCandidatesAndGetReturnsIt() {
        EvaluationResponse created = service.evaluate(request("doc_a", "doc_b", "doc_c"));

        ArgumentCaptor<Evaluation> saved = ArgumentCaptor.forClass(Evaluation.class);
        verify(evaluations).save(saved.capture());
        assertThat(saved.getValue().getId()).isEqualTo(created.evaluationId()).startsWith("eva_");
        assertThat(saved.getValue().getJdDocumentId()).isEqualTo("doc_j");
        assertThat(saved.getValue().getSource()).isEqualTo("llm");
        ArgumentCaptor<List<EvaluationCandidate>> rows = ArgumentCaptor.forClass(List.class);
        verify(candidates).saveAll(rows.capture());
        assertThat(rows.getValue()).extracting(EvaluationCandidate::getRankPosition).containsExactly(1, 2, 3);
        assertThat(rows.getValue().get(0).getBreakdownJson()).contains("\"reqCov\"").contains("\"missingRequired\"");
        assertThat(rows.getValue().get(2).getLlmScore()).isEqualTo(40.0);

        when(evaluations.findById(created.evaluationId())).thenReturn(Optional.of(saved.getValue()));
        assertThat(service.get(created.evaluationId())).isEqualTo(created);
    }

    @Test
    void getUnknownIsNotFound() {
        when(evaluations.findById("eva_x")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get("eva_x")).isInstanceOf(ApiException.class)
                .hasMessage("Evaluation not found: eva_x");
    }
}
