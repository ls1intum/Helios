package de.tum.cit.aet.helios.environment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Where the Ansible playbook of a Helios Runner deployment lives: a GitHub repository
 * ({@code owner/name}), a branch and the playbook path relative to the repository root. A location
 * is all-or-nothing; the Helios Runner validates jobs with the same rules (for example, "." and
 * ".." are no owner or name).
 */
public record PlaybookLocation(String repository, String branch, String path) {

  private static final Pattern REPOSITORY = Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");
  private static final Pattern BRANCH = Pattern.compile("^[A-Za-z0-9._/-]+$");
  private static final Pattern PATH = Pattern.compile("^[A-Za-z0-9._/-]+\\.ya?ml$");

  // Column sizes of playbook_repository, playbook_branch and playbook_path.
  private static final int MAX_REPOSITORY_LENGTH = 200;
  private static final int MAX_BRANCH_LENGTH = 255;
  private static final int MAX_PATH_LENGTH = 500;

  /**
   * Validates a location. Returns empty when all three fields are blank.
   *
   * @throws ResponseStatusException (400) when only some fields are set or a field is invalid
   */
  public static Optional<PlaybookLocation> of(String repository, String branch, String path) {
    boolean hasRepository = !isBlank(repository);
    boolean hasBranch = !isBlank(branch);
    boolean hasPath = !isBlank(path);
    if (!hasRepository && !hasBranch && !hasPath) {
      return Optional.empty();
    }
    if (!hasRepository || !hasBranch || !hasPath) {
      List<String> missing = new ArrayList<>();
      if (!hasRepository) {
        missing.add("repository");
      }
      if (!hasBranch) {
        missing.add("branch");
      }
      if (!hasPath) {
        missing.add("path");
      }
      throw badRequest(
          "A playbook location needs a repository, a branch and a path; missing: "
              + String.join(", ", missing));
    }

    String repo = repository.strip();
    String br = branch.strip();
    String p = path.strip();
    if (repo.length() > MAX_REPOSITORY_LENGTH
        || !REPOSITORY.matcher(repo).matches()
        || Arrays.stream(repo.split("/")).anyMatch(part -> part.equals(".") || part.equals(".."))) {
      throw badRequest("Invalid playbook repository: expected owner/name");
    }
    if (br.length() > MAX_BRANCH_LENGTH
        || !BRANCH.matcher(br).matches()
        || br.contains("..")
        || br.startsWith("-")
        || br.startsWith("/")) {
      throw badRequest("Invalid playbook branch");
    }
    if (p.length() > MAX_PATH_LENGTH
        || !PATH.matcher(p).matches()
        || p.startsWith("/")
        || p.startsWith("-")
        || Arrays.asList(p.split("/")).contains("..")) {
      throw badRequest(
          "Invalid playbook path: expected a relative path to a .yml or .yaml file");
    }
    return Optional.of(new PlaybookLocation(repo, br, p));
  }

  /**
   * Validates a location sent in an update whose three keys are not all omitted: all three empty
   * clears it (empty result); omitting only some keys is rejected, so a stray empty field never
   * clears a location.
   *
   * @throws ResponseStatusException (400) when some keys are null or the location is invalid
   */
  public static Optional<PlaybookLocation> ofUpdate(String repository, String branch, String path) {
    if (repository == null || branch == null || path == null) {
      throw badRequest(
          "A playbook location needs a repository, a branch and a path; send all three, "
              + "or all three empty to clear it");
    }
    return of(repository, branch, path);
  }

  /** The playbook file on GitHub. */
  public String htmlUrl() {
    return "https://github.com/" + repository + "/blob/" + branch + "/" + path;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }
}
