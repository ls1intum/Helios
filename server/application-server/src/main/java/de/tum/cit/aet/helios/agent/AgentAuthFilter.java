package de.tum.cit.aet.helios.agent;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates {@code /api/agent/**} calls (except register) by bearer token. The token embeds the
 * agent id, so the agent is loaded by primary key. Deliberately not a Spring bean: it is added only
 * to the agent security chain (a filter bean would also be registered for every other request).
 */
@Log4j2
@RequiredArgsConstructor
public class AgentAuthFilter extends OncePerRequestFilter {

  public static final String AGENT_ATTRIBUTE = "agent";
  private static final String REGISTER_PATH = "/api/agent/register";
  private static final Pattern TOKEN = Pattern.compile("^agt-(\\d{1,18})-[A-Za-z0-9_-]{43}$");

  private final AgentRepository agentRepository;
  private final AgentTokenService tokenService;
  private final AgentService agentService;

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return REGISTER_PATH.equals(request.getRequestURI());
  }

  @Override
  protected void doFilterInternal(
      @NonNull HttpServletRequest request,
      @NonNull HttpServletResponse response,
      @NonNull FilterChain chain)
      throws ServletException, IOException {
    String header = request.getHeader("Authorization");
    if (header == null || !header.startsWith("Bearer ")) {
      unauthorized(response);
      return;
    }
    String token = header.substring(7).trim();
    Matcher m = TOKEN.matcher(token);
    if (!m.matches()) {
      unauthorized(response);
      return;
    }
    Agent agent = agentRepository.findById(Long.parseLong(m.group(1))).orElse(null);
    if (agent == null || !agent.isEnabled() || !tokenService.matches(token, agent.getTokenHash())) {
      unauthorized(response);
      return;
    }

    agentService.touch(agent.getId());
    request.setAttribute(AGENT_ATTRIBUTE, agent);
    SecurityContextHolder.getContext()
        .setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(
                agent.getName(), null, List.of(new SimpleGrantedAuthority("ROLE_AGENT"))));
    chain.doFilter(request, response);
  }

  private static void unauthorized(HttpServletResponse response) throws IOException {
    response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid agent credentials");
  }
}
