package de.tum.cit.aet.helios.deployment.approval;

import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.user.User;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/**
 * One row per (deployment, reviewer) tracking the lifecycle of an approval decision.
 *
 * <p>Sources of decisions are distinguished by {@link Via}:
 *
 * <ul>
 *   <li>{@code IN_APP} — A reviewer clicked Approve/Decline inside Helios.
 *   <li>{@code EMAIL_LINK} — A reviewer responded via a one-click link in a Helios-issued email
 *       (not yet wired). {@link #tokenHash} carries the SHA-256 of the link's token.
 *   <li>{@code AUTO} — Historical only: before 2.0.0 Helios auto-approved GitHub deployments on
 *       behalf of a deployer who was a required reviewer.
 * </ul>
 *
 * <p>The {@link State} machine starts in {@code PENDING}: a row is created for every required
 * reviewer when a deployment is queued. Once any sibling row for the same deployment resolves, the
 * remaining outstanding rows are flipped to {@code CONSUMED_BY_OTHER} in the same transaction so
 * the UI can show "already handled".
 */
@Entity
@Table(name = "deployment_approval_request")
@Getter
@Setter
@NoArgsConstructor
@ToString(exclude = {"heliosDeployment", "reviewer"})
public class DeploymentApprovalRequest {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "helios_deployment_id", nullable = false)
  private HeliosDeployment heliosDeployment;

  /**
   * Helios {@link User} row for the reviewer. Nullable because a required GitHub reviewer might
   * not (yet) have a corresponding Helios account; in that case {@link #reviewerLogin} still
   * carries the GitHub login so the row is meaningful for audit.
   */
  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "reviewer_id")
  private User reviewer;

  @Column(name = "reviewer_login", nullable = false, length = 255)
  private String reviewerLogin;

  /**
   * SHA-256 hex of the email-link token. Plaintext lives only in the URL. Null for {@code AUTO}
   * rows where no token is ever issued.
   */
  @Column(name = "token_hash", length = 64)
  private String tokenHash;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 40)
  private State state;

  @Enumerated(EnumType.STRING)
  @Column(length = 20)
  private Via via;

  @Column(name = "created_at", nullable = false, updatable = false)
  private OffsetDateTime createdAt;

  /**
   * When the approval-request email was <em>enqueued</em> for this reviewer — not a delivery
   * confirmation. {@code NatsNotificationPublisherService.send} is fire-and-forget and may suppress
   * the mail (eligibility gate, notifications disabled) or fail silently, so a non-null value means
   * "Helios attempted to notify", not "the reviewer received an email".
   */
  @Column(name = "email_sent_at")
  private OffsetDateTime emailSentAt;

  @Column(name = "responded_at")
  private OffsetDateTime respondedAt;

  /**
   * Null for {@code AUTO} and {@code IN_APP} rows (no TTL); set only for {@code EMAIL_LINK} rows
   * where the token expires 24h after issuance. See V53 migration for the schema.
   */
  @Column(name = "expires_at")
  private OffsetDateTime expiresAt;

  @Column(name = "failure_reason", columnDefinition = "TEXT")
  private String failureReason;

  @PrePersist
  protected void onCreate() {
    if (createdAt == null) {
      createdAt = OffsetDateTime.now();
    }
  }

  public enum State {
    /** A reviewer can still act on this. */
    PENDING,
    /** Reviewer approved. Terminal. */
    APPROVED,
    /** Reviewer declined. Terminal. */
    DECLINED,
    /** The request can no longer be acted on (e.g. the deployment was cancelled). Terminal. */
    EXPIRED,
    /** Another reviewer resolved the deployment first. Terminal. */
    CONSUMED_BY_OTHER,
    /**
     * Historical only: before 2.0.0 the user clicked Approve/Decline on a GitHub deployment but the
     * GitHub call failed. Kept so those rows still load; nothing creates it anymore.
     */
    FAILED_AT_GITHUB
  }

  public enum Via {
    /** Historical only: Helios auto-approved a GitHub deployment before 2.0.0. */
    AUTO,
    /** A reviewer used the Helios UI directly. */
    IN_APP,
    /** A reviewer clicked the link in a Helios-issued email. */
    EMAIL_LINK
  }
}
