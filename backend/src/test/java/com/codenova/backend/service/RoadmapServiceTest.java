package com.codenova.backend.service;

import com.codenova.backend.common.JsonStore;
import com.codenova.backend.dto.Meta;
import com.codenova.backend.dto.applicant.AnalysisResponse;
import com.codenova.backend.dto.applicant.ExperienceGap;
import com.codenova.backend.dto.applicant.HaveItem;
import com.codenova.backend.dto.applicant.MissingItem;
import com.codenova.backend.dto.applicant.Phase;
import com.codenova.backend.dto.applicant.Resource;
import com.codenova.backend.dto.applicant.RoadmapRequest;
import com.codenova.backend.dto.applicant.RoadmapResponse;
import com.codenova.backend.entity.Roadmap;
import com.codenova.backend.error.ApiException;
import com.codenova.backend.fallback.FallbackRoadmap;
import com.codenova.backend.llm.LlmException;
import com.codenova.backend.llm.LlmResult;
import com.codenova.backend.llm.LlmService;
import com.codenova.backend.llm.Task;
import com.codenova.backend.llm.output.RoadmapOut;
import com.codenova.backend.repository.RoadmapRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoadmapServiceTest {

    private GapAnalysisService analyses;
    private LlmService llm;
    private RoadmapRepository roadmaps;
    private final JsonStore json = new JsonStore(JsonMapper.builder().build());
    private RoadmapService service;

    private final RoadmapRequest threeMonths = new RoadmapRequest(3, "months", 10);

    @BeforeEach
    void setUp() {
        analyses = mock(GapAnalysisService.class);
        llm = mock(LlmService.class);
        roadmaps = mock(RoadmapRepository.class);
        service = new RoadmapService(analyses, llm, roadmaps, new RoadmapSlots(), new FallbackRoadmap(), json);
        when(analyses.get("ana_1")).thenReturn(new AnalysisResponse("ana_1", "doc_cv", "doc_jd", "Senior Backend Engineer", 60,
                "Strong Python, no cloud.",
                List.of(new HaveItem("Python", "skill", "Django", "strong")),
                List.of(new MissingItem("Kafka", "skill", "preferred", "low", "none"),
                        new MissingItem("Docker", "skill", "preferred", "medium", "none"),
                        new MissingItem("AWS", "skill", "required", "high", "none")),
                new ExperienceGap(5.0, 4.0), Meta.llm(1, 100)));
    }

    private static Phase phase(int slot, int start, int end, List<String> focus, List<String> activities) {
        return new Phase(slot, start, end, "Phase " + slot, focus, List.of("Objective"), activities,
                List.of(new Resource("AWS Skill Builder", "course")), "Milestone");
    }

    private void model(List<Phase> phases) {
        when(llm.callJson(eq(Task.ROADMAP), anyString(), eq(RoadmapOut.class), eq(false)))
                .thenReturn(new LlmResult<>(new RoadmapOut(phases, "Job ready"), Meta.llm(1, 2000)));
    }

    @Test
    void fillsMissingPhases() {
        model(List.of(phase(1, 1, 2, List.of("AWS"), List.of("Do")), phase(2, 3, 4, List.of("Docker"), List.of("Do"))));

        RoadmapResponse r = service.create("ana_1", threeMonths);

        assertThat(r.phases()).hasSize(6);
        assertThat(r.timeframeWeeks()).isEqualTo(12);
        assertThat(r.timeframeLabel()).isEqualTo("3 months");
        assertThat(r.meta().source()).isEqualTo("llm");
        assertThat(r.meta().warnings()).contains("4 phase(s) filled from template");
        assertThat(r.phases().get(5).title()).isEqualTo("Capstone project and CV update");
    }

    @Test
    void dropsExtraPhases() {
        model(List.of(phase(1, 1, 1, List.of("AWS"), List.of("Do")), phase(2, 2, 2, List.of("AWS"), List.of("Do")),
                phase(3, 3, 3, List.of("AWS"), List.of("Do"))));

        RoadmapResponse r = service.create("ana_1", new RoadmapRequest(2, "weeks", 5));

        assertThat(r.phases()).hasSize(2);
        assertThat(r.meta().warnings()).isEmpty();
    }

    @Test
    void forcesSlotWeeks() {
        model(List.of(phase(9, 5, 9, List.of("AWS"), List.of("Do"))));

        Phase first = service.create("ana_1", threeMonths).phases().get(0);

        assertThat(first.slot()).isEqualTo(1);
        assertThat(first.startWeek()).isEqualTo(1);
        assertThat(first.endWeek()).isEqualTo(2);
    }

    @Test
    void stripsUrls() {
        model(List.of(new Phase(1, 1, 2, "Learn AWS at https://aws.example/start", List.of("AWS"), List.of("Objective"),
                List.of("See https://x.example/y for docs", "https://only.example"),
                List.of(new Resource("https://docs.example", "documentation"), new Resource("AWS docs http://a.example", "book")),
                "Deploy")));

        Phase first = service.create("ana_1", threeMonths).phases().get(0);

        assertThat(first.activities()).containsExactly("See for docs");
        assertThat(first.title()).isEqualTo("Learn AWS at");
        assertThat(first.resources()).extracting(Resource::name).containsExactly("AWS docs");
    }

    @Test
    void capsFocusSkills() {
        model(List.of(phase(1, 1, 2, List.of("A", "B", "C", "D", "E"), List.of("Do"))));

        Phase first = service.create("ana_1", threeMonths).phases().get(0);

        assertThat(first.focusSkills()).containsExactly("A", "B", "C");
    }

    @Test
    void capsResources() {
        Resource r = new Resource("Book", "book");
        model(List.of(new Phase(1, 1, 2, "T", List.of("AWS"), List.of("O"), List.of("A"), List.of(r, r, r, r, r), "M")));

        assertThat(service.create("ana_1", threeMonths).phases().get(0).resources()).hasSize(3);
    }

    @Test
    void defaultsHours() {
        model(List.of());

        RoadmapResponse r = service.create("ana_1", new RoadmapRequest(3, "months", null));

        assertThat(r.hoursPerWeek()).isEqualTo(10);
    }

    @Test
    void blankFinalOutcomeUsesTemplate() {
        when(llm.callJson(eq(Task.ROADMAP), anyString(), eq(RoadmapOut.class), eq(false)))
                .thenReturn(new LlmResult<>(new RoadmapOut(List.of(), " "), Meta.llm(1, 2000)));

        RoadmapResponse r = service.create("ana_1", threeMonths);

        assertThat(r.finalOutcome()).startsWith("Ready to apply for Senior Backend Engineer");
    }

    @Test
    void fallsBackWhenLlmFails() {
        when(llm.callJson(any(), anyString(), any(), anyBoolean()))
                .thenThrow(new LlmException(LlmException.Kind.INVALID_OUTPUT, "bad", 3));

        RoadmapResponse r = service.create("ana_1", threeMonths);

        assertThat(r.meta().source()).isEqualTo("fallback");
        assertThat(r.meta().attempts()).isEqualTo(3);
        assertThat(r.phases()).hasSize(6);
        assertThat(r.meta().warnings()).noneMatch(w -> w.contains("filled from template"));
    }

    @Test
    void userMessageFollowsPromptWithOrderedGaps() {
        model(List.of());

        service.create("ana_1", threeMonths);

        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(llm).callJson(eq(Task.ROADMAP), user.capture(), eq(RoadmapOut.class), eq(false));
        String message = user.getValue();
        assertThat(message).startsWith("TIMEFRAME: 12 weeks, about 10 hours per week.\n")
                .contains("SLOTS: [{\"slot\":1,\"startWeek\":1,\"endWeek\":2},")
                .contains("CANDIDATE SUMMARY: Strong Python, no cloud.; existing skills: Python")
                .endsWith("TARGET ROLE: Senior Backend Engineer");
        assertThat(message.indexOf("\"AWS\"")).isLessThan(message.indexOf("\"Docker\""));
        assertThat(message.indexOf("\"Docker\"")).isLessThan(message.indexOf("\"Kafka\""));
    }

    @Test
    void savesRoadmapAndListsNewestFirst() {
        model(List.of());
        RoadmapResponse first = service.create("ana_1", threeMonths);
        RoadmapResponse second = service.create("ana_1", new RoadmapRequest(4, "weeks", 5));
        ArgumentCaptor<Roadmap> saved = ArgumentCaptor.forClass(Roadmap.class);
        verify(roadmaps, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues().get(0).getId()).isEqualTo(first.roadmapId()).startsWith("rdm_");
        assertThat(saved.getAllValues().get(0).getTimeframeWeeks()).isEqualTo(12);
        when(roadmaps.findByAnalysisIdOrderByCreatedAtDesc("ana_1"))
                .thenReturn(List.of(saved.getAllValues().get(1), saved.getAllValues().get(0)));

        List<RoadmapResponse> list = service.list("ana_1");

        assertThat(list).containsExactly(second, first);
    }

    @Test
    void listUnknownAnalysisIs404() {
        when(analyses.get("ana_x")).thenThrow(ApiException.notFound("Analysis", "ana_x"));

        assertThatThrownBy(() -> service.list("ana_x")).isInstanceOf(ApiException.class)
                .hasMessage("Analysis not found: ana_x");
    }
}
