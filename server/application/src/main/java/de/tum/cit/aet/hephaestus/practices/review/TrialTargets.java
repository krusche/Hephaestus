package de.tum.cit.aet.hephaestus.practices.review;

import de.tum.cit.aet.hephaestus.core.auth.domain.Account;
import de.tum.cit.aet.hephaestus.core.auth.domain.AiChoice;
import de.tum.cit.aet.hephaestus.core.auth.spi.CommittedConsentQuery;
import de.tum.cit.aet.hephaestus.core.exception.EntityNotFoundException;
import de.tum.cit.aet.hephaestus.core.privacy.spi.PersonProcessingSuppression;
import de.tum.cit.aet.hephaestus.core.runtime.ConditionalOnServerRole;
import de.tum.cit.aet.hephaestus.integration.core.framework.ItemDescriptorRegistry;
import de.tum.cit.aet.hephaestus.integration.core.spi.ItemDescriptor;
import de.tum.cit.aet.hephaestus.integration.core.spi.ItemRef;
import de.tum.cit.aet.hephaestus.integration.core.spi.ItemVersion;
import de.tum.cit.aet.hephaestus.integration.core.spi.SubmittedVersions;
import de.tum.cit.aet.hephaestus.integration.core.spi.TeamItems;
import de.tum.cit.aet.hephaestus.practices.review.model.Review;
import de.tum.cit.aet.hephaestus.practices.review.model.ReviewItem;
import de.tum.cit.aet.hephaestus.practices.spi.ReviewAudience;
import de.tum.cit.aet.hephaestus.practices.spi.ReviewContentAvailability;
import de.tum.cit.aet.hephaestus.practices.spi.ReviewRequest;
import de.tum.cit.aet.hephaestus.practices.spi.ReviewVersionKind;
import de.tum.cit.aet.hephaestus.practices.spi.TeamAiReviewCheck;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * What a trial may read (ADR 0118 decision 8 and its amendment of 2026-12-09): GitHub and GitLab work with roles, or a
 * team's submitted work of a reviewable kind. A trial of a team's work reads what a team review reads.
 */
@Service
@ConditionalOnServerRole
@RequiredArgsConstructor
class TrialTargets {
    private final ItemDescriptorRegistry descriptors;
    private final TeamItems teams;
    private final SubmittedVersions submittedVersions;
    private final TeamAiReviewCheck teamAi;
    private final ReviewContentAvailability content;
    private final ProductItemQuery items;
    private final PersonProcessingSuppression suppression;
    private final ReviewRepository reviews;
    private final CommittedConsentQuery consents;

    /**
     * Refuses an item that a trial cannot read, before its pin fetches anything. For a team's work, the trial pins one
     * submitted version, and its audience is the team that owns the item, as a team review's is.
     *
     * @param versionId the submitted version to try; null tries the newest that can still be read
     * @return whether the trial pins a submitted version
     */
    boolean target(long workspaceId, ItemRef item, @Nullable UUID versionId, ReviewRequest.ReviewRequestBuilder trial) {
        var descriptor = descriptors.descriptorFor(item.kind());
        boolean teamWork = item.kind().isTeamWork()
                && descriptor.map(ItemDescriptor::reviewable).orElse(false);
        // A kind without roles, such as a repository, has nobody to review.
        if (!teamWork
                && (!item.kind().value().startsWith("scm.")
                        || descriptor.map(d -> d.roles().isEmpty()).orElse(true)))
            throw new ReviewRequestRejected(
                    ReviewRequestRejected.Reason.ITEM_INELIGIBLE,
                    "A trial can read a GitHub or GitLab pull request, merge request or issue, or a team's submitted"
                            + " work.");
        if (!teamWork) {
            if (versionId != null)
                throw new ReviewRequestRejected(
                        ReviewRequestRejected.Reason.ITEM_INELIGIBLE,
                        "Only a team's submitted work has versions to name.");
            return false;
        }
        long teamItem = Objects.requireNonNull(item.sourceId());
        var team = teams.teamOf(workspaceId, teamItem)
                .orElseThrow(() -> new EntityNotFoundException("Item", Long.toString(item.itemId())));
        trial.version(new ItemVersion(version(workspaceId, teamItem, versionId).toString(), null))
                .audience(ReviewAudience.TEAM)
                .audienceTeamId(team);
        return true;
    }

    /**
     * A stored report that the trial shows.
     *
     * @param detailShown whether the admin's MCP client may read the problems and citations of what it found
     */
    record Shown(String report, boolean detailShown) {}

    /**
     * The stored report that the trial may show, or null when it shows nothing it found. It goes as the results of a
     * review of the same work go, and it ends with its version.
     *
     * <ol>
     *   <li>The content checks come first.
     *   <li>The report is read from the database after them, never from the loaded trial: an erasure can clear the
     *       report before it clears the attribution that the checks read, and admission can store a report after the
     *       trial loaded.
     *   <li>The AI rules are read for that report, after it: a report stored after a person changed their choice, or
     *       after the team AI rule turned off, is read under the changed rule.
     *   <li>The report is confirmed after the rules: a report cleared while the rules were read shows nothing.
     *   <li>The version is read last: a version can end by the database clock while an erasure clears that
     *       attribution, and an ended version stays ended.
     * </ol>
     *
     * @param members the trial's memberships, which name the people that the review attributes the item to
     */
    @Nullable
    Shown report(long workspaceId, Review trial, List<ReviewItem> members) {
        if (withholdsContent(workspaceId, trial)) return null;
        var report = reviews.findStoredReport(workspaceId, trial.getId()).orElse(null);
        if (report == null) return null;
        boolean detailShown = detailShown(workspaceId, trial, members);
        if (!reviews.hasStoredReport(workspaceId, trial.getId())) return null;
        return readEndedVersion(workspaceId, trial) ? null : new Shown(report, detailShown);
    }

    /** Whether the review routes withhold the content of the trial's work now, or the work is gone. */
    private boolean withholdsContent(long workspaceId, Review trial) {
        return !content.available(workspaceId, trial.getId()) || sourceSuppressed(workspaceId, trial);
    }

    private boolean sourceSuppressed(long workspaceId, Review trial) {
        var item = items.find(workspaceId, trial.getItemId()).orElse(null);
        return item == null
                || (item.sourceId() != null
                        && suppression.isSourceSuppressed(
                                workspaceId, item.kind().value(), item.sourceId()));
    }

    /**
     * Whether the admin's MCP client may read the problems and citations (ADR 0110, update of 2026-11-16): every person
     * whose work the trial read chose Cloud and is not suppressed. The people are those the review attributes the item
     * to, as model routing reads them. Work attributed to nobody, or to an account that is gone, has no one who chose
     * Cloud.
     */
    private boolean detailShown(long workspaceId, Review trial, List<ReviewItem> members) {
        var item = items.find(workspaceId, trial.getItemId()).orElse(null);
        if (item == null) return false;
        // A team's submitted work is the team's shared work: the team AI rule governs it, not each member's choice
        // (ADR 0118, amendment of 2026-12-09).
        if (item.kind().isTeamWork()) return teamAi.permits(workspaceId, trial.getId());
        return !members.isEmpty()
                && members.stream().allMatch(member -> {
                    var developer = member.getDetail() == null
                            ? null
                            : member.getDetail().get("developerId");
                    return developer != null && developer.isIntegralNumber() && chosenCloud(developer.longValue());
                });
    }

    /**
     * The choice comes from the account's row, not an account that this transaction already loaded. An account that is
     * being erased, or is erased, chose nothing that still counts.
     */
    private boolean chosenCloud(long developerId) {
        return !suppression.isAccountSuppressed(developerId)
                && consents.committedConsent(developerId)
                        .map(consent -> consent.status() != Account.Status.DELETING
                                && consent.status() != Account.Status.DELETED
                                && consent.aiChoice() == AiChoice.CLOUD)
                        .orElse(false);
    }

    /**
     * Whether the trial read a submitted version that can no longer be read. Nothing derived from a version outlives it
     * (ADR 0165), so the trial then shows nothing it found, even before the cleanup clears its report. A version that
     * the workspace does not know reads as ended.
     */
    private boolean readEndedVersion(long workspaceId, Review trial) {
        if (trial.getVersionKind() != ReviewVersionKind.SUBMITTED_VERSION) return false;
        var version = trial.getItemVersion();
        if (version == null) return true;
        UUID id;
        try {
            id = UUID.fromString(version);
        } catch (IllegalArgumentException notAVersion) {
            return true;
        }
        var ref = SubmittedVersions.Ref.of(
                submittedVersions.itemsOf(workspaceId, List.of(id)).get(id), version);
        return ref == null
                || submittedVersions
                                .states(workspaceId, List.of(ref))
                                .getOrDefault(ref, SubmittedVersions.State.UNKNOWN)
                        != SubmittedVersions.State.AVAILABLE;
    }

    /** A version of another item reads as one that does not exist, so a refusal shows nothing of another team's work. */
    private UUID version(long workspaceId, long teamItem, @Nullable UUID named) {
        if (named == null)
            return teams.newestAvailableVersion(workspaceId, teamItem)
                    .orElseThrow(() -> new ReviewRequestRejected(
                            ReviewRequestRejected.Reason.ITEM_INELIGIBLE,
                            "The team has no submitted version of this work that can still be read."));
        if (!Objects.equals(
                submittedVersions.itemsOf(workspaceId, List.of(named)).get(named), teamItem))
            throw new EntityNotFoundException("Submitted version", named.toString());
        var ref = new SubmittedVersions.Ref(teamItem, named);
        switch (submittedVersions
                .states(workspaceId, List.of(ref))
                .getOrDefault(ref, SubmittedVersions.State.UNKNOWN)) {
            case AVAILABLE -> {}
            case ENDED -> throw ended(null);
            case UNKNOWN -> throw new EntityNotFoundException("Submitted version", named.toString());
        }
        return named;
    }

    /** The answer of a team review request for a version that ended, so a trial of it answers alike. */
    static ReviewRequestRejected ended(@Nullable Throwable cause) {
        return new ReviewRequestRejected(
                ReviewRequestRejected.Reason.ITEM_INELIGIBLE,
                "This version was withdrawn or has expired, so it cannot be reviewed.",
                null,
                cause);
    }
}
