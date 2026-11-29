package com.example.assistant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.mock.env.MockEnvironment;

/** The prod profile fails fast, with one message listing every missing setting (T5.8). */
class ProdConfigGuardTests {

  private static MockEnvironment complete() {
    return new MockEnvironment()
        .withProperty(
            "spring.security.oauth2.resourceserver.jwt.issuer-uri", "https://idp.example/realm")
        .withProperty("spring.security.oauth2.resourceserver.jwt.audiences", "helpdesk-assistant")
        .withProperty("OLLAMA_URL", "http://ollama:11434")
        .withProperty("TICKETS_MCP_URL", "http://tickets:8081")
        .withProperty("helpdesk.mcp.tokens.tickets", "tickets-secret")
        .withProperty("REQUEST_LOG_MCP_URL", "http://requestlog:8082")
        .withProperty("helpdesk.mcp.tokens.requestlog", "requestlog-secret");
  }

  @Test
  void completeConfigurationPasses() {
    assertThat(ProdConfigGuard.problems(complete())).isEmpty();
    assertThatCode(() -> ProdConfigGuard.check(complete())).doesNotThrowAnyException();
  }

  @Test
  void everyMissingSettingIsListedInOneMessage() {
    // Blank and unresolved values, as the property files leave them without the env vars.
    var environment =
        new MockEnvironment()
            .withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", "")
            .withProperty("spring.security.oauth2.resourceserver.jwt.audiences", " ")
            .withProperty("OLLAMA_URL", "${OLLAMA_URL}")
            .withProperty("helpdesk.mcp.tokens.tickets", "");

    assertThat(ProdConfigGuard.problems(environment))
        .containsExactly(
            "OIDC_ISSUER_URI must be set (the base URL of the OIDC issuer)",
            "OIDC_AUDIENCE must be set",
            "OLLAMA_URL must be set (the base URL of Ollama)",
            "TICKETS_MCP_URL must be set (the base URL of the ticket MCP server)",
            "TICKETS_MCP_TOKEN must be set: every MCP request carries it as 'Authorization:"
                + " Bearer <token>'",
            "REQUEST_LOG_MCP_URL must be set (the base URL of the request-log MCP server, or set"
                + " REQUEST_LOG_ENABLED=false)",
            "REQUEST_LOG_MCP_TOKEN must be set: every MCP request carries it as 'Authorization:"
                + " Bearer <token>'");
    assertThatThrownBy(() -> ProdConfigGuard.check(environment))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("The prod profile is missing required configuration:\n  - ")
        .hasMessageContaining("\n  - OIDC_AUDIENCE must be set");
  }

  @Test
  void requestLogSettingsAreOptionalWhenItIsDisabled() {
    var environment =
        complete()
            .withProperty("helpdesk.request-log.enabled", "false")
            .withProperty("REQUEST_LOG_MCP_URL", "")
            .withProperty("helpdesk.mcp.tokens.requestlog", "");
    assertThat(ProdConfigGuard.problems(environment)).isEmpty();
  }

  @Test
  void urlsMustBeAbsoluteHttpUrls() {
    var environment =
        complete()
            .withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", "idp.example")
            .withProperty("OLLAMA_URL", "ftp://ollama")
            .withProperty("TICKETS_MCP_URL", "http://bad host")
            .withProperty("REQUEST_LOG_MCP_URL", "/mcp");
    assertThat(ProdConfigGuard.problems(environment))
        .containsExactly(
            "OIDC_ISSUER_URI must be an absolute http:// or https:// URL",
            "OLLAMA_URL must be an absolute http:// or https:// URL",
            "TICKETS_MCP_URL must be an absolute http:// or https:// URL",
            "REQUEST_LOG_MCP_URL must be an absolute http:// or https:// URL");
  }

  @Test
  void theLocalProfileIsRejectedTogetherWithProd() {
    var environment = complete();
    environment.setActiveProfiles("prod", "local");
    assertThat(ProdConfigGuard.problems(environment))
        .containsExactly(
            "the 'local' profile (no authentication) must not be active together with 'prod'");
  }

  @Test
  void secretsAndUrlCredentialsNeverAppearInTheMessage() {
    var environment =
        complete()
            .withProperty("OLLAMA_URL", "ftp://user:url-secret@ollama")
            .withProperty("helpdesk.mcp.tokens.requestlog", "")
            .withProperty("spring.security.oauth2.resourceserver.jwt.audiences", "");
    assertThatThrownBy(() -> ProdConfigGuard.check(environment))
        .hasMessageNotContaining("url-secret")
        .hasMessageNotContaining("tickets-secret");
  }

  @Test
  void prodStartupFailsWithTheFullList() {
    assumeTrue(
        Stream.of("OIDC_ISSUER_URI", "OLLAMA_URL", "TICKETS_MCP_URL", "TICKETS_MCP_TOKEN")
            .allMatch(name -> System.getenv(name) == null),
        "a required variable is set in the environment");
    assertThatThrownBy(
            () ->
                new SpringApplicationBuilder(AssistantApplication.class)
                    .properties("server.port=0", "management.server.port=0")
                    .profiles("prod")
                    .run()
                    .close())
        .hasMessageStartingWith("The prod profile is missing required configuration:")
        .hasMessageContaining("OIDC_ISSUER_URI must be set")
        .hasMessageContaining("OLLAMA_URL must be set")
        .hasMessageContaining("TICKETS_MCP_URL must be set")
        .hasMessageContaining("TICKETS_MCP_TOKEN must be set");
  }
}
