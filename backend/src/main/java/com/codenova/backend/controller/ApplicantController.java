package com.codenova.backend.controller;

import com.codenova.backend.auth.AuthService;
import com.codenova.backend.auth.HistoryService;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.RequestHeader;

import com.codenova.backend.dto.applicant.AnalysisRequest;
import com.codenova.backend.dto.applicant.AnalysisResponse;
import com.codenova.backend.dto.applicant.RoadmapRequest;
import com.codenova.backend.dto.applicant.RoadmapResponse;
import com.codenova.backend.service.GapAnalysisService;
import com.codenova.backend.service.RoadmapService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/applicant/analyses")
public class ApplicantController {

    private final GapAnalysisService analyses;
    private final RoadmapService roadmaps;

    private final AuthService auth;
    private final HistoryService history;

    public ApplicantController(GapAnalysisService analyses, RoadmapService roadmaps, AuthService auth, HistoryService history) {
        this.analyses = analyses;
        this.roadmaps = roadmaps;
        this.auth = auth;
        this.history = history;
    }

    @PostMapping
    public ResponseEntity<AnalysisResponse> analyze(@Valid @RequestBody AnalysisRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        // Logging in is optional; a logged-in user also gets the result in their history.
        AnalysisResponse response = analyses.analyze(request);
        history.recordAnalysis(auth.currentUser(authorization), response);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/{id}")
    public AnalysisResponse get(@PathVariable String id) {
        return analyses.get(id);
    }

    @PostMapping("/{id}/roadmaps")
    public ResponseEntity<RoadmapResponse> createRoadmap(@PathVariable String id, @Valid @RequestBody RoadmapRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(roadmaps.create(id, request));
    }

    @GetMapping("/{id}/roadmaps")
    public List<RoadmapResponse> roadmaps(@PathVariable String id) {
        return roadmaps.list(id);
    }
}
