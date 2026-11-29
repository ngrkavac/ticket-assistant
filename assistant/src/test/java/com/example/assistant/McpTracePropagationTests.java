package com.example.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.client.common.autoconfigure.properties.McpStreamableHttpClientProperties;
import org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** The current trace goes to the MCP servers as a W3C traceparent (T4.2). */
class McpTracePropagationTests {

  private static final String TOKEN = "stub-secret";

  private final TestMcpServer server =
      new TestMcpServer(true, TOKEN, Map.of("getTicket", "{\"id\":\"T-1001\"}")).start();

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(McpStreamableHttpClientProperties.class)
  @Import(McpServiceTokenConfig.class)
  static class Wiring {}

  @AfterEach
  void stopServer() {
    server.close();
  }

  private ApplicationContextRunner runner(boolean tracing) {
    ApplicationContextRunner runner = new ApplicationContextRunner();
    if (tracing) {
      runner =
          runner.withConfiguration(
              AutoConfigurations.of(
                  OpenTelemetryAutoConfiguration.class,
                  OpenTelemetryTracingAutoConfiguration.class));
    }
    return runner
        .withUserConfiguration(Wiring.class)
        .withPropertyValues(
            "management.tracing.sampling.probability=1.0",
            "spring.ai.mcp.client.streamable-http.connections.tickets.url=" + server.url(),
            "helpdesk.mcp.tokens.tickets=" + TOKEN);
  }

  private McpSyncClient client(McpSyncHttpClientRequestCustomizer customizer) {
    var transport =
        HttpClientStreamableHttpTransport.builder(server.url())
            .endpoint("/mcp")
            .httpRequestCustomizer(customizer)
            .build();
    return McpClient.sync(transport).requestTimeout(Duration.ofSeconds(5)).build();
  }

  @Test
  void aToolCallInsideASpanCarriesItsTraceAndStillTheToken() {
    runner(true)
        .run(
            context -> {
              var customizer = context.getBean(McpSyncHttpClientRequestCustomizer.class);
              assertThat(customizer).isInstanceOf(McpTracePropagation.class);
              Tracer tracer = context.getBean(Tracer.class);
              Span span = tracer.nextSpan().name("ask").start();
              try (Tracer.SpanInScope ignored = tracer.withSpan(span);
                  McpSyncClient client = client(customizer)) {
                client.initialize();
                client.listTools();
              } finally {
                span.end();
              }
              String traceId = span.context().traceId();
              // The requests the caller's thread makes (initialize, tools/list) carry the trace.
              // The initialized notification and the event stream are sent from the MCP SDK's own
              // threads, with no current span, and carry none; they are not part of a tool call.
              assertThat(server.traceparents.get(0)).startsWith("00-" + traceId + "-");
              assertThat(server.traceparents.get(server.traceparents.size() - 1))
                  .startsWith("00-" + traceId + "-");
              assertThat(server.traceparents)
                  .allSatisfy(
                      t ->
                          assertThat(t)
                              .satisfiesAnyOf(
                                  x -> assertThat(x).isEqualTo("none"),
                                  x -> assertThat(x).startsWith("00-" + traceId + "-")));
              assertThat(server.authorizations).containsOnly("Bearer " + TOKEN);
            });
  }

  @Test
  void withoutACurrentSpanNoTraceparentIsSent() {
    runner(true)
        .run(
            context -> {
              try (McpSyncClient client =
                  client(context.getBean(McpSyncHttpClientRequestCustomizer.class))) {
                client.initialize();
              }
              assertThat(server.traceparents).isNotEmpty().containsOnly("none");
            });
  }

  @Test
  void withoutTracingTheTokensAreSentAlone() {
    runner(false)
        .run(
            context ->
                assertThat(context.getBean(McpSyncHttpClientRequestCustomizer.class))
                    .isInstanceOf(McpServiceTokens.class));
  }
}
