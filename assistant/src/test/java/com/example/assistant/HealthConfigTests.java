package com.example.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration;
import org.springframework.ai.mcp.client.httpclient.autoconfigure.StreamableHttpHttpClientTransportAutoConfiguration;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** The probes of {@link HealthConfig} against an in-process MCP server and a fake Ollama. */
class HealthConfigTests {

  private static final String TOKEN = "secret";

  private final TestMcpServer tickets =
      new TestMcpServer(true, TOKEN, Map.of("listCustomers", "[\"acme\"]"));

  private HttpServer ollama;

  @AfterEach
  void stop() {
    tickets.close();
    if (ollama != null) {
      ollama.stop(0);
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(HelpdeskProperties.class)
  @Import({McpServiceTokenConfig.class, HealthConfig.class})
  static class Wiring {}

  /**
   * application.properties, with the ticket server at the test server and no request-log server.
   */
  private ApplicationContextRunner runner(String... extra) {
    return new ApplicationContextRunner()
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withConfiguration(
            AutoConfigurations.of(
                StreamableHttpHttpClientTransportAutoConfiguration.class,
                McpClientAutoConfiguration.class))
        .withUserConfiguration(Wiring.class)
        .withPropertyValues(
            "spring.ai.mcp.client.streamable-http.connections.tickets.url=" + tickets.url(),
            "spring.ai.mcp.client.streamable-http.connections.requestlog.url=http://127.0.0.1:1",
            "spring.ai.mcp.client.request-timeout=2s",
            "helpdesk.mcp.tokens.tickets=" + TOKEN)
        .withPropertyValues(extra);
  }

  private static Status status(
      org.springframework.context.ApplicationContext context, String name) {
    return context.getBean(name, HealthIndicator.class).health().getStatus();
  }

  @Test
  void ticketsMcpIsUpWhenTheServerRunsAndRequestLogMcpIsDownWhenItDoesNot() {
    tickets.start();
    runner()
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(status(context, "ticketsMcp")).isEqualTo(Status.UP);
              assertThat(status(context, "requestLogMcp")).isEqualTo(Status.DOWN);
            });
  }

  @Test
  void ticketsMcpIsDownWhenTheServerIsDownAndALaterProbeFindsItUp() {
    runner()
        .run(
            context -> {
              assertThat(status(context, "ticketsMcp")).isEqualTo(Status.DOWN);
              // the indicator caches for 10 s, so probe the client directly after the start
              tickets.start();
              var clients =
                  (java.util.List<io.modelcontextprotocol.client.McpSyncClient>)
                      context.getBean("mcpSyncClients");
              var ticketClient =
                  clients.stream()
                      .filter(c -> RequestLogClient.isConnection(c.getClientInfo(), "tickets"))
                      .findFirst()
                      .orElseThrow();
              assertThat(HealthConfig.ping(ticketClient, "tickets").getStatus())
                  .isEqualTo(Status.UP);
            });
  }

  @Test
  void aWrongServiceTokenIsDown() {
    tickets.start();
    runner("helpdesk.mcp.tokens.tickets=wrong")
        .run(context -> assertThat(status(context, "ticketsMcp")).isEqualTo(Status.DOWN));
  }

  @Test
  void aMissingConnectionIsDown() {
    assertThat(HealthConfig.ping(null, "tickets").getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void requestLogMcpIsUnknownWhenRequestLoggingIsOff() {
    runner("helpdesk.request-log.enabled=false")
        .run(context -> assertThat(status(context, "requestLogMcp")).isEqualTo(Status.UNKNOWN));
  }

  @Test
  void readinessHasTheTicketsServerAndOllamaButNotTheRequestLog() {
    runner()
        .run(
            context ->
                assertThat(
                        context
                            .getEnvironment()
                            .getProperty("management.endpoint.health.group.readiness.include"))
                    .isEqualTo("readinessState,knowledgeBase,ticketsMcp,ollama"));
  }

  private String startOllama(int httpStatus, String body) throws Exception {
    if (ollama != null) {
      ollama.stop(0);
    }
    ollama = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    ollama.createContext(
        "/api/tags",
        exchange -> {
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(httpStatus, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    ollama.start();
    return "http://127.0.0.1:" + ollama.getAddress().getPort();
  }

  private static Health check(String url, String model) {
    return HealthConfig.checkOllama(HttpClient.newHttpClient(), url, model);
  }

  @Test
  void ollamaIsUpWhenTheModelIsPulled() throws Exception {
    String url = startOllama(200, "{\"models\":[{\"name\":\"llama3.1:latest\"}]}");
    assertThat(check(url, "llama3.1").getStatus()).isEqualTo(Status.UP);
    assertThat(check(url + "/", "llama3.1:latest").getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void ollamaIsDownWhenTheModelIsMissing() throws Exception {
    String url = startOllama(200, "{\"models\":[{\"name\":\"llama3.1:8b\"}]}");
    Health health = check(url, "llama3.1");
    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    assertThat(health.getDetails().get("error").toString()).contains("not pulled");
    assertThat(check(url, "llama3.1:8b").getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void ollamaIsDownOnAnErrorAnOddAnswerOrNoServer() throws Exception {
    assertThat(check(startOllama(500, "{}"), "llama3.1").getStatus()).isEqualTo(Status.DOWN);
    assertThat(check(startOllama(200, "not json"), "llama3.1").getStatus()).isEqualTo(Status.DOWN);
    assertThat(check("http://127.0.0.1:1", "llama3.1").getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void ollamaBeanReadsTheConfiguredUrlAndModel() throws Exception {
    String url = startOllama(200, "{\"models\":[{\"name\":\"tiny:1b\"}]}");
    runner("spring.ai.ollama.base-url=" + url, "spring.ai.ollama.chat.options.model=tiny:1b")
        .run(context -> assertThat(status(context, "ollama")).isEqualTo(Status.UP));
  }
}
