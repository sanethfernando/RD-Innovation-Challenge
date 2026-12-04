package com.codenova.backend.service;

import com.codenova.backend.common.JsonStore;
import com.codenova.backend.dto.Meta;
import com.codenova.backend.dto.profile.CvProfile;
import com.codenova.backend.dto.profile.CvSkill;
import com.codenova.backend.dto.profile.Education;
import com.codenova.backend.dto.profile.Experience;
import com.codenova.backend.dto.profile.JdProfile;
import com.codenova.backend.dto.profile.JdSkill;
import com.codenova.backend.dto.recruiter.EvaluationResponse;
import com.codenova.backend.dto.recruiter.GraphLink;
import com.codenova.backend.dto.recruiter.GraphNode;
import com.codenova.backend.dto.recruiter.GraphResponse;
import com.codenova.backend.dto.recruiter.RankedCandidate;
import com.codenova.backend.entity.Document;
import com.codenova.backend.entity.DocumentKind;
import com.codenova.backend.entity.Evaluation;
import com.codenova.backend.error.ApiException;
import com.codenova.backend.error.ErrorCode;
import com.codenova.backend.fallback.SkillDictionary;
import com.codenova.backend.llm.LlmException;
import com.codenova.backend.llm.LlmResult;
import com.codenova.backend.llm.LlmService;
import com.codenova.backend.llm.Task;
import com.codenova.backend.llm.output.DomainGroup;
import com.codenova.backend.llm.output.Relation;
import com.codenova.backend.llm.output.RelationsOut;
import com.codenova.backend.repository.EvaluationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GraphServiceTest {

    private static final Set<String> RELATION_TYPES = Set.of("prerequisite_of", "related_to", "alternative_to", "part_of");

    private EvaluationService evaluationService;
    private EvaluationRepository evaluations;
    private DocumentService documents;
    private ExtractionService extraction;
    private LlmService llm;
    private final SkillDictionary dictionary = new SkillDictionary();
    private final JsonStore json = new JsonStore(JsonMapper.builder().build());
    private final Evaluation entity = new Evaluation("eva_1", "doc_j", "{}", "llm");
    private GraphService service;

    private JdProfile jd = jd(new JdSkill("Python", "language", "required"), new JdSkill("Java", "language", "required"),
            new JdSkill("AWS", "cloud", "required"), new JdSkill("Docker", "tool", "preferred"));

    private static JdProfile jd(JdSkill... skills) {
        return new JdProfile("Senior Backend Engineer", "senior", "Backend Engineering", 5.0, List.of(skills),
                List.of(), List.of(), List.of());
    }

    private static CvProfile cv(String name, double years, String... skills) {
        return new CvProfile(name, null, years,
                Arrays.stream(skills).map(s -> new CvSkill(s, "other", null, "")).toList(),
                List.of(new Experience("Engineer", "Acme", null, null, List.of())),
                List.of(new Education("BSc", "CS", null, null)), List.of(), "");
    }

    private static RankedCandidate ranked(int rank, String id, String name) {
        return new RankedCandidate(rank, id, name, 90 - rank * 10, 80.0, 80, 1, 3, 4.0, List.of(), List.of(),
                List.of(), List.of(), "");
    }

    @BeforeEach
    void setUp() {
        evaluationService = mock(EvaluationService.class);
        evaluations = mock(EvaluationRepository.class);
        documents = mock(DocumentService.class);
        extraction = mock(ExtractionService.class);
        llm = mock(LlmService.class);
        service = new GraphService(evaluationService, evaluations, documents, extraction, llm,
                new SkillMatcher(dictionary), dictionary, json);

        when(evaluationService.get("eva_1")).thenReturn(new EvaluationResponse("eva_1", "doc_jd", "Senior Backend Engineer",
                List.of(ranked(1, "doc_a", "Candidate A"), ranked(2, "doc_b", "Candidate B"),
                        ranked(3, "doc_c", "Candidate C")),
                List.of(), null, Meta.llm(1, 3000)));
        when(evaluations.findById("eva_1")).thenReturn(Optional.of(entity));
        Document jdDoc = new Document("doc_j", DocumentKind.JD, null, "Senior Backend Engineer job", "hj");
        when(documents.require("doc_j", DocumentKind.JD)).thenReturn(jdDoc);
        when(extraction.ensureJd(eq(jdDoc), anyList())).thenAnswer(inv -> jd);
        candidate("doc_a", cv("Candidate A", 6, "Python", "Java", "AWS", "Docker"));
        candidate("doc_b", cv("Candidate B", 4, "Python", "Java"));
        candidate("doc_c", cv("Candidate C", 2, "Python", "Excel"));
        model(List.of(new DomainGroup("Programming Languages", List.of("Python", "Java")),
                        new DomainGroup("Cloud & DevOps", List.of("AWS", "Docker")),
                        new DomainGroup("Business Tools", List.of("Excel"))),
                List.of(new Relation("Java", "Python", "related_to")));
    }

    private void candidate(String id, CvProfile profile) {
        Document doc = new Document(id, DocumentKind.CV, id + ".pdf", "Profile text.", "h" + id);
        when(documents.require(id, DocumentKind.CV)).thenReturn(doc);
        when(extraction.ensureCv(eq(doc), anyList())).thenReturn(profile);
    }

    private void model(List<DomainGroup> domains, List<Relation> relations) {
        when(llm.callJson(eq(Task.SKILL_RELATIONS), anyString(), eq(RelationsOut.class), eq(false)))
                .thenReturn(new LlmResult<>(new RelationsOut(domains, relations), Meta.llm(1, 2000)));
    }

    private static GraphNode skill(GraphResponse g, String label) {
        return g.nodes().stream().filter(n -> n.type().equals("skill") && n.label().equals(label))
                .findFirst().orElseThrow(() -> new AssertionError("no skill node " + label));
    }

    private static List<GraphNode> ofType(GraphResponse g, String type) {
        return g.nodes().stream().filter(n -> n.type().equals(type)).toList();
    }

    private static List<GraphLink> skillToSkill(GraphResponse g) {
        return g.links().stream().filter(l -> RELATION_TYPES.contains(l.type())).toList();
    }

    @Test
    void nodeTypes() {
        GraphResponse g = service.build("eva_1");

        assertThat(ofType(g, "job")).singleElement().satisfies(n -> {
            assertThat(n.id()).isEqualTo("job");
            assertThat(n.label()).isEqualTo("Senior Backend Engineer");
        });
        assertThat(ofType(g, "candidate")).extracting(GraphNode::id).containsExactly("cand:doc_a", "cand:doc_b", "cand:doc_c");
        assertThat(ofType(g, "candidate")).extracting(GraphNode::label).containsExactly("Candidate A", "Candidate B", "Candidate C");
        assertThat(ofType(g, "domain")).isNotEmpty();
        assertThat(ofType(g, "skill")).extracting(GraphNode::label).contains("Python", "Java", "AWS", "Docker");
        assertThat(g.meta().source()).isEqualTo("llm");
    }

    @Test
    void skillStatuses() {
        jd = jd(new JdSkill("Python", "language", "required"), new JdSkill("Java", "language", "required"),
                new JdSkill("AWS", "cloud", "required"), new JdSkill("Docker", "tool", "preferred"),
                new JdSkill("Kubernetes", "tool", "required"));

        GraphResponse g = service.build("eva_1");

        assertThat(skill(g, "AWS").status()).isEqualTo("covered");
        assertThat(skill(g, "AWS").heldBy()).containsExactly("doc_a");
        assertThat(skill(g, "Kubernetes").status()).isEqualTo("gap");
        assertThat(skill(g, "Kubernetes").heldBy()).isEmpty();
        assertThat(skill(g, "Kubernetes").importance()).isEqualTo("required");
        assertThat(skill(g, "Docker").importance()).isEqualTo("preferred");
        assertThat(skill(g, "Excel").status()).isEqualTo("extra");
        assertThat(skill(g, "Excel").importance()).isNull();
        assertThat(skill(g, "Excel").heldBy()).containsExactly("doc_c");
        assertThat(skill(g, "Python").heldBy()).containsExactly("doc_a", "doc_b", "doc_c");
    }

    @Test
    void statsCountTheGraph() {
        jd = jd(new JdSkill("Python", "language", "required"), new JdSkill("Java", "language", "required"),
                new JdSkill("AWS", "cloud", "required"), new JdSkill("Docker", "tool", "preferred"),
                new JdSkill("Kubernetes", "tool", "required"));

        GraphResponse g = service.build("eva_1");

        assertThat(g.stats().skills()).isEqualTo(6);
        assertThat(g.stats().required()).isEqualTo(4);
        assertThat(g.stats().gaps()).isEqualTo(1);
        assertThat(g.stats().domains()).isEqualTo(ofType(g, "domain").size());
        assertThat(g.stats().relations()).isEqualTo(1);
    }

    @Test
    void linksFollowTheContract() {
        GraphResponse g = service.build("eva_1");

        assertThat(g.links()).contains(
                new GraphLink("job", "skill:aws", "requires"),
                new GraphLink("cand:doc_c", "skill:excel", "has"),
                new GraphLink("skill:aws", "domain:cloud-devops", "in_domain"),
                new GraphLink("skill:java", "skill:python", "related_to"));
        assertThat(g.links()).doesNotContain(new GraphLink("job", "skill:excel", "requires"));
        assertThat(skill(g, "Docker").domain()).isEqualTo("Cloud & DevOps");
    }

    @Test
    void idsAreSlugs() {
        candidate("doc_c", cv("Candidate C", 2, "Python", "C#", "Node.js"));

        GraphResponse g = service.build("eva_1");

        assertThat(skill(g, "C#").id()).isEqualTo("skill:c#");
        assertThat(skill(g, "Node.js").id()).isEqualTo("skill:node-js");
        assertThat(ofType(g, "domain")).extracting(GraphNode::id).contains("domain:programming-languages");
    }

    @Test
    void dropsBadRelations() {
        candidate("doc_b", cv("Candidate B", 4, "Python", "Java", "Django"));
        model(List.of(new DomainGroup("Programming Languages", List.of("Python", "Java", "Django"))),
                List.of(new Relation("Python", "Django", "related_to"),
                        new Relation("python", "DJANGO", "Related_To"),
                        new Relation("Python", "Python", "related_to"),
                        new Relation("Python", "Cobol", "related_to"),
                        new Relation("Java", "AWS", "friend_of"),
                        new Relation(null, "Java", "related_to")));

        GraphResponse g = service.build("eva_1");

        assertThat(skillToSkill(g)).containsExactly(new GraphLink("skill:python", "skill:django", "related_to"));
        assertThat(g.stats().relations()).isEqualTo(1);
    }

    @Test
    void relationsAreCappedAtEighty() {
        List<String> extras = IntStream.rangeClosed(1, 40).mapToObj(i -> "Tool " + i).toList();
        List<String> skills = new ArrayList<>(List.of("Python"));
        skills.addAll(extras);
        candidate("doc_c", cv("Candidate C", 2, skills.toArray(String[]::new)));
        List<Relation> relations = new ArrayList<>();
        for (String e : extras) {
            relations.add(new Relation("Python", e, "related_to"));
            relations.add(new Relation(e, "Python", "prerequisite_of"));
            relations.add(new Relation("Java", e, "part_of"));
        }
        model(List.of(), relations);

        GraphResponse g = service.build("eva_1");

        assertThat(skillToSkill(g)).hasSize(80);
        assertThat(g.stats().relations()).isEqualTo(80);
    }

    @Test
    void unassignedSkillsGetDictionaryDomain() {
        model(List.of(new DomainGroup("Languages", List.of("Python", "Java")),
                        new DomainGroup("Cloud", List.of("AWS")),
                        new DomainGroup("Tools", List.of("Excel"))),
                List.of());

        GraphResponse g = service.build("eva_1");

        assertThat(skill(g, "Docker").domain()).isEqualTo("Cloud & DevOps");
        assertThat(skill(g, "AWS").domain()).isEqualTo("Cloud");
        assertThat(ofType(g, "domain")).extracting(GraphNode::label).contains("Cloud & DevOps", "Cloud");
    }

    @Test
    void firstGroupWinsAndEmptyDomainsAreDropped() {
        model(List.of(new DomainGroup("Languages", List.of("Python", "Java")),
                        new DomainGroup("Backend", List.of("python")),
                        new DomainGroup("Cloud & DevOps", List.of("AWS", "Docker", "Excel")),
                        new DomainGroup("Nothing Here", List.of("Cobol"))),
                List.of());

        GraphResponse g = service.build("eva_1");

        assertThat(skill(g, "Python").domain()).isEqualTo("Languages");
        assertThat(ofType(g, "domain")).extracting(GraphNode::label).containsExactly("Languages", "Cloud & DevOps");
    }

    @Test
    void linksPointToExistingNodes() {
        GraphResponse g = service.build("eva_1");

        Set<String> ids = g.nodes().stream().map(GraphNode::id).collect(Collectors.toSet());
        assertThat(ids).hasSize(g.nodes().size());
        assertThat(g.links()).allSatisfy(l -> {
            assertThat(ids).contains(l.source());
            assertThat(ids).contains(l.target());
        });
    }

    @Test
    void promptListsDomainAndSkillLabels() {
        service.build("eva_1");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).callJson(eq(Task.SKILL_RELATIONS), prompt.capture(), eq(RelationsOut.class), eq(false));
        assertThat(prompt.getValue()).isEqualTo(
                "JOB DOMAIN: Backend Engineering\nSKILLS: [\"Python\",\"Java\",\"AWS\",\"Docker\",\"Excel\"]");
    }

    @Test
    void promptUsesTitleWhenDomainIsMissing() {
        jd = new JdProfile("Senior Backend Engineer", "senior", null, 5.0,
                List.of(new JdSkill("Python", "language", "required")), List.of(), List.of(), List.of());

        service.build("eva_1");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).callJson(eq(Task.SKILL_RELATIONS), prompt.capture(), eq(RelationsOut.class), eq(false));
        assertThat(prompt.getValue()).startsWith("JOB DOMAIN: Senior Backend Engineer\nSKILLS: ");
    }

    @Test
    void skillsAreCappedAtSixtyKeepingJdSkillsFirst() {
        List<String> many = IntStream.rangeClosed(1, 70).mapToObj(i -> String.format("Tool %02d", i)).toList();
        candidate("doc_b", cv("Candidate B", 4, "Python", "Java", "Tool 70"));
        candidate("doc_c", cv("Candidate C", 2, many.toArray(String[]::new)));

        GraphResponse g = service.build("eva_1");

        List<String> labels = ofType(g, "skill").stream().map(GraphNode::label).toList();
        assertThat(labels).hasSize(60);
        assertThat(labels.subList(0, 5)).containsExactly("Python", "Java", "AWS", "Docker", "Tool 70");
        assertThat(labels.get(5)).isEqualTo("Tool 01");
        assertThat(labels).doesNotContain("Tool 69");
    }

    @Test
    void sameSkillFromSeveralCandidatesIsOneNode() {
        candidate("doc_b", cv("Candidate B", 4, "Python", "Java", "postgres"));
        candidate("doc_c", cv("Candidate C", 2, "Python", "PostgreSQL"));

        GraphResponse g = service.build("eva_1");

        GraphNode pg = skill(g, "postgres");
        assertThat(pg.heldBy()).containsExactly("doc_b", "doc_c");
        assertThat(ofType(g, "skill")).extracting(GraphNode::label).doesNotContain("PostgreSQL");
    }

    @Test
    void fallsBackToDictionaryDomains() {
        when(llm.callJson(any(), anyString(), any(), eq(false)))
                .thenThrow(new LlmException(LlmException.Kind.UNAVAILABLE, "down", 3));

        GraphResponse g = service.build("eva_1");

        assertThat(g.meta().source()).isEqualTo("fallback");
        assertThat(g.meta().warnings()).isNotEmpty();
        assertThat(ofType(g, "skill")).allSatisfy(n -> assertThat(n.domain()).isEqualTo(dictionary.domainOf(n.label())));
        assertThat(skillToSkill(g)).isEmpty();
        assertThat(g.stats().relations()).isZero();
    }

    @Test
    void noSkillsSkipsTheModel() {
        jd = new JdProfile("Generalist", "unknown", null, null, List.of(), List.of(), List.of(), List.of());
        candidate("doc_a", cv("Candidate A", 6));
        candidate("doc_b", cv("Candidate B", 4));
        candidate("doc_c", cv("Candidate C", 2));

        GraphResponse g = service.build("eva_1");

        verify(llm, never()).callJson(any(), anyString(), any(), eq(false));
        assertThat(ofType(g, "skill")).isEmpty();
        assertThat(ofType(g, "candidate")).hasSize(3);
        assertThat(g.stats().skills()).isZero();
    }

    @Test
    void getBeforeBuildIsNotFound() {
        assertThatThrownBy(() -> service.get("eva_1"))
                .isInstanceOf(ApiException.class)
                .hasMessage("Graph not generated yet for evaluation eva_1")
                .extracting("code").isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void getUnknownEvaluationIsNotFound() {
        when(evaluations.findById("eva_x")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get("eva_x"))
                .isInstanceOf(ApiException.class)
                .hasMessage("Evaluation not found: eva_x");
    }

    @Test
    void buildSavesGraph() {
        GraphResponse built = service.build("eva_1");

        ArgumentCaptor<Evaluation> saved = ArgumentCaptor.forClass(Evaluation.class);
        verify(evaluations).save(saved.capture());
        assertThat(saved.getValue().getId()).isEqualTo("eva_1");
        assertThat(json.read(saved.getValue().getGraphJson(), GraphResponse.class)).isEqualTo(built);
        assertThat(service.get("eva_1")).isEqualTo(built);
    }
}
