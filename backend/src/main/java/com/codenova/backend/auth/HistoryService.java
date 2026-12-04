package com.codenova.backend.auth;

import com.codenova.backend.common.Ids;
import com.codenova.backend.dto.applicant.AnalysisResponse;
import com.codenova.backend.dto.auth.AuthUser;
import com.codenova.backend.dto.auth.HistoryEntry;
import com.codenova.backend.dto.recruiter.EvaluationResponse;
import com.codenova.backend.entity.HistoryItem;
import com.codenova.backend.repository.HistoryItemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.List;
import java.util.Optional;

/** Remembers what a logged-in user created. Saving history never fails the request it belongs to. */
@Service
public class HistoryService {

    private static final Logger log = LoggerFactory.getLogger(HistoryService.class);

    private final HistoryItemRepository history;
    private final Clock clock;

    public HistoryService(HistoryItemRepository history, Clock clock) {
        this.history = history;
        this.clock = clock;
    }

    public void recordAnalysis(Optional<AuthUser> user, AnalysisResponse analysis) {
        user.ifPresent(u -> save(u, "analysis", analysis.analysisId(), analysis.jdTitle(), "Gap analysis",
                analysis.matchScore()));
    }

    public void recordEvaluation(Optional<AuthUser> user, EvaluationResponse evaluation) {
        user.ifPresent(u -> save(u, "evaluation", evaluation.evaluationId(), evaluation.jdTitle(),
                evaluation.ranking().size() + " candidates · recommended: " + evaluation.recommendation().name(),
                evaluation.recommendation().finalScore()));
    }

    public List<HistoryEntry> list(AuthUser user) {
        return history.findTop50ByUserIdOrderByCreatedAtDesc(user.id()).stream()
                .map(h -> new HistoryEntry(h.getKind(), h.getItemId(), h.getTitle(), h.getDetail(), h.getScore(),
                        h.getCreatedAt().toString()))
                .toList();
    }

    private void save(AuthUser user, String kind, String itemId, String title, String detail, int score) {
        try {
            history.save(new HistoryItem(Ids.newId("his"), user.id(), kind, itemId, clip(title), clip(detail), score,
                    clock.instant()));
        } catch (RuntimeException e) {
            log.warn("Could not save history item for {} {} ({})", kind, itemId, e.getClass().getSimpleName());
        }
    }

    private static String clip(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 300 ? text : text.substring(0, 300);
    }
}
