package de.tum.cit.aet.hephaestus.practices.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import de.tum.cit.aet.hephaestus.agent.catalog.LlmConnectionRepository;
import de.tum.cit.aet.hephaestus.agent.catalog.LlmModelRepository;
import de.tum.cit.aet.hephaestus.agent.catalog.LlmModelResolver;
import de.tum.cit.aet.hephaestus.agent.config.WorkspaceModelAssignmentRepository;
import de.tum.cit.aet.hephaestus.agent.job.ReviewMemberAiPolicy;
import de.tum.cit.aet.hephaestus.core.auth.domain.Account;
import de.tum.cit.aet.hephaestus.core.auth.domain.AccountRepository;
import de.tum.cit.aet.hephaestus.core.exception.EntityNotFoundException;
import de.tum.cit.aet.hephaestus.core.mcp.McpTool;
import de.tum.cit.aet.hephaestus.core.mcp.McpTools;
import de.tum.cit.aet.hephaestus.core.privacy.spi.PersonProcessingSuppression;
import de.tum.cit.aet.hephaestus.evidence.SourceKind;
import de.tum.cit.aet.hephaestus.integration.core.api.ItemIndexService;
import de.tum.cit.aet.hephaestus.integration.core.connection.IdentityProviderType;
import de.tum.cit.aet.hephaestus.integration.core.spi.ItemKind;
import de.tum.cit.aet.hephaestus.integration.core.spi.TeamSubmissions;
import de.tum.cit.aet.hephaestus.integration.core.spi.TeamSubmissions.CaptureRoute;
import de.tum.cit.aet.hephaestus.integration.core.spi.TeamSubmissions.Draft;
import de.tum.cit.aet.hephaestus.integration.core.spi.TeamSubmissions.Sender;
import de.tum.cit.aet.hephaestus.integration.core.spi.TeamSubmissions.Submitted;
import de.tum.cit.aet.hephaestus.practices.DefinitionTestFixtures;
import de.tum.cit.aet.hephaestus.practices.review.ReviewIntegrationData.Scenario;
import de.tum.cit.aet.hephaestus.practices.review.dto.TrialCitationDTO;
import de.tum.cit.aet.hephaestus.practices.review.dto.TrialDTO;
import de.tum.cit.aet.hephaestus.practices.review.report.TrialReport;
import de.tum.cit.aet.hephaestus.practices.spi.EvidenceCitation;
import de.tum.cit.aet.hephaestus.practices.spi.HostCoverage;
import de.tum.cit.aet.hephaestus.practices.spi.ResultCandidate;
import de.tum.cit.aet.hephaestus.practices.spi.ResultEvidence;
import de.tum.cit.aet.hephaestus.practices.spi.ResultOutcome;
import de.tum.cit.aet.hephaestus.testconfig.AccountFixtures;
import de.tum.cit.aet.hephaestus.testconfig.AdmittedReviewJobFixtures;
import de.tum.cit.aet.hephaestus.testconfig.BaseIntegrationTest;
import de.tum.cit.aet.hephaestus.testconfig.PostgreSQLTestContainer;
import de.tum.cit.aet.hephaestus.workspace.Membership.WorkspaceRole;
import de.tum.cit.aet.hephaestus.workspace.MembershipService;
import de.tum.cit.aet.hephaestus.workspace.context.WorkspaceContext;
import de.tum.cit.aet.hephaestus.workspace.context.WorkspaceContextHolder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * An admin tries a draft practice on a team's board (ADR 0118, amendment of 2026-12-09): the trial reads one submitted
 * version as a team review does, only the admin who started it reads it, and it records nothing.
 */
class PracticeTrialTeamBoardIntegrationTest extends BaseIntegrationTest {
    private static final ItemKind BOARD = new ItemKind("team.board");
    private static final String QUOTE = "Return the cup at counter 0";

    @Autowired
    private ReviewIntegrationData data;

    @Autowired
    private ReviewAdmissionData admissions;

    @Autowired
    private List<McpTool> tools;

    @Autowired
    private JsonMapper json;

    @Autowired
    private LlmConnectionRepository connections;

    @Autowired
    private LlmModelRepository models;

    @Autowired
    private WorkspaceModelAssignmentRepository bindings;

    @Autowired
    private LlmModelResolver resolver;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private WebTestClient http;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TeamSubmissions submissions;

    @Autowired
    private ItemIndexService itemIndex;

    @Autowired
    private AccountRepository accounts;

    @Autowired
    private MembershipService memberships;

    @Autowired
    private PracticeTrialService trials;

    @Autowired
    private ReviewMemberAiPolicy aiPolicy;

    @Autowired
    private TeamReviewQueryService teamReviews;

    @MockitoSpyBean
    private PersonProcessingSuppression suppression;

    @MockitoSpyBean
    private ReviewRepository reviewRows;

    /** The table owner, which row-level security does not limit. */
    private final JdbcTemplate owner = PostgreSQLTestContainer.ownerJdbc();

    private Scenario course;
    private UUID team;
    private long student;
    private int documents;

    @BeforeEach
    void setUp() {
        databaseTestUtils.cleanDatabase();
        course = data.scenario(BOARD, DefinitionTestFixtures.teamBoard());
        // The dogfood loop tries a practice that reviews nothing yet.
        jdbc.update(
                "UPDATE practice SET state = 'DRAFT' WHERE id = ?",
                course.practice().getId());
        // A review plans only with a model bound to practice reviews; no run calls it.
        AdmittedReviewJobFixtures.snapshot(course.workspace(), connections, models, bindings, resolver, mapper);
        jdbc.update("UPDATE workspace SET team_mentor_enabled = true WHERE id = ?", workspace());
        team = team();
        student = member(team);
    }

    @AfterEach
    void clearTheToolContext() {
        WorkspaceContextHolder.clearContext();
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldTryTheNewestVersionOfTheBoardForTheTeamAndRecordNothing() {
        var first = submit(student, team, null);
        var newest = submit(student, team, first.itemId());

        var trial = started(trialOf(board(first), null));

        assertThat(trial.itemVersion()).isEqualTo(newest.versionId().toString());
        assertThat(jdbc.queryForMap(
                        "SELECT kind, origin, audience, audience_team_id, version_kind, item_version, requested_by_id"
                                + " FROM review WHERE id = ?",
                        trial.id()))
                .containsEntry("kind", "ITEM")
                .containsEntry("origin", "TRIAL")
                .containsEntry("audience", "TEAM")
                .containsEntry("audience_team_id", team)
                .containsEntry("version_kind", "SUBMITTED_VERSION")
                .containsEntry("item_version", newest.versionId().toString())
                .containsEntry("requested_by_id", course.account().getId());
        assertThat(jdbc.queryForObject(
                        "SELECT (SELECT count(*) FROM result WHERE review_id = ?)"
                                + " + (SELECT count(*) FROM feedback WHERE review_id = ?)"
                                + " + (SELECT count(*) FROM team_feedback WHERE review_id = ?)",
                        Long.class,
                        trial.id(),
                        trial.id(),
                        trial.id()))
                .isZero();
        assertThat(owner.queryForObject(
                        "SELECT count(*) FROM mentor_event WHERE review_id = ?", Long.class, trial.id()))
                .isZero();
    }

    /** A trial is an admin's experiment: it is no review on the team's own pages, though its audience is the team. */
    @Test
    void shouldShowATrialOfTheBoardOnNoneOfTheTeamsReviewRoutes() {
        var version = submit(student, team, null);

        UUID trial = started(trialOf(board(version), null)).id();

        assertThat(teamReviews.history(workspace(), team, student, null, 20).content())
                .isEmpty();
        assertThat(teamReviews.findReadable(workspace(), trial, student)).isEmpty();
        // The admin who started it reads it as a trial.
        assertThat(trials.get(
                                workspace(),
                                trial,
                                Objects.requireNonNull(course.account().getId()))
                        .id())
                .isEqualTo(trial);
    }

    @Test
    void shouldRefuseANamedVersionThatWasWithdrawnAsATeamReviewRequestDoes() {
        var first = submit(student, team, null);
        submit(student, team, first.itemId());
        withdraw(first);

        start(trialOf(board(first), first.versionId()))
                .expectStatus()
                .isEqualTo(422)
                .expectBody()
                .jsonPath("$.detail")
                .isEqualTo("This version was withdrawn or has expired, so it cannot be reviewed.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM review WHERE workspace_id = ?", Long.class, workspace()))
                .isZero();
    }

    @Test
    void shouldTryTheNewestVersionThatCanStillBeReadWhenTheNewestWasWithdrawn() {
        var older = submit(student, team, null);
        var newest = submit(student, team, older.itemId());
        withdraw(newest);

        var trial = started(trialOf(board(older), null));

        assertThat(trial.itemVersion()).isEqualTo(older.versionId().toString());
    }

    /**
     * Nothing derived from a version outlives it (ADR 0165): once the version that a trial read ends, the trial shows
     * nothing it found, to the web app and to the MCP tool, which reads the same projection. A trial of a version
     * that can still be read keeps what it found.
     */
    @Test
    void shouldShowNothingThatATrialFoundOnceItsVersionIsWithdrawn() {
        var first = submit(student, team, null);
        var newest = submit(student, team, first.itemId());
        UUID ofFirst = completed(started(trialOf(board(first), first.versionId())));
        UUID ofNewest = completed(started(trialOf(board(newest), null)));

        withdraw(first);

        var hidden = read(ofFirst);
        assertThat(hidden.outcome()).isNull();
        assertThat(hidden.outcomeRemoved()).isTrue();
        assertThat(trials.get(
                                workspace(),
                                ofFirst,
                                Objects.requireNonNull(course.account().getId()))
                        .outcome())
                .isNull();
        var kept = read(ofNewest);
        assertThat(kept.outcomeRemoved()).isFalse();
        assertThat(Objects.requireNonNull(kept.outcome()).citations())
                .extracting(TrialCitationDTO::quote)
                .containsExactly(QUOTE);
    }

    /**
     * A restriction on the person who submitted the version withholds what a trial of it found, as it withholds the
     * content of a team review, and the trial shows it again once the restriction lifts. A trial of another team's work
     * keeps what it found. The MCP tool reads the same projection.
     */
    @Test
    void shouldShowNothingThatATrialFoundWhileARestrictionCoversTheSubmitter() {
        long admin = Objects.requireNonNull(course.account().getId());
        UUID otherTeam = team();
        var control = submit(member(otherTeam), otherTeam, null);
        UUID ofControl = completed(started(trialOf(board(control), null)));
        var version = submit(student, team, null);
        UUID trial = completed(started(trialOf(board(version), null)));

        UUID restriction = restrict(student);

        var withheld = read(trial);
        assertThat(withheld.outcome()).isNull();
        assertThat(withheld.outcomeRemoved()).isTrue();
        assertThat(trials.get(workspace(), trial, admin).outcome()).isNull();
        assertThat(Objects.requireNonNull(read(ofControl).outcome()).citations())
                .extracting(TrialCitationDTO::quote)
                .containsExactly(QUOTE);

        jdbc.update("DELETE FROM identity_restriction WHERE id = ?", restriction);

        var shown = read(trial);
        assertThat(shown.outcomeRemoved()).isFalse();
        assertThat(Objects.requireNonNull(shown.outcome()).citations())
                .extracting(TrialCitationDTO::quote)
                .containsExactly(QUOTE);
    }

    /**
     * The review detail of a trial, which only the admin who started it reads, shows its content as a team review's
     * detail does: hidden to a requester outside the team, and unavailable to one in the team while a restriction covers
     * the submitter.
     */
    @Test
    void shouldWithholdTheRequestersReviewDetailOfATrialWhileARestrictionCoversTheSubmitter() {
        long admin = Objects.requireNonNull(course.account().getId());
        var version = submit(student, team, null);
        UUID trial = completed(started(trialOf(board(version), null)));

        assertThat(reviewDetail(trial).path("contentState").asString()).isEqualTo("HIDDEN");
        jdbc.update(
                "INSERT INTO project_team_member(id, workspace_id, team_id, account_id, joined_at)"
                        + " VALUES (gen_random_uuid(), ?, ?, ?, now())",
                workspace(),
                team,
                admin);
        assertThat(reviewDetail(trial).path("contentState").asString()).isEqualTo("SHOWN");

        UUID restriction = restrict(student);

        assertThat(reviewDetail(trial).path("contentState").asString()).isEqualTo("UNAVAILABLE");

        jdbc.update("DELETE FROM identity_restriction WHERE id = ?", restriction);

        assertThat(reviewDetail(trial).path("contentState").asString()).isEqualTo("SHOWN");
    }

    /**
     * The version can end by the database clock while the read checks attribution, as when an erasure clears the
     * attribution that withheld the trial. The read checks the version again after the attribution, so the trial
     * shows nothing it found.
     */
    @Test
    void shouldShowNothingThatATrialFoundWhenItsVersionEndsDuringTheAttributionCheck() {
        var version = submit(student, team, null);
        UUID trial = completed(started(trialOf(board(version), null)));
        var ended = new AtomicBoolean();
        doAnswer(call -> {
                    // The owner's connection commits the end on its own, after the read found the version available.
                    if (ended.compareAndSet(false, true))
                        owner.update(
                                "UPDATE team_item_version SET expires_at = clock_timestamp() WHERE id = ?",
                                version.versionId());
                    return call.callRealMethod();
                })
                .when(suppression)
                .suppressedSources(eq(workspace()), eq(BOARD.value()), anyCollection());

        var hidden = read(trial);

        assertThat(ended).isTrue();
        assertThat(hidden.outcome()).isNull();
        assertThat(hidden.outcomeRemoved()).isTrue();
    }

    /**
     * A trial shows only the report that the database holds after its checks, never the copy it loaded before them. An
     * erasure clears the report, then the attribution that the check reads, between the read's load and its check.
     */
    @Test
    void shouldShowNothingOfAReportThatIsClearedWhileTheTrialChecksItsSource() {
        var pullRequest = data.scenario();
        long workspaceId = pullRequest.workspace().getId();
        long source = Objects.requireNonNull(pullRequest.item().getSourceId());
        var author = data.pullRequestAuthor(pullRequest, IdentityProviderType.GITHUB);
        UUID trial = admissions.completedTrial(pullRequest, QUOTE);
        databaseTestUtils.erase(author.providerId(), author.userKey(), "");
        var cleared = new AtomicBoolean();
        doAnswer(call -> {
                    // The owner's connection commits both on its own, after the read loaded the trial.
                    if (cleared.compareAndSet(false, true)) {
                        owner.update("UPDATE review SET report = NULL WHERE id = ?", trial);
                        owner.update("UPDATE issue SET author_id = NULL WHERE id = ?", source);
                    }
                    return call.callRealMethod();
                })
                .when(suppression)
                .isSourceSuppressed(
                        eq(workspaceId), eq(pullRequest.item().getKind().value()), eq(source));

        var hidden = trials.get(
                workspaceId, trial, Objects.requireNonNull(pullRequest.account().getId()));

        assertThat(cleared).isTrue();
        assertThat(hidden.outcome()).isNull();
        assertThat(hidden.outcomeRemoved()).isTrue();
    }

    /**
     * The MCP tool sends only the report that its read holds after the content checks. A report cleared during those
     * checks, before the read reads it, sends no outcome and no detail.
     */
    @Test
    void shouldSendNoOutcomeOverMcpOfAReportClearedBeforeTheReadReadsIt() {
        var pullRequest = data.scenario();
        long workspaceId = pullRequest.workspace().getId();
        long source = Objects.requireNonNull(pullRequest.item().getSourceId());
        long account = Objects.requireNonNull(pullRequest.account().getId());
        jdbc.update("UPDATE account SET ai_choice = 'CLOUD', ai_choice_at = now() WHERE id = ?", account);
        UUID trial = admissions.completedTrial(pullRequest, QUOTE);
        var cleared = new AtomicBoolean();
        doAnswer(call -> {
                    // The owner's connection commits the clear on its own, during the content checks.
                    if (cleared.compareAndSet(false, true))
                        owner.update("UPDATE review SET report = NULL WHERE id = ?", trial);
                    return call.callRealMethod();
                })
                .when(suppression)
                .isSourceSuppressed(
                        eq(workspaceId), eq(pullRequest.item().getKind().value()), eq(source));

        var output = trialOverMcp(pullRequest, trial);

        assertThat(cleared).isTrue();
        assertThat(output.path("outcome").isNull()).isTrue();
        assertThat(output.path("outcomeRemoved").asBoolean()).isTrue();
        assertThat(output.path("detailWithheld").asBoolean()).isFalse();
        assertThat(output.path("citations").isNull()).isTrue();
        assertThat(output.toString()).doesNotContain(QUOTE);
    }

    /**
     * The AI choices are read for the report that the read returns, after that report. The person switches to in-house
     * only, and the running trial then stores its first report, both as the read reads the report: the MCP client gets
     * the outcome without its problems and citations.
     */
    @Test
    void shouldWithholdOverMcpTheDetailOfAFirstReportStoredAfterThePersonLeftCloud() {
        var pullRequest = data.scenario();
        long workspaceId = pullRequest.workspace().getId();
        long account = Objects.requireNonNull(pullRequest.account().getId());
        jdbc.update("UPDATE account SET ai_choice = 'CLOUD', ai_choice_at = now() WHERE id = ?", account);
        UUID trial = admissions.runningTrial(pullRequest, QUOTE);
        String report =
                owner.queryForObject("SELECT CAST(report AS text) FROM review WHERE id = ?", String.class, trial);
        owner.update("UPDATE review SET report = NULL WHERE id = ?", trial);
        var stored = new AtomicBoolean();
        doAnswer(call -> {
                    // The owner's connection commits both on its own, just before the read reads the report.
                    if (stored.compareAndSet(false, true)) {
                        owner.update(
                                "UPDATE account SET ai_choice = 'IN_HOUSE_ONLY', ai_choice_at = now() WHERE id = ?",
                                account);
                        owner.update("UPDATE review SET report = CAST(? AS jsonb) WHERE id = ?", report, trial);
                    }
                    return storedReport(trial);
                })
                .when(reviewRows)
                .findStoredReport(eq(workspaceId), eq(trial));

        var output = trialOverMcp(pullRequest, trial);

        assertThat(stored).isTrue();
        assertThat(output.path("outcome").asString()).isEqualTo("NOT_MET");
        assertThat(output.path("detailWithheld").asBoolean()).isTrue();
        assertThat(output.path("problems").isNull()).isTrue();
        assertThat(output.path("citations").isNull()).isTrue();
        assertThat(output.toString()).doesNotContain(QUOTE);
    }

    /**
     * An account that starts its erasure while the read reads the AI choices chose nothing that still counts. The MCP
     * client gets the outcome without its problems and citations.
     */
    @Test
    void shouldWithholdOverMcpTheDetailOfAPersonWhoseErasureStartsDuringTheRead() {
        var pullRequest = data.scenario();
        long workspaceId = pullRequest.workspace().getId();
        long account = Objects.requireNonNull(pullRequest.account().getId());
        jdbc.update("UPDATE account SET ai_choice = 'CLOUD', ai_choice_at = now() WHERE id = ?", account);
        UUID trial = admissions.completedTrial(pullRequest, QUOTE);
        var reportRead = new AtomicBoolean();
        doAnswer(call -> {
                    reportRead.set(true);
                    return storedReport(trial);
                })
                .when(reviewRows)
                .findStoredReport(eq(workspaceId), eq(trial));
        var erasing = new AtomicBoolean();
        doAnswer(call -> {
                    var suppressed = call.callRealMethod();
                    // The owner's connection commits the start of the erasure on its own, after the report read and the
                    // suppression read, and before the read reads the choice.
                    if (reportRead.get() && erasing.compareAndSet(false, true))
                        owner.update(
                                "UPDATE account SET status = 'DELETING', deleted_at = now() WHERE id = ?", account);
                    return suppressed;
                })
                .when(suppression)
                .isAccountSuppressed(eq(account));

        var output = trialOverMcp(pullRequest, trial);

        assertThat(erasing).isTrue();
        assertThat(output.path("outcome").asString()).isEqualTo("NOT_MET");
        assertThat(output.path("detailWithheld").asBoolean()).isTrue();
        assertThat(output.path("problems").isNull()).isTrue();
        assertThat(output.path("citations").isNull()).isTrue();
        assertThat(output.toString()).doesNotContain(QUOTE);
    }

    /**
     * The read confirms the report after it reads the AI choices. A report cleared after the read read it, while the
     * person switches to Cloud, shows nothing: no outcome and no detail.
     */
    @Test
    void shouldSendNoOutcomeOverMcpOfAReportClearedWhileTheAiChoicesAreRead() {
        var pullRequest = data.scenario();
        long workspaceId = pullRequest.workspace().getId();
        long account = Objects.requireNonNull(pullRequest.account().getId());
        jdbc.update("UPDATE account SET ai_choice = 'IN_HOUSE_ONLY', ai_choice_at = now() WHERE id = ?", account);
        UUID trial = admissions.completedTrial(pullRequest, QUOTE);
        var cleared = new AtomicBoolean();
        doAnswer(call -> {
                    var read = storedReport(trial);
                    // The owner's connection commits both on its own, after the read read the report.
                    if (cleared.compareAndSet(false, true)) {
                        owner.update("UPDATE review SET report = NULL WHERE id = ?", trial);
                        owner.update(
                                "UPDATE account SET ai_choice = 'CLOUD', ai_choice_at = now() WHERE id = ?", account);
                    }
                    return read;
                })
                .when(reviewRows)
                .findStoredReport(eq(workspaceId), eq(trial));

        var output = trialOverMcp(pullRequest, trial);

        assertThat(cleared).isTrue();
        assertThat(output.path("outcome").isNull()).isTrue();
        assertThat(output.path("outcomeRemoved").asBoolean()).isTrue();
        assertThat(output.path("detailWithheld").asBoolean()).isFalse();
        assertThat(output.path("citations").isNull()).isTrue();
        assertThat(output.toString()).doesNotContain(QUOTE);
    }

    /**
     * The team AI rule is read for the report that the read returns, after that report. The rule turns off as the read
     * reads the report: the MCP client gets the outcome without its problems and citations.
     */
    @Test
    void shouldWithholdOverMcpTheDetailOfABoardReportOnceTheTeamAiRuleTurnsOffDuringTheRead() {
        var version = submit(student, team, null);
        UUID trial = completed(started(trialOf(board(version), null)));
        var turnedOff = new AtomicBoolean();
        doAnswer(call -> {
                    // The owner's connection commits the change on its own, just before the read reads the report.
                    if (turnedOff.compareAndSet(false, true))
                        owner.update("UPDATE workspace SET team_mentor_enabled = false WHERE id = ?", workspace());
                    return storedReport(trial);
                })
                .when(reviewRows)
                .findStoredReport(eq(workspace()), eq(trial));

        var output = trialOverMcp(course, trial);

        assertThat(turnedOff).isTrue();
        assertThat(output.path("outcome").asString()).isEqualTo("NOT_MET");
        assertThat(output.path("detailWithheld").asBoolean()).isTrue();
        assertThat(output.path("problems").isNull()).isTrue();
        assertThat(output.path("citations").isNull()).isTrue();
        assertThat(output.toString()).doesNotContain(QUOTE);
    }

    /** The trial as the MCP tool get_practice_trial returns it to the admin who started it, with its null fields. */
    private JsonNode trialOverMcp(Scenario scenario, UUID trial) {
        WorkspaceContextHolder.setContext(
                WorkspaceContext.fromWorkspace(scenario.workspace(), Set.of(WorkspaceRole.ADMIN), null));
        var jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .subject(Long.toString(Objects.requireNonNull(scenario.account().getId())))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        var result = tools.stream()
                .filter(tool -> tool.definition().name().equals("get_practice_trial"))
                .findFirst()
                .orElseThrow()
                .call(Map.of("trialId", trial.toString()));
        assertThat(result.isError()).as("the tool's error").isNotEqualTo(true);
        return McpTools.withNulls(json).valueToTree(result.structuredContent());
    }

    /**
     * Work of a kind that no owner attributes names no one whose restriction the read could check, so the trial shows
     * nothing it found. A trial starts only on a kind with an owner, and a team item keeps its kind, so the test moves
     * a completed trial onto a standing item of an unowned kind with an available version.
     */
    @Test
    void shouldShowNothingThatATrialFoundOfWorkThatNoOwnerAttributes() {
        long admin = Objects.requireNonNull(course.account().getId());
        UUID trial = completed(started(trialOf(board(submit(student, team, null)), null)));
        long unowned = Objects.requireNonNull(jdbc.queryForObject(
                "INSERT INTO team_item(workspace_id, team_id, kind, created_at)"
                        + " VALUES (?, ?, 'team.unowned', now()) RETURNING id",
                Long.class,
                workspace(),
                team));
        long item = Objects.requireNonNull(jdbc.queryForObject(
                "INSERT INTO item(workspace_id, kind, source_id) VALUES (?, 'team.unowned', ?) RETURNING id",
                Long.class,
                workspace(),
                unowned));
        UUID version = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO team_item_version(id, workspace_id, item_id, sequence_number, submitted_by, submitted_at,"
                        + " request_key, state, expires_at, title) VALUES (?, ?, ?, 1, ?, now(), gen_random_uuid(),"
                        + " 'AVAILABLE', now() + interval '30 days', 'Cup return')",
                version,
                workspace(),
                unowned,
                student);
        jdbc.update("UPDATE review SET item_id = ?, item_version = ? WHERE id = ?", item, version.toString(), trial);

        assertThat(read(trial).outcome()).isNull();
        assertThat(trials.get(workspace(), trial, admin).outcome()).isNull();
    }

    @Test
    void shouldShowWhatATrialFoundOnlyToTheAdminWhoStartedIt() {
        var version = submit(student, team, null);
        UUID trial = completed(started(trialOf(board(version), null)));
        var outcome = Objects.requireNonNull(read(trial).outcome());
        assertThat(outcome.outcome()).isEqualTo(ResultOutcome.NOT_MET);
        assertThat(outcome.citations()).extracting(TrialCitationDTO::quote).containsExactly(QUOTE);

        String otherAdmin = "mock-jwt-member-" + admin();
        var unknown = Objects.requireNonNull(readTrial(UUID.randomUUID(), otherAdmin)
                .expectStatus()
                .isNotFound()
                .expectBody(ProblemDetail.class)
                .returnResult()
                .getResponseBody());
        readTrial(trial, otherAdmin)
                .expectStatus()
                .isNotFound()
                .expectBody(ProblemDetail.class)
                // Spring sets the instance to the request path, which contains the queried id; each request has its id.
                .value(body -> assertThat(body)
                        .usingRecursiveComparison()
                        .ignoringFields("instance", "properties.requestId")
                        .isEqualTo(unknown));
    }

    @Test
    void shouldListATrialOnlyForTheAdminWhoStartedIt() {
        var version = submit(student, team, null);
        UUID trial = completed(started(trialOf(board(version), null)));
        String reviews = "/workspaces/" + course.workspace().getWorkspaceSlug() + "/practices/reviews";
        String otherAdmin = "mock-jwt-member-" + admin();

        http.get()
                .uri(reviews + "?reviewId=" + trial)
                .headers(h -> h.setBearerAuth(ReviewIntegrationData.memberToken(course)))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.content[0].id")
                .isEqualTo(trial.toString());
        http.get()
                .uri(reviews + "?reviewId=" + trial)
                .headers(h -> h.setBearerAuth(otherAdmin))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.content")
                .isEmpty()
                .jsonPath("$.totalElements")
                .isEqualTo(0);
        http.get()
                .uri(reviews + "/tab-counts?reviewId=" + trial)
                .headers(h -> h.setBearerAuth(otherAdmin))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.reviews")
                .isEqualTo(0);
        http.get()
                .uri(reviews + "/" + trial)
                .headers(h -> h.setBearerAuth(otherAdmin))
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody(Void.class);
        http.post()
                .uri(reviews + "/" + trial + "/cancel")
                .headers(h -> h.setBearerAuth(otherAdmin))
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody(Void.class);
    }

    @Test
    void shouldTryTheSubmittedVersionThatTheAdminNames() {
        var first = submit(student, team, null);
        submit(student, team, first.itemId());

        var trial = started(trialOf(board(first), first.versionId()));

        assertThat(trial.itemVersion()).isEqualTo(first.versionId().toString());
        assertThat(jdbc.queryForObject("SELECT item_version FROM review WHERE id = ?", String.class, trial.id()))
                .isEqualTo(first.versionId().toString());
    }

    /** A refusal must not show whether another team's version exists: it reads as a version that does not exist. */
    @Test
    void shouldAnswerAVersionOfAnotherTeamsBoardAsAnUnknownVersion() {
        var ours = submit(student, team, null);
        var otherTeam = team();
        var theirs = submit(member(otherTeam), otherTeam, null);

        start(trialOf(board(ours), theirs.versionId()))
                .expectStatus()
                .isNotFound()
                .expectBody(Void.class);
        start(trialOf(board(ours), UUID.randomUUID()))
                .expectStatus()
                .isNotFound()
                .expectBody(Void.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM review WHERE workspace_id = ?", Long.class, workspace()))
                .isZero();
    }

    /**
     * The team AI rule decides a trial of a board as it decides a team review: with it off, the claim cancels the
     * trial with {@code TEAM_AI_NOT_PERMITTED} before any model call, and the admin's MCP client gets no detail.
     */
    @Test
    void shouldKeepTheBoardFromEveryModelAndTheDetailFromTheClientWhileTheTeamAiRuleIsOff() {
        var version = submit(student, team, null);
        long admin = Objects.requireNonNull(course.account().getId());
        jdbc.update("UPDATE workspace SET team_mentor_enabled = false WHERE id = ?", workspace());

        var started = started(trialOf(board(version), null));
        UUID trial = started.id();

        assertThat(aiPolicy.refusesTeamWork(workspace(), trial)).isTrue();
        // The claim cancels the trial before any model call; the test stores a report to read the rule for it.
        completed(started);
        assertThat(trials.readForClient(workspace(), trial, admin).detailShown())
                .isFalse();

        // Each member's own choice does not decide the team's shared work; the team rule does.
        jdbc.update("UPDATE account SET ai_choice = 'NO_AI', ai_choice_at = now() WHERE id = ?", student);
        jdbc.update("UPDATE workspace SET team_mentor_enabled = true WHERE id = ?", workspace());
        assertThat(aiPolicy.refusesTeamWork(workspace(), trial)).isFalse();
        assertThat(trials.readForClient(workspace(), trial, admin).detailShown())
                .isTrue();
        // Another admin did not start this trial.
        assertThatThrownBy(() -> trials.readForClient(workspace(), trial, admin()))
                .isInstanceOf(EntityNotFoundException.class);
    }

    /** A team kind with no reviewable descriptor, and work that is neither GitHub, GitLab nor a team's, are refused. */
    @Test
    void shouldRefuseEveryOtherKindOfWorkAndAVersionOfWorkThatHasNone() {
        for (var kind : new String[] {"team.model", "chat.thread"}) {
            var other = data.onOtherWork(course, new ItemKind(kind), randomSourceId());
            start(trialOf(Objects.requireNonNull(other.item().getId()), null))
                    .expectStatus()
                    .isEqualTo(422)
                    .expectBody()
                    .jsonPath("$.detail")
                    .isEqualTo("A trial can read a GitHub or GitLab pull request, merge request or issue, or a team's"
                            + " submitted work.");
        }
        var pullRequest = data.onOtherWork(course, new ItemKind("scm.pull_request"), randomSourceId());
        start(trialOf(Objects.requireNonNull(pullRequest.item().getId()), UUID.randomUUID()))
                .expectStatus()
                .isEqualTo(422)
                .expectBody()
                .jsonPath("$.detail")
                .isEqualTo("Only a team's submitted work has versions to name.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM review WHERE workspace_id = ?", Long.class, workspace()))
                .isZero();
    }

    private Map<String, String> trialOf(long itemId, @Nullable UUID versionId) {
        var body = new HashMap<String, String>();
        body.put("practiceSlug", course.practice().getSlug());
        body.put("itemId", Long.toString(itemId));
        if (versionId != null) body.put("versionId", versionId.toString());
        return body;
    }

    private WebTestClient.ResponseSpec start(Map<String, String> body) {
        return http.post()
                .uri("/workspaces/" + course.workspace().getWorkspaceSlug() + "/practice-trials")
                .headers(h -> h.setBearerAuth(ReviewIntegrationData.memberToken(course)))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange();
    }

    private TrialDTO read(UUID trial) {
        return Objects.requireNonNull(readTrial(trial, ReviewIntegrationData.memberToken(course))
                .expectStatus()
                .isOk()
                .expectBody(TrialDTO.class)
                .returnResult()
                .getResponseBody());
    }

    private WebTestClient.ResponseSpec readTrial(UUID trial, String token) {
        return http.get()
                .uri("/workspaces/" + course.workspace().getWorkspaceSlug() + "/practice-trials/" + trial)
                .headers(h -> h.setBearerAuth(token))
                .exchange();
    }

    /** Ends the trial as admission does when it accepts a candidate that quotes the board. */
    private UUID completed(TrialDTO trial) {
        var citation = new EvidenceCitation(
                new SourceKind("team.board.document"),
                "inputs/sources/team/board.json",
                "board.json",
                null,
                null,
                1,
                1,
                QUOTE,
                null,
                null);
        var candidate = new ResultCandidate(
                course.practice().getId(),
                Long.parseLong(trial.practiceVersionId()),
                Long.parseLong(trial.itemId()),
                Objects.requireNonNull(trial.itemVersion()),
                null,
                ResultOutcome.NOT_MET,
                "The board has no step for a cup that is not returned",
                "The board quotes the counter but no step after it.",
                new ResultEvidence(List.of(citation), null, null, List.of()),
                null,
                new HostCoverage(true, null, 1, 0, 0, List.of()),
                List.of());
        jdbc.update("UPDATE review_item SET state = 'TRIED' WHERE review_id = ?", trial.id());
        jdbc.update(
                "UPDATE review SET status = 'COMPLETE', completed_at = now(), report = CAST(? AS jsonb) WHERE id = ?",
                mapper.writeValueAsString(new TrialReport(TrialReport.VERSION, List.of(candidate))),
                trial.id());
        return trial.id();
    }

    /** Withdraws the version as a member of its team does, which clears its title and content. */
    private void withdraw(Submitted version) {
        http.delete()
                .uri(
                        "/workspaces/{slug}/team-projects/{team}/versions/{version}",
                        course.workspace().getWorkspaceSlug(),
                        team,
                        version.versionId())
                .headers(h -> h.setBearerAuth("mock-jwt-member-" + student))
                .exchange()
                .expectStatus()
                .isNoContent()
                .expectBody(Void.class);
    }

    /** The review detail of the trial, as the admin who started it reads it. */
    private JsonNode reviewDetail(UUID trial) {
        String body = Objects.requireNonNull(http.get()
                .uri("/workspaces/" + course.workspace().getWorkspaceSlug() + "/practices/reviews/" + trial)
                .headers(h -> h.setBearerAuth(ReviewIntegrationData.memberToken(course)))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody());
        return mapper.readTree(body);
    }

    /** Restricts the account as an erasure does, through an identity link of the account. */
    private UUID restrict(long account) {
        long provider = Objects.requireNonNull(jdbc.queryForObject(
                "INSERT INTO identity_provider(type, server_url) VALUES ('GITLAB', ?) RETURNING id",
                Long.class,
                "https://trial-source.example.test"));
        String subject = "student-" + account;
        jdbc.update(
                "INSERT INTO identity(account_id, provider_id, provider_user_key, linked_via) VALUES (?, ?, ?, 'MANUAL')",
                account,
                provider,
                subject);
        return databaseTestUtils.erase(provider, subject, "");
    }

    private TrialDTO started(Map<String, String> body) {
        return Objects.requireNonNull(start(body)
                .expectStatus()
                .isAccepted()
                .expectBody(TrialDTO.class)
                .returnResult()
                .getResponseBody());
    }

    /** The item that reviews and trials name for the submitted team item. */
    private long board(Submitted submitted) {
        return itemIndex
                .findSource(workspace(), BOARD.value(), submitted.itemId())
                .orElseThrow()
                .itemId();
    }

    private Submitted submit(long account, UUID teamId, @Nullable Long itemId) {
        // Each version differs, because a submission equal to the newest returns the newest.
        String text = """
                {"normalizer":"figma-selection/1","elements":[\
                {"id":"1:1","kind":"sticky","parent":null,"text":"Return the cup at counter %d"}],"limitations":[]}\
                """.formatted(documents++);
        return submissions.submit(
                new Sender(workspace(), teamId, account),
                CaptureRoute.PLUGIN_CAPTURE,
                new Draft(
                        itemId,
                        BOARD,
                        "figma-selection/1",
                        text.getBytes(StandardCharsets.UTF_8),
                        "Cup return",
                        null,
                        null),
                UUID.randomUUID());
    }

    private UUID team() {
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO project_team(id, workspace_id, name, created_at) VALUES (?, ?, 'Cups', now())",
                id,
                workspace());
        return id;
    }

    private long member(UUID teamId) {
        long id = Objects.requireNonNull(accounts.save(AccountFixtures.withStatus("Student", Account.Status.ACTIVE))
                .getId());
        memberships.createMembership(course.workspace(), id, WorkspaceRole.MEMBER);
        jdbc.update(
                "INSERT INTO project_team_member(id, workspace_id, team_id, account_id, joined_at)"
                        + " VALUES (gen_random_uuid(), ?, ?, ?, now())",
                workspace(),
                teamId,
                id);
        return id;
    }

    private long admin() {
        long id = Objects.requireNonNull(accounts.save(AccountFixtures.withStatus("Staff", Account.Status.ACTIVE))
                .getId());
        memberships.createMembership(course.workspace(), id, WorkspaceRole.ADMIN);
        return id;
    }

    private static long randomSourceId() {
        return ThreadLocalRandom.current().nextLong(1000000000000L, Long.MAX_VALUE);
    }

    private long workspace() {
        return Objects.requireNonNull(course.workspace().getId());
    }

    /** The trial's report as the database holds it now, read on the owner's connection. */
    private Optional<String> storedReport(UUID trial) {
        return Optional.ofNullable(
                owner.queryForObject("SELECT CAST(report AS text) FROM review WHERE id = ?", String.class, trial));
    }
}
