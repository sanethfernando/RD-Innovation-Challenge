package com.codenova.backend.service;

import com.codenova.backend.common.JsonStore;
import com.codenova.backend.dto.Meta;
import com.codenova.backend.dto.applicant.AnalysisRequest;
import com.codenova.backend.dto.applicant.AnalysisResponse;
import com.codenova.backend.dto.applicant.HaveItem;
import com.codenova.backend.dto.applicant.MissingItem;
import com.codenova.backend.dto.profile.CvProfile;
import com.codenova.backend.dto.profile.CvSkill;
import com.codenova.backend.dto.profile.JdProfile;
import com.codenova.backend.dto.profile.JdSkill;
import com.codenova.backend.entity.Analysis;
import com.codenova.backend.entity.Document;
import com.codenova.backend.entity.DocumentKind;
import com.codenova.backend.error.ApiException;
import com.codenova.backend.error.ErrorCode;
import com.codenova.backend.fallback.FallbackGap;
import com.codenova.backend.fallback.SkillDictionary;
import com.codenova.backend.llm.LlmException;
import com.codenova.backend.llm.LlmResult;
import com.codenova.backend.llm.LlmService;
import com.codenova.backend.llm.Task;
import com.codenova.backend.llm.output.GapAnalysisOut;
import com.codenova.backend.repository.AnalysisRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GapAnalysisServiceTest {

    private static final String CV_TEXT = "Backend developer. Built APIs in Python and Django for four years. ".repeat(4);

    private DocumentService documents;
    private ExtractionService extraction;
    private LlmService llm;
    private AnalysisRepository analyses;
    private final JsonStore json = new JsonStore(JsonMapper.builder().build());
    private GapAnalysisService service;

    private final CvProfile cv = new CvProfile("Jane", "Backend developer", 4.0,
            List.of(new CvSkill("Python", "language", 4.0, "4 years of Django APIs")),
            List.of(), List.of(), List.of(), "Backend developer");
    private JdProfile jd = new JdProfile("Senior Backend Engineer", "senior", "Fintech", 5.0,
            List.of(new JdSkill("Python", "language", "required"), new JdSkill("AWS", "cloud", "required"),
                    new JdSkill("Docker", "tool", "preferred")),
            List.of(), List.of(), List.of());

    private final AnalysisRequest request = new AnalysisRequest("doc_cv", "doc_jd", false);

    @BeforeEach
    void setUp() {
        documents = mock(DocumentService.class);
        extraction = mock(ExtractionService.class);
        llm = mock(LlmService.class);
        analyses = mock(AnalysisRepository.class);
        SkillDictionary dictionary = new SkillDictionary();
        SkillMatcher matcher = new SkillMatcher(dictionary);
        service = new GapAnalysisService(documents, extraction, llm, analyses, new ScoringService(matcher),
                new FallbackGap(matcher), matcher, dictionary, json);

        Document cvDoc = new Document("doc_cv", DocumentKind.CV, "cv.txt", CV_TEXT, "h1");
        Document jdDoc = new Document("doc_jd", DocumentKind.JD, null, "Senior Backend Engineer. Python, AWS, Docker.", "h2");
        when(documents.require("doc_cv", DocumentKind.CV)).thenReturn(cvDoc);
        when(documents.require("doc_jd", DocumentKind.JD)).thenReturn(jdDoc);
        when(extraction.ensureCv(eq(cvDoc), anyList())).thenReturn(cv);
        when(extraction.ensureJd(eq(jdDoc), anyList())).thenAnswer(inv -> jd);
    }

    private void model(List<HaveItem> have, List<MissingItem> missing) {
        when(llm.callJson(eq(Task.GAP_ANALYSIS), anyString(), eq(GapAnalysisOut.class), anyBoolean()))
                .thenReturn(new LlmResult<>(new GapAnalysisOut("Solid Python, no cloud.", have, missing), Meta.llm(1, 1000)));
    }

    private static HaveItem have(String requirement, String strength, String evidence) {
        return new HaveItem(requirement, "skill", evidence, strength);
    }

    private static List<String> skillRequirements(AnalysisResponse r) {
        return Stream.concat(
                r.have().stream().filter(h -> h.type().equals("skill")).map(HaveItem::requirement),
                r.missing().stream().filter(m -> m.type().equals("skill")).map(MissingItem::requirement)).toList();
    }

    private static MissingItem missingNamed(AnalysisResponse r, String name) {
        return r.missing().stream().filter(m -> m.requirement().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void addsForgottenRequirements() {
        model(List.of(have("Python", "strong", "Django APIs")), List.of());

        AnalysisResponse r = service.analyze(request);

        assertThat(missingNamed(r, "AWS")).extracting(MissingItem::importance, MissingItem::priority)
                .containsExactly("required", "high");
        assertThat(missingNamed(r, "Docker")).extracting(MissingItem::importance, MissingItem::priority)
                .containsExactly("preferred", "medium");
        assertThat(r.meta().warnings()).contains("2 requirement(s) added by coverage check");
    }

    @Test
    void movesUnsupportedClaim() {
        model(List.of(have("Python", "strong", "Django APIs"), have("AWS", "strong", "cloud")), List.of());

        AnalysisResponse r = service.analyze(request);

        assertThat(r.have()).extracting(HaveItem::requirement).doesNotContain("AWS");
        assertThat(missingNamed(r, "AWS").gapDetail()).isEqualTo("No evidence of AWS in the CV");
        assertThat(r.meta().warnings()).contains("1 claimed match(es) without CV evidence moved to missing");
    }

    @Test
    void eachJdSkillExactlyOnce() {
        model(List.of(have("python", "strong", "a"), have("Python", "partial", "b")),
                List.of(new MissingItem("AWS", "skill", "preferred", "low", "no cloud")));

        AnalysisResponse r = service.analyze(request);

        assertThat(skillRequirements(r)).containsExactlyInAnyOrder("Python", "AWS", "Docker");
        assertThat(missingNamed(r, "AWS").importance()).isEqualTo("required");
        assertThat(missingNamed(r, "AWS").gapDetail()).isEqualTo("no cloud");
    }

    @Test
    void dropsUnknownSkillItems() {
        model(List.of(have("Rust", "strong", "systems")), List.of());

        AnalysisResponse r = service.analyze(request);

        assertThat(skillRequirements(r)).doesNotContain("Rust").containsExactlyInAnyOrder("Python", "AWS", "Docker");
        assertThat(r.have()).filteredOn(h -> h.requirement().equals("Python")).first()
                .extracting(HaveItem::strength, HaveItem::evidence).containsExactly("strong", "4 years of Django APIs");
    }

    @Test
    void computesMatchScore() {
        model(List.of(have("Python", "strong", "Django")),
                List.of(new MissingItem("AWS", "skill", "required", "high", "x"),
                        new MissingItem("Docker", "skill", "preferred", "medium", "y")));

        AnalysisResponse r = service.analyze(request);

        assertThat(r.matchScore()).isEqualTo(54);
        verify(analyses).save(any(Analysis.class));
    }

    @Test
    void experienceGapFromProfiles() {
        model(List.of(have("Python", "strong", "Django")), List.of());

        AnalysisResponse r = service.analyze(request);

        assertThat(r.experienceGap().requiredYears()).isEqualTo(5.0);
        assertThat(r.experienceGap().candidateYears()).isEqualTo(4.0);
        MissingItem exp = r.missing().stream().filter(m -> m.type().equals("experience")).findFirst().orElseThrow();
        assertThat(exp.requirement()).isEqualTo("5 years of experience");
        assertThat(exp.gapDetail()).isEqualTo("Requires 5 years; the CV shows 4 years");
        assertThat(exp.priority()).isEqualTo("high");
    }

    @Test
    void keepsModelExperienceItems() {
        model(List.of(have("Python", "strong", "Django"),
                new HaveItem("5+ years backend", "experience", "4 years", "partial")), List.of());

        AnalysisResponse r = service.analyze(request);

        assertThat(r.have()).extracting(HaveItem::requirement).contains("5+ years backend");
        assertThat(r.missing()).noneMatch(m -> m.type().equals("experience"));
    }

    @Test
    void responsibilitiesAreNotCountedAsExperienceRequirements() {
        model(List.of(new HaveItem("mentor junior engineers", "experience", "Mentored interns", "partial")),
                List.of(new MissingItem("own deployments", "experience", "required", "medium", "x")));

        AnalysisResponse r = service.analyze(request);

        assertThat(r.have()).extracting(HaveItem::requirement).doesNotContain("mentor junior engineers");
        assertThat(r.missing()).filteredOn(m -> m.type().equals("experience"))
                .extracting(MissingItem::requirement).containsExactly("5 years of experience");
    }

    @Test
    void fallsBackWhenLlmFails() {
        when(llm.callJson(any(), anyString(), any(), anyBoolean()))
                .thenThrow(new LlmException(LlmException.Kind.UNAVAILABLE, "down", 3));

        AnalysisResponse r = service.analyze(request);

        assertThat(r.meta().source()).isEqualTo("fallback");
        assertThat(r.meta().warnings().get(0)).startsWith("AI analysis unavailable");
        assertThat(r.have()).extracting(HaveItem::requirement).contains("Python");
        assertThat(r.summary()).isEqualTo("Rule-based comparison: matches 1 of 2 required skills.");
        assertThat(r.meta().warnings()).noneMatch(w -> w.contains("added by coverage check"));
    }

    @Test
    void experienceOutsideTheJobsFieldEarnsNoCredit() {
        jd = new JdProfile("Frontend Engineer", "mid", null, 2.0,
                List.of(new JdSkill("React", "framework", "required"), new JdSkill("TypeScript", "language", "required")),
                List.of(), List.of(), List.of());
        model(List.of(), List.of(new MissingItem("React", "skill", "required", "high", "x"),
                new MissingItem("TypeScript", "skill", "required", "high", "y")));

        AnalysisResponse r = service.analyze(request);

        // 4 years of Python backend work earn no experience credit for a frontend role: 100 * (0.10 * 1) = 10
        assertThat(r.matchScore()).isEqualTo(10);
    }

    @Test
    void experienceOutsideTheJobsFieldIsListedAsMissing() {
        jd = new JdProfile("Frontend Engineer", "mid", null, 2.0,
                List.of(new JdSkill("React", "framework", "required"), new JdSkill("TypeScript", "language", "required")),
                List.of(), List.of(), List.of());
        when(llm.callJson(any(), anyString(), any(), anyBoolean()))
                .thenThrow(new LlmException(LlmException.Kind.UNAVAILABLE, "down", 3));

        AnalysisResponse r = service.analyze(request);

        assertThat(r.have()).noneMatch(h -> h.type().equals("experience"));
        MissingItem experience = r.missing().stream().filter(m -> m.type().equals("experience")).findFirst().orElseThrow();
        assertThat(experience.requirement()).isEqualTo("2 years of experience");
        assertThat(experience.gapDetail()).isEqualTo("Requires 2 years in this field; the CV's 4 years are in other work");
    }

    @Test
    void jdWithNoSkillsStillAnalyzes() {
        jd = new JdProfile("Generalist", "unknown", null, null, List.of(), List.of(), List.of(), List.of());
        model(List.of(), List.of());

        AnalysisResponse r = service.analyze(request);

        assertThat(skillRequirements(r)).isEmpty();
        assertThat(r.meta().warnings()).contains("The job description contains no recognizable requirements");
        assertThat(r.matchScore()).isEqualTo(30);
    }

    @Test
    void blankSummaryGetsDefault() {
        when(llm.callJson(eq(Task.GAP_ANALYSIS), anyString(), eq(GapAnalysisOut.class), anyBoolean()))
                .thenReturn(new LlmResult<>(new GapAnalysisOut(" ", List.of(have("Python", "strong", "x")), List.of()),
                        Meta.llm(1, 10)));

        AnalysisResponse r = service.analyze(request);

        assertThat(r.summary()).isEqualTo("Matches 1 of 2 required skills.");
        assertThat(r.jdTitle()).isEqualTo("Senior Backend Engineer");
    }

    @Test
    void userMessageFollowsPrompt() {
        model(List.of(), List.of());

        service.analyze(new AnalysisRequest("doc_cv", "doc_jd", true));

        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(llm).callJson(eq(Task.GAP_ANALYSIS), user.capture(), eq(GapAnalysisOut.class), eq(true));
        assertThat(user.getValue()).startsWith("JOB REQUIREMENTS (JSON):\n")
                .contains("\n\nCANDIDATE PROFILE (JSON):\n")
                .contains("Deterministic pre-match (exact skill-name matches, may be incomplete): ")
                .contains("\"matched\":[\"Python\"]")
                .contains("\"missing\":[\"AWS\",\"Docker\"]");
    }

    @Test
    void extractionWarningsReachMeta() {
        when(extraction.ensureCv(any(), anyList())).thenAnswer(inv -> {
            List<String> warnings = inv.getArgument(1);
            warnings.add("Used rule-based extraction for cv.txt");
            return cv;
        });
        model(List.of(have("Python", "strong", "x")), List.of());

        AnalysisResponse r = service.analyze(request);

        assertThat(r.meta().warnings()).contains("Used rule-based extraction for cv.txt");
    }

    @Test
    void getReturnsStoredResponse() {
        model(List.of(have("Python", "strong", "Django")), List.of());
        AnalysisResponse created = service.analyze(request);
        ArgumentCaptor<Analysis> saved = ArgumentCaptor.forClass(Analysis.class);
        verify(analyses).save(saved.capture());
        assertThat(saved.getValue().getId()).isEqualTo(created.analysisId()).startsWith("ana_");
        assertThat(saved.getValue().getSource()).isEqualTo("llm");
        when(analyses.findById(created.analysisId())).thenReturn(Optional.of(saved.getValue()));

        assertThat(service.get(created.analysisId())).isEqualTo(created);
    }

    @Test
    void getUnknownIsNotFound() {
        when(analyses.findById("ana_x")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get("ana_x"))
                .isInstanceOf(ApiException.class)
                .hasMessage("Analysis not found: ana_x")
                .extracting("code").isEqualTo(ErrorCode.NOT_FOUND);
    }
}
