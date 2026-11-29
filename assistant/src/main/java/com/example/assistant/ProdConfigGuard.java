package com.example.assistant;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Fail-fast validation of the {@code prod} profile (T5.8, contracts K5 and K8).
 *
 * <p>Checks every required setting and fails startup with one message that lists all problems, so
 * an operator fixes a Secret or ConfigMap once instead of once per restart:
 *
 * <ul>
 *   <li>{@code OIDC_ISSUER_URI}: set, an absolute http(s) URL; {@code OIDC_AUDIENCE}: not blank;
 *   <li>{@code OLLAMA_URL}, {@code TICKETS_MCP_URL}: set, absolute http(s) URLs. These are read
 *       from the environment variables themselves, because application.properties defaults them to
 *       localhost, which is right for development and wrong in a cluster;
 *   <li>{@code TICKETS_MCP_TOKEN}: set (K5);
 *   <li>{@code REQUEST_LOG_MCP_URL} and {@code REQUEST_LOG_MCP_TOKEN}: set, unless {@code
 *       REQUEST_LOG_ENABLED=false};
 *   <li>the {@code local} profile (no authentication) is not active together with {@code prod}.
 * </ul>
 *
 * <p>The message names the environment variables only and never echoes a value, so no secret or URL
 * credential reaches the logs. Runs as a {@link BeanFactoryPostProcessor}, so it fails before the
 * security configuration, the MCP clients or the model are built. The Helm chart checks the same
 * variables (stream C); this guard covers every other way to run the image.
 */
@Configuration(proxyBeanMethods = false)
@Profile("prod")
class ProdConfigGuard {

  @Bean
  static BeanFactoryPostProcessor prodConfigCheck(Environment environment) {
    return beanFactory -> check(environment);
  }

  static void check(Environment environment) {
    List<String> problems = problems(environment);
    if (!problems.isEmpty()) {
      throw new IllegalStateException(
          "The prod profile is missing required configuration:\n  - "
              + String.join("\n  - ", problems));
    }
  }

  static List<String> problems(Environment environment) {
    List<String> problems = new ArrayList<>();
    if (Arrays.asList(environment.getActiveProfiles()).contains("local")) {
      problems.add(
          "the 'local' profile (no authentication) must not be active together with 'prod'");
    }
    requireUrl(
        problems,
        read(environment, "spring.security.oauth2.resourceserver.jwt.issuer-uri"),
        "OIDC_ISSUER_URI",
        "the OIDC issuer");
    requireSet(
        problems,
        read(environment, "spring.security.oauth2.resourceserver.jwt.audiences"),
        "OIDC_AUDIENCE");
    requireUrl(problems, read(environment, "OLLAMA_URL"), "OLLAMA_URL", "Ollama");
    requireUrl(
        problems, read(environment, "TICKETS_MCP_URL"), "TICKETS_MCP_URL", "the ticket MCP server");
    requireToken(problems, read(environment, "helpdesk.mcp.tokens.tickets"), "TICKETS_MCP_TOKEN");
    if (!"false".equalsIgnoreCase(read(environment, "helpdesk.request-log.enabled"))) {
      requireUrl(
          problems,
          read(environment, "REQUEST_LOG_MCP_URL"),
          "REQUEST_LOG_MCP_URL",
          "the request-log MCP server, or set REQUEST_LOG_ENABLED=false");
      requireToken(
          problems, read(environment, "helpdesk.mcp.tokens.requestlog"), "REQUEST_LOG_MCP_TOKEN");
    }
    return problems;
  }

  private static void requireSet(List<String> problems, String value, String variable) {
    if (value == null) {
      problems.add(variable + " must be set");
    }
  }

  private static void requireToken(List<String> problems, String value, String variable) {
    if (value == null) {
      problems.add(
          variable
              + " must be set: every MCP request carries it as 'Authorization: Bearer <token>'");
    }
  }

  private static void requireUrl(
      List<String> problems, String value, String variable, String what) {
    if (value == null) {
      problems.add(variable + " must be set (the base URL of " + what + ")");
    } else if (!isHttpUrl(value)) {
      problems.add(variable + " must be an absolute http:// or https:// URL");
    }
  }

  private static boolean isHttpUrl(String value) {
    try {
      URI uri = URI.create(value.strip());
      return uri.getHost() != null
          && ("http".equalsIgnoreCase(uri.getScheme())
              || "https".equalsIgnoreCase(uri.getScheme()));
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** The property's value, or {@code null} if it is unset, blank or an unresolved placeholder. */
  private static String read(Environment environment, String property) {
    String value;
    try {
      value = environment.getProperty(property);
    } catch (IllegalArgumentException unresolvedPlaceholder) {
      return null;
    }
    return value == null || value.isBlank() || value.startsWith("${") ? null : value;
  }
}
