package com.codenova.backend.dto.recruiter;

import com.codenova.backend.dto.Meta;

import java.util.List;

/** Endpoints 11 and 12: ranked candidates, the skill matrix and the recommendation. */
public record EvaluationResponse(String evaluationId, String jdDocumentId, String jdTitle, List<RankedCandidate> ranking,
                                 List<MatrixRow> matrix, Recommendation recommendation, Meta meta) {
}
