package com.codenova.backend.controller;

import com.codenova.backend.dto.Meta;
import com.codenova.backend.dto.recruiter.EvaluationRequest;
import com.codenova.backend.dto.recruiter.EvaluationResponse;
import com.codenova.backend.dto.recruiter.GraphLink;
import com.codenova.backend.dto.recruiter.GraphNode;
import com.codenova.backend.dto.recruiter.GraphResponse;
import com.codenova.backend.dto.recruiter.GraphStats;
import com.codenova.backend.dto.recruiter.MatrixRow;
import com.codenova.backend.dto.recruiter.RankedCandidate;
import com.codenova.backend.dto.recruiter.Recommendation;
import com.codenova.backend.service.EvaluationService;
import com.codenova.backend.service.GraphService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(RecruiterController.class)
class RecruiterControllerTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    EvaluationService evaluations;

    @MockitoBean
    GraphService graphs;

    @MockitoBean
    com.codenova.backend.auth.AuthService auth;

    @MockitoBean
    com.codenova.backend.auth.HistoryService history;

    private static EvaluationResponse response() {
        Map<String, Boolean> has = new LinkedHashMap<>();
        has.put("doc_a", true);
        has.put("doc_b", false);
        return new EvaluationResponse("eva_1", "doc_jd", "Senior Backend Engineer",
                List.of(new RankedCandidate(1, "doc_a", "Candidate A", 82, 80.5, 85, 3, 3, 6.0, List.of("Python"),
                        List.of(), List.of("Strong"), List.of("Weak"), "Good")),
                List.of(new MatrixRow("Python", "required", false, has)),
                new Recommendation("doc_a", "Candidate A", 82, "Best", "doc_b", List.of("B scores lower"), List.of("Weak")),
                Meta.llm(1, 4000));
    }

    @Test
    void createReturns201() throws Exception {
        when(evaluations.evaluate(new EvaluationRequest("doc_j", List.of("doc_a", "doc_b")))).thenReturn(response());

        mvc.perform(post("/api/recruiter/evaluations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdDocumentId\":\"doc_j\",\"cvDocumentIds\":[\"doc_a\",\"doc_b\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.evaluationId").value("eva_1"))
                .andExpect(jsonPath("$.jdTitle").value("Senior Backend Engineer"))
                .andExpect(jsonPath("$.ranking[0].rank").value(1))
                .andExpect(jsonPath("$.ranking[0].llmScore").value(85))
                .andExpect(jsonPath("$.matrix[0].has.doc_a").value(true))
                .andExpect(jsonPath("$.recommendation.whyNotRunnerUp[0]").value("B scores lower"))
                .andExpect(jsonPath("$.meta.source").value("llm"));
    }

    @Test
    void oneCvIs400() throws Exception {
        mvc.perform(post("/api/recruiter/evaluations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdDocumentId\":\"doc_j\",\"cvDocumentIds\":[\"doc_a\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void elevenCvsIs400() throws Exception {
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < 11; i++) {
            ids.append(i == 0 ? "" : ",").append("\"doc_").append(i).append('"');
        }
        mvc.perform(post("/api/recruiter/evaluations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdDocumentId\":\"doc_j\",\"cvDocumentIds\":[" + ids + "]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void missingCvListIs400() throws Exception {
        mvc.perform(post("/api/recruiter/evaluations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdDocumentId\":\"doc_j\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void blankCvIdIs400() throws Exception {
        mvc.perform(post("/api/recruiter/evaluations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdDocumentId\":\"doc_j\",\"cvDocumentIds\":[\"doc_a\",\" \"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void getReturns200() throws Exception {
        when(evaluations.get("eva_1")).thenReturn(response());

        mvc.perform(get("/api/recruiter/evaluations/eva_1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evaluationId").value("eva_1"));
    }

    private static GraphResponse graph() {
        return new GraphResponse(
                List.of(new GraphNode("job", "job", "Senior Backend Engineer", null, null, null, null),
                        new GraphNode("skill:aws", "skill", "AWS", "required", "gap", List.of(), "Cloud & DevOps")),
                List.of(new GraphLink("job", "skill:aws", "requires")),
                new GraphStats(1, 1, 1, 1, 0), Meta.llm(1, 2000));
    }

    @Test
    void buildGraphReturns201() throws Exception {
        when(graphs.build("eva_1")).thenReturn(graph());

        mvc.perform(post("/api/recruiter/evaluations/eva_1/graph"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.nodes[1].id").value("skill:aws"))
                .andExpect(jsonPath("$.nodes[1].status").value("gap"))
                .andExpect(jsonPath("$.links[0].type").value("requires"))
                .andExpect(jsonPath("$.stats.skills").value(1))
                .andExpect(jsonPath("$.meta.source").value("llm"));
    }

    @Test
    void getGraphReturns200() throws Exception {
        when(graphs.get("eva_1")).thenReturn(graph());

        mvc.perform(get("/api/recruiter/evaluations/eva_1/graph"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nodes[0].id").value("job"))
                .andExpect(jsonPath("$.stats.gaps").value(1));
    }
}
