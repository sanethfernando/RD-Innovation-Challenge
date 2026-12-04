package com.codenova.backend.service;

import com.codenova.backend.common.Ids;
import com.codenova.backend.common.JsonStore;
import com.codenova.backend.dto.Meta;
import com.codenova.backend.dto.applicant.AnalysisRequest;
import com.codenova.backend.dto.applicant.AnalysisResponse;
import com.codenova.backend.dto.applicant.ExperienceGap;
import com.codenova.backend.dto.applicant.HaveItem;
import com.codenova.backend.dto.applicant.MissingItem;
import com.codenova.backend.dto.profile.CvProfile;
import com.codenova.backend.dto.profile.JdProfile;
import com.codenova.backend.dto.profile.JdSkill;
import com.codenova.backend.entity.Analysis;
import com.codenova.backend.entity.Document;
import com.codenova.backend.entity.DocumentKind;
import com.codenova.backend.error.ApiException;
import com.codenova.backend.fallback.FallbackGap;
import com.codenova.backend.fallback.SkillDictionary;
import com.codenova.backend.llm.LlmException;
import com.codenova.backend.llm.LlmResult;
import com.codenova.backend.llm.LlmService;
import com.codenova.backend.llm.Task;
import com.codenova.backend.llm.output.GapAnalysisOut;
import com.codenova.backend.repository.AnalysisRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Compares a CV with a JD. The LLM writes the comparison; {@link #reconcile} then makes sure every
 * JD skill appears exactly once and that every claimed match is backed by the CV.
 */
@Service
public class GapAnalysisService {

    private static final String SKILL = "skill";
    private static final String EXPERIENCE = "experience";
    private static final Pattern YEARS = Pattern.compile("(?i)\\d.*\\b(years?|yrs?)\\b");

    private final DocumentService documents;
    private final ExtractionService extraction;
    private final LlmService llm;
    private final AnalysisRepository analyses;
    private final ScoringService scoring;
    private final FallbackGap fallbackGap;
    private final SkillMatcher matcher;
    private final SkillDictionary dictionary;
    private final JsonStore json;

    public GapAnalysisService(DocumentService documents, ExtractionService extraction, LlmService llm,
                              AnalysisRepository analyses, ScoringService scoring, FallbackGap fallbackGap,
                              SkillMatcher matcher, SkillDictionary dictionary, JsonStore json) {
        this.documents = documents;
        this.extraction = extraction;
        this.llm = llm;
        this.analyses = analyses;
        this.scoring = scoring;
        this.fallbackGap = fallbackGap;
        this.matcher = matcher;
        this.dictionary = dictionary;
        this.json = json;
    }

    public AnalysisResponse analyze(AnalysisRequest request) {
        Document cvDoc = documents.require(request.cvDocumentId(), DocumentKind.CV);
        Document jdDoc = documents.require(request.jdDocumentId(), DocumentKind.JD);
        List<String> warnings = new ArrayList<>();
        CvProfile cv = extraction.ensureCv(cvDoc, warnings);
        JdProfile jd = extraction.ensureJd(jdDoc, warnings);
        String cvText = cvDoc.getText();

        long started = System.nanoTime();
        GapAnalysisOut out;
        Meta meta;
        try {
            LlmResult<GapAnalysisOut> result = llm.callJson(Task.GAP_ANALYSIS, userMessage(cv, cvText, jd),
                    GapAnalysisOut.class, request.force());
            out = result.value();
            meta = result.meta();
        } catch (LlmException e) {
            out = fallbackGap.analyze(cv, cvText, jd);
            meta = Meta.fallback(e.attempts(), (System.nanoTime() - started) / 1_000_000, List.of(e.fallbackWarning()));
        }

        GapAnalysisOut result = reconcile(out, cv, cvText, jd, warnings);
        int score = matchScore(result, cv, cvText, jd);
        String summary = result.summary().isBlank() ? defaultSummary(result, jd) : result.summary();
        String id = Ids.newId("ana");
        AnalysisResponse response = new AnalysisResponse(id, cvDoc.getId(), jdDoc.getId(), title(jd), score, summary, result.have(), result.missing(),
                new ExperienceGap(jd.minYearsExperience(), cv.totalYearsExperience()), meta.withWarnings(warnings));
        String source = "cache".equals(meta.source()) ? "llm" : meta.source();
        analyses.save(new Analysis(id, cvDoc.getId(), jdDoc.getId(), score, json.write(response), source));
        return response;
    }

    public AnalysisResponse get(String analysisId) {
        return analyses.findById(analysisId)
                .map(a -> json.read(a.getResultJson(), AnalysisResponse.class))
                .orElseThrow(() -> ApiException.notFound("Analysis", analysisId));
    }

    GapAnalysisOut reconcile(GapAnalysisOut out, CvProfile cv, String cvText, JdProfile jd, List<String> warnings) {
        List<HaveItem> have = new ArrayList<>();
        List<MissingItem> missing = new ArrayList<>();
        int added = 0;
        int moved = 0;

        for (JdSkill skill : jd.skills()) {
            String key = dictionary.normalize(skill.name());
            Optional<HaveItem> claimed = firstSkillItem(out.have(), HaveItem::type, HaveItem::requirement, key);
            if (claimed.isPresent()) {
                if (matcher.has(cv, cvText, skill.name())) {
                    have.add(new HaveItem(skill.name(), SKILL, claimed.get().evidence(), claimed.get().strength()));
                } else {
                    missing.add(new MissingItem(skill.name(), SKILL, skill.importance(), FallbackGap.priorityFor(skill),
                            "No evidence of " + skill.name() + " in the CV"));
                    moved++;
                }
                continue;
            }
            Optional<MissingItem> gap = firstSkillItem(out.missing(), MissingItem::type, MissingItem::requirement, key);
            if (gap.isPresent()) {
                missing.add(new MissingItem(skill.name(), SKILL, skill.importance(), gap.get().priority(), gap.get().gapDetail()));
                continue;
            }
            if (matcher.has(cv, cvText, skill.name())) {
                have.add(fallbackGap.matched(cv, skill));
            } else {
                missing.add(fallbackGap.notFound(skill));
            }
            added++;
        }

        out.have().stream()
                .filter(item -> !SKILL.equals(item.type()) && isRequirement(item.type(), item.requirement()))
                .forEach(item -> have.add(new HaveItem(wholeNumbers(item.requirement()), item.type(),
                        item.evidence(), item.strength())));
        out.missing().stream()
                .filter(item -> !SKILL.equals(item.type()) && isRequirement(item.type(), item.requirement()))
                .forEach(item -> missing.add(new MissingItem(wholeNumbers(item.requirement()), item.type(),
                        item.importance(), item.priority(), wholeNumbers(item.gapDetail()))));
        addExperienceItem(cv, jd, scoring.inField(cv, cvText, jd), have, missing);

        if (added > 0) {
            warnings.add(added + " requirement(s) added by coverage check");
        }
        if (moved > 0) {
            warnings.add(moved + " claimed match(es) without CV evidence moved to missing");
        }
        if (jd.skills().isEmpty()) {
            warnings.add("The job description contains no recognizable requirements");
        }
        return new GapAnalysisOut(out.summary(), have, missing);
    }

    private <T> Optional<T> firstSkillItem(List<T> items, Function<T, String> type, Function<T, String> requirement,
                                           String key) {
        return items.stream()
                .filter(item -> SKILL.equals(type.apply(item)) && key.equals(dictionary.normalize(requirement.apply(item))))
                .findFirst();
    }

    /** Models sometimes list responsibilities as "experience"; only a number of years counts. */
    private static boolean isRequirement(String type, String requirement) {
        return !EXPERIENCE.equals(type) || YEARS.matcher(requirement).find();
    }

    /** "5.0 years" reads as "5 years". */
    private static String wholeNumbers(String text) {
        return text.replaceAll("(\\d+)\\.0\\b", "$1");
    }

    /** Years outside the job's field (see {@link ScoringService#inField}) do not meet the requirement. */
    private static void addExperienceItem(CvProfile cv, JdProfile jd, boolean inField, List<HaveItem> have,
                                          List<MissingItem> missing) {
        Double min = jd.minYearsExperience();
        boolean present = have.stream().anyMatch(i -> EXPERIENCE.equals(i.type()))
                || missing.stream().anyMatch(i -> EXPERIENCE.equals(i.type()));
        if (min == null || min <= 0 || present) {
            return;
        }
        String requirement = years(min) + " years of experience";
        Double candidate = cv.totalYearsExperience();
        if (candidate != null && !inField) {
            missing.add(new MissingItem(requirement, EXPERIENCE, "required", "high",
                    "Requires " + years(min) + " years in this field; the CV's " + years(candidate)
                            + " years are in other work"));
        } else if (candidate != null && candidate >= min) {
            have.add(new HaveItem(requirement, EXPERIENCE, "The CV shows " + years(candidate) + " years", "strong"));
        } else {
            String shows = candidate == null ? "no clear years" : years(candidate) + " years";
            missing.add(new MissingItem(requirement, EXPERIENCE, "required", "high",
                    "Requires " + years(min) + " years; the CV shows " + shows));
        }
    }

    private int matchScore(GapAnalysisOut result, CvProfile cv, String cvText, JdProfile jd) {
        double required = coverage(result, jd, "required");
        double preferred = coverage(result, jd, "preferred");
        double experience = scoring.inField(cv, cvText, jd)
                ? scoring.experienceFactor(cv.totalYearsExperience(), jd.minYearsExperience()) : 0;
        double education = scoring.educationFactor(!jd.educationRequirements().isEmpty(),
                result.have().stream().anyMatch(i -> "education".equals(i.type())));
        return (int) Math.round(scoring.score(required, preferred, experience, education));
    }

    private double coverage(GapAnalysisOut result, JdProfile jd, String importance) {
        List<JdSkill> skills = jd.skills().stream().filter(s -> importance.equals(s.importance())).toList();
        double sum = 0;
        for (JdSkill skill : skills) {
            String key = dictionary.normalize(skill.name());
            sum += firstSkillItem(result.have(), HaveItem::type, HaveItem::requirement, key)
                    .map(h -> "strong".equals(h.strength()) ? 1.0 : 0.5)
                    .orElse(0.0);
        }
        return sum / Math.max(1, skills.size());
    }

    private String defaultSummary(GapAnalysisOut result, JdProfile jd) {
        List<JdSkill> required = jd.skills().stream().filter(s -> "required".equals(s.importance())).toList();
        long matched = required.stream()
                .filter(s -> firstSkillItem(result.have(), HaveItem::type, HaveItem::requirement,
                        dictionary.normalize(s.name())).isPresent())
                .count();
        return "Matches " + matched + " of " + required.size() + " required skills.";
    }

    private String userMessage(CvProfile cv, String cvText, JdProfile jd) {
        List<String> matched = new ArrayList<>();
        List<String> notMatched = new ArrayList<>();
        for (JdSkill skill : jd.skills()) {
            (matcher.has(cv, cvText, skill.name()) ? matched : notMatched).add(skill.name());
        }
        Map<String, List<String>> prematch = new LinkedHashMap<>();
        prematch.put("matched", matched);
        prematch.put("missing", notMatched);
        return "JOB REQUIREMENTS (JSON):\n" + json.write(jd)
                + "\n\nCANDIDATE PROFILE (JSON):\n" + json.write(cv)
                + "\n\nDeterministic pre-match (exact skill-name matches, may be incomplete): " + json.write(prematch);
    }

    private static String title(JdProfile jd) {
        return jd.title() == null || jd.title().isBlank() ? "Untitled role" : jd.title();
    }

    /** "5" for 5.0, "2.5" for 2.5. */
    static String years(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }
}
