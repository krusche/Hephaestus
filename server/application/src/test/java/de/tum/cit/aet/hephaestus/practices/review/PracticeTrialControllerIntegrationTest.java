package de.tum.cit.aet.hephaestus.practices.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.tum.cit.aet.hephaestus.core.auth.domain.AiChoice;
import de.tum.cit.aet.hephaestus.core.exception.EntityNotFoundException;
import de.tum.cit.aet.hephaestus.core.mcp.McpTool;
import de.tum.cit.aet.hephaestus.core.mcp.McpTools;
import de.tum.cit.aet.hephaestus.integration.core.connection.IdentityProviderType;
import de.tum.cit.aet.hephaestus.practices.profile.ProfileOverviewRepository;
import de.tum.cit.aet.hephaestus.practices.result.ResultRetentionService;
import de.tum.cit.aet.hephaestus.practices.review.ReviewIntegrationData.Scenario;
import de.tum.cit.aet.hephaestus.practices.review.dto.TrialCitationDTO;
import de.tum.cit.aet.hephaestus.practices.review.dto.TrialDTO;
import de.tum.cit.aet.hephaestus.practices.spi.ReviewOrigin;
import de.tum.cit.aet.hephaestus.practices.spi.ReviewStatus;
import de.tum.cit.aet.hephaestus.testconfig.BaseIntegrationTest;
import de.tum.cit.aet.hephaestus.testconfig.ScheduledLocks;
import de.tum.cit.aet.hephaestus.workspace.Membership;
import de.tum.cit.aet.hephaestus.workspace.context.WorkspaceContext;
import de.tum.cit.aet.hephaestus.workspace.context.WorkspaceContextHolder;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PracticeTrialControllerIntegrationTest extends BaseIntegrationTest {
    @Autowired
    ReviewIntegrationData data;

    @Autowired
    ReviewAdmissionData admissions;

    @Autowired
    WebTestClient http;

    @Autowired
    ProfileOverviewRepository profiles;

    @Autowired
    ResultRetentionService retention;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PracticeTrialService trials;

    @Autowired
    List<McpTool> tools;

    @Autowired
    JsonMapper json;

    Scenario scenario;

    @BeforeEach
    void setUp() {
        databaseTestUtils.cleanDatabase();
        scenario = data.scenario();
    }

    @AfterEach
    void clearTheToolContext() {
        WorkspaceContextHolder.clearContext();
        SecurityContextHolder.clearContext();
    }

    /**
     * What a trial of a pull request found follows the same content availability as a review of it, on GitHub and on
     * GitLab, on the web route and in the MCP tool. The account chose Cloud, so the MCP tool shows the quote whenever
     * the content is available.
     */
    @ParameterizedTest
    @EnumSource(
            value = IdentityProviderType.class,
            names = {"GITHUB", "GITLAB"})
    void shouldShowNothingThatATrialFoundWhileARestrictionCoversThePullRequestAuthor(IdentityProviderType type) {
        String quote = "Closes the cup return issue";
        long workspaceId = scenario.workspace().getId();
        long requester = Objects.requireNonNull(scenario.account().getId());
        choose(requester, AiChoice.CLOUD);
        var author = data.pullRequestAuthor(scenario, type);
        UUID trial = admissions.completedTrial(scenario, quote);
        UUID runningTrial = admissions.runningTrial(scenario, quote);
        assertThat(quotes(read(trial))).containsExactly(quote);
        assertThat(mcpTrial(trial).path("outcome").asString()).isEqualTo("NOT_MET");
        assertThat(mcpQuotes(trial)).containsExactly(quote);

        UUID restriction = databaseTestUtils.erase(author.providerId(), author.userKey(), "");

        var withheld = read(trial);
        assertThat(withheld.outcome()).isNull();
        assertThat(withheld.outcomeRemoved()).isTrue();
        assertThat(trials.readForClient(workspaceId, trial, requester).detailShown())
                .isFalse();
        var withheldOverMcp = mcpTrial(trial);
        assertThat(withheldOverMcp.path("outcome").isNull()).isTrue();
        assertThat(withheldOverMcp.path("outcomeRemoved").asBoolean()).isTrue();
        assertThat(withheldOverMcp.path("detailWithheld").asBoolean()).isFalse();
        assertThat(withheldOverMcp.toString()).doesNotContain(quote);
        // Admission stores a running trial's outcome before the trial ends, so a running trial has nothing removed yet.
        var running = mcpTrial(runningTrial);
        assertThat(running.path("outcome").isNull()).isTrue();
        assertThat(running.path("outcomeRemoved").asBoolean()).isFalse();
        assertThat(running.toString()).doesNotContain(quote);

        jdbc.update("DELETE FROM identity_restriction WHERE id = ?", restriction);

        assertThat(quotes(read(trial))).containsExactly(quote);
        assertThat(mcpTrial(trial).path("outcome").asString()).isEqualTo("NOT_MET");
        assertThat(mcpQuotes(trial)).containsExactly(quote);
    }

    private static List<String> quotes(TrialDTO trial) {
        return Objects.requireNonNull(trial.outcome()).citations().stream()
                .map(TrialCitationDTO::quote)
                .toList();
    }

    private List<String> mcpQuotes(UUID trial) {
        return mcpTrial(trial)
                .path("citations")
                .valueStream()
                .map(citation -> citation.path("untrustedWorkText").asString())
                .toList();
    }

    /** The trial as the MCP tool get_practice_trial returns it to the admin who started it. */
    private JsonNode mcpTrial(UUID trial) {
        WorkspaceContextHolder.setContext(
                WorkspaceContext.fromWorkspace(scenario.workspace(), Set.of(Membership.WorkspaceRole.ADMIN), null));
        var jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .subject(Long.toString(Objects.requireNonNull(scenario.account().getId())))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        try {
            var result = tools.stream()
                    .filter(tool -> tool.definition().name().equals("get_practice_trial"))
                    .findFirst()
                    .orElseThrow()
                    .call(Map.of("trialId", trial.toString()));
            assertThat(result.isError()).as("the tool's error").isNotEqualTo(true);
            // The MCP server writes required null fields, so the tree keeps them as the client reads them.
            return McpTools.withNulls(json).valueToTree(result.structuredContent());
        } finally {
            clearTheToolContext();
        }
    }

    String root() {
        return "/workspaces/" + scenario.workspace().getWorkspaceSlug() + "/practice-trials";
    }

    WebTestClient.ResponseSpec start(String token, Map<String, String> body) {
        return http.post()
                .uri(root())
                .headers(h -> h.setBearerAuth(token))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange();
    }

    Map<String, String> trialOfScenario() {
        return Map.of(
                "practiceSlug",
                scenario.practice().getSlug(),
                "itemId",
                scenario.item().getId().toString());
    }

    @Test
    void shouldRefuseATrialToAMemberWhoIsNoAdmin() {
        var member = data.member(scenario.workspace().getId());
        start("mock-jwt-member-" + member.getId(), trialOfScenario())
                .expectStatus()
                .isForbidden()
                .expectBody(Void.class);
    }

    @Test
    void shouldRefuseATrialThatNamesTheItemTwiceOrNotAtAll() {
        start(
                        ReviewIntegrationData.memberToken(scenario),
                        Map.of(
                                "practiceSlug", scenario.practice().getSlug(),
                                "itemId", scenario.item().getId().toString(),
                                "itemUrl", "https://github.com/acme/app/pull/1"))
                .expectStatus()
                .isBadRequest()
                .expectBody(Void.class);
        start(
                        ReviewIntegrationData.memberToken(scenario),
                        Map.of("practiceSlug", scenario.practice().getSlug()))
                .expectStatus()
                .isBadRequest()
                .expectBody(Void.class);
    }

    @Test
    void shouldAnswerNotFoundForAPracticeThatTheWorkspaceLacks() {
        start(
                        ReviewIntegrationData.memberToken(scenario),
                        Map.of(
                                "practiceSlug",
                                "no-such-practice",
                                "itemId",
                                scenario.item().getId().toString()))
                .expectStatus()
                .isNotFound()
                .expectBody(Void.class);
    }

    @Test
    void shouldRefuseAnotherTrialWhileOneIsActive() {
        admissions.pending(scenario, Instant.now(), null, "item-version-" + UUID.randomUUID(), ReviewOrigin.TRIAL);
        start(ReviewIntegrationData.memberToken(scenario), trialOfScenario())
                .expectStatus()
                .isEqualTo(409)
                .expectBody()
                .jsonPath("$.detail")
                .isEqualTo("Another trial is still running in this workspace. Try again when it ends.");
    }

    @Test
    void shouldNotShowARunningTrialOnTheDevelopersPracticePage() {
        long developer = Objects.requireNonNull(scenario.account().getId());
        var trial = admissions.pending(
                scenario, Instant.now(), developer, "item-version-" + UUID.randomUUID(), ReviewOrigin.TRIAL);
        assertThat(profiles.activeReview(scenario.workspace().getId(), developer))
                .isEmpty();
        var request = admissions.pending(scenario, Instant.now(), developer);
        assertThat(profiles.activeReview(scenario.workspace().getId(), developer))
                .hasValueSatisfying(active -> assertThat(active.getReviewId())
                        .isEqualTo(request.review().getId())
                        .isNotEqualTo(trial.review().getId()));
    }

    @Test
    void shouldClearTheReportOfATrialThatEndedBeforeItsRetention() {
        var expired = endedTrial(Instant.now().minus(Duration.ofDays(31)));
        var recent = endedTrial(Instant.now().minus(Duration.ofDays(1)));

        ScheduledLocks.free(jdbc, ResultRetentionService.class, "purge");
        retention.purge();

        assertThat(read(expired).outcomeRemoved()).isTrue();
        assertThat(jdbc.queryForObject("SELECT report IS NULL FROM review WHERE id=?", Boolean.class, expired))
                .isTrue();
        assertThat(read(recent).outcomeRemoved()).isFalse();
        assertThat(jdbc.queryForObject("SELECT report IS NULL FROM review WHERE id=?", Boolean.class, recent))
                .isFalse();
    }

    private UUID endedTrial(Instant endedAt) {
        var trial = admissions.pending(
                scenario, Instant.now(), null, "item-version-" + UUID.randomUUID(), ReviewOrigin.TRIAL);
        UUID id = trial.review().getId();
        jdbc.update("UPDATE review_item SET state='TRIED' WHERE review_id=?", id);
        jdbc.update(
                "UPDATE review SET status='COMPLETE',completed_at=?,report=CAST(? AS jsonb) WHERE id=?",
                Timestamp.from(endedAt),
                "{\"schemaVersion\":1,\"candidates\":[]}",
                id);
        return id;
    }

    private TrialDTO read(UUID id) {
        return Objects.requireNonNull(http.get()
                .uri(root() + "/" + id)
                .headers(h -> h.setBearerAuth(ReviewIntegrationData.memberToken(scenario)))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(TrialDTO.class)
                .returnResult()
                .getResponseBody());
    }

    @Test
    void shouldReadATrialAndNotAReviewOfAnotherOrigin() {
        var trial = admissions.pending(
                scenario, Instant.now(), null, "item-version-" + UUID.randomUUID(), ReviewOrigin.TRIAL);
        var read = http.get()
                .uri(root() + "/" + trial.review().getId())
                .headers(h -> h.setBearerAuth(ReviewIntegrationData.memberToken(scenario)))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(TrialDTO.class)
                .returnResult()
                .getResponseBody();
        assertThat(read).isNotNull();
        assertThat(read.status()).isEqualTo(ReviewStatus.RUNNING);
        assertThat(read.practiceSlug()).isEqualTo(scenario.practice().getSlug());
        assertThat(read.itemId()).isEqualTo(scenario.item().getId().toString());
        assertThat(read.outcome()).isNull();

        var request = admissions.pending(scenario, Instant.now(), null);
        http.get()
                .uri(root() + "/" + request.review().getId())
                .headers(h -> h.setBearerAuth(ReviewIntegrationData.memberToken(scenario)))
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody(Void.class);
    }

    /**
     * ADR 0110, update of 2026-11-16: an admin's MCP client reads the problems and citations only of work whose people
     * chose Cloud, and only of a trial that the admin started.
     */
    @Test
    void shouldLetAnMcpClientReadTheDetailOnlyOfItsOwnTrialOfWorkWhosePeopleChoseCloud() {
        long developer = Objects.requireNonNull(scenario.account().getId());
        long requester = developer;
        long workspaceId = scenario.workspace().getId();
        UUID trial = admissions.completedTrial(scenario, "Closes the cup return issue");

        choose(developer, AiChoice.IN_HOUSE_ONLY);
        assertThat(trials.readForClient(workspaceId, trial, requester).detailShown())
                .isFalse();

        choose(developer, AiChoice.CLOUD);
        var shown = trials.readForClient(workspaceId, trial, requester);
        assertThat(shown.detailShown()).isTrue();
        assertThat(shown.trial().outcome()).isNotNull();
        // Another admin did not start this trial.
        assertThatThrownBy(() -> trials.readForClient(workspaceId, trial, requester + 1))
                .isInstanceOf(EntityNotFoundException.class);
        // A review of another origin is no trial.
        var request = admissions.pending(scenario, Instant.now(), developer);
        assertThatThrownBy(
                        () -> trials.readForClient(workspaceId, request.review().getId(), requester))
                .isInstanceOf(EntityNotFoundException.class);

        // Work that the review attributes to nobody, or to an account that is gone, has no one who chose Cloud.
        jdbc.update("UPDATE review_item SET detail = '{\"developerId\": null}' WHERE review_id = ?", trial);
        assertThat(trials.readForClient(workspaceId, trial, requester).detailShown())
                .isFalse();
        jdbc.update(
                "UPDATE review_item SET detail = jsonb_build_object('developerId', ?::bigint) WHERE review_id = ?",
                Long.MAX_VALUE,
                trial);
        var gone = trials.readForClient(workspaceId, trial, requester);
        assertThat(gone.detailShown()).isFalse();
        assertThat(gone.trial().outcome()).isNotNull();
    }

    private void choose(long accountId, AiChoice choice) {
        jdbc.update("UPDATE account SET ai_choice = ?, ai_choice_at = now() WHERE id = ?", choice.name(), accountId);
    }
}
