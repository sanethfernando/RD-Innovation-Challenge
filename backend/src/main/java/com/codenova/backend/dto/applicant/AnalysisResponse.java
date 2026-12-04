package com.codenova.backend.dto.applicant;

import com.codenova.backend.dto.Meta;

import java.util.List;

/** Endpoints 7 and 8: a CV compared against a JD. */
public record AnalysisResponse(String analysisId, String cvDocumentId, String jdDocumentId, String jdTitle, int matchScore, String summary,
                               List<HaveItem> have, List<MissingItem> missing, ExperienceGap experienceGap, Meta meta) {

    public AnalysisResponse {
        have = have == null ? List.of() : List.copyOf(have);
        missing = missing == null ? List.of() : List.copyOf(missing);
    }
}
