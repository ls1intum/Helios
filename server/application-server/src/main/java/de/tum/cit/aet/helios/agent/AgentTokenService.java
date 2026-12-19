package de.tum.cit.aet.helios.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.stereotype.Service;

/**
 * Generates and verifies agent tokens. Enrollment tokens are {@code enr-} plus 256 random bits,
 * agent tokens are {@code agt-<agentId>-} plus 256 random bits. Only SHA-256 hashes are stored.
 */
@Service
public class AgentTokenService {

  private static final int SECRET_BYTES = 32;

  private final SecureRandom random = new SecureRandom();

  public String newEnrollmentToken() {
    return "enr-" + secret();
  }

  public String newAgentToken(long agentId) {
    return "agt-" + agentId + "-" + secret();
  }

  /** SHA-256 of the token as lower-case hex. */
  public String hash(String token) {
    return HexFormat.of().formatHex(digest(token));
  }

  /** Constant-time check of a presented token against a stored hash. */
  public boolean matches(String token, String hash) {
    if (token == null || hash == null) {
      return false;
    }
    return MessageDigest.isEqual(
        hash(token).getBytes(StandardCharsets.UTF_8), hash.getBytes(StandardCharsets.UTF_8));
  }

  private String secret() {
    byte[] bytes = new byte[SECRET_BYTES];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static byte[] digest(String token) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
