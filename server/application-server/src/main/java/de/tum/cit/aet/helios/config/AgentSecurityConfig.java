package de.tum.cit.aet.helios.config;

import de.tum.cit.aet.helios.agent.AgentAuthFilter;
import de.tum.cit.aet.helios.agent.AgentRepository;
import de.tum.cit.aet.helios.agent.AgentService;
import de.tum.cit.aet.helios.agent.AgentTokenService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Separate chain for the Helios Runner agent API. It matches first and only for
 * {@code /api/agent/**}; the rules of the main chain stay untouched.
 */
@Configuration
@RequiredArgsConstructor
public class AgentSecurityConfig {

  private final AgentRepository agentRepository;
  private final AgentTokenService tokenService;
  private final AgentService agentService;

  @Bean
  @Order(1)
  public SecurityFilterChain agentFilterChain(HttpSecurity http) throws Exception {
    http.securityMatcher("/api/agent/**")
        // CSRF does not apply: agents authenticate with a bearer token that browsers never send
        // automatically.
        .csrf(csrf -> csrf.ignoringRequestMatchers("/api/agent/**"))
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers("/api/agent/register")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .exceptionHandling(
            e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
        .addFilterBefore(
            new AgentAuthFilter(agentRepository, tokenService, agentService),
            UsernamePasswordAuthenticationFilter.class);
    return http.build();
  }
}
