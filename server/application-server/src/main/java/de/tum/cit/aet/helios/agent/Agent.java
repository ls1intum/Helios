package de.tum.cit.aet.helios.agent;

import de.tum.cit.aet.helios.environment.Environment;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinTable;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Set;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/** A Helios Runner agent. Global (not tied to a repository). */
@Entity
@Table(name = "agent")
@Getter
@Setter
@NoArgsConstructor
@ToString
public class Agent {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, unique = true)
  private String name;

  @Column(name = "enrollment_token_hash")
  @ToString.Exclude
  private String enrollmentTokenHash;

  @Column(name = "token_hash")
  @ToString.Exclude
  private String tokenHash;

  @Column(nullable = false)
  private boolean enabled = true;

  @Column(name = "last_seen_at")
  private OffsetDateTime lastSeenAt;

  // environment_id is unique in the join table: an environment has at most one agent.
  @ManyToMany(fetch = FetchType.LAZY)
  @JoinTable(
      name = "agent_environment",
      joinColumns = @JoinColumn(name = "agent_id"),
      inverseJoinColumns = @JoinColumn(name = "environment_id"))
  @ToString.Exclude
  private Set<Environment> environments = new HashSet<>();
}
