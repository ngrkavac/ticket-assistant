package com.example.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpSyncClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Health of the assistant's dependencies (T3.3): {@code ticketsMcp}, {@code requestLogMcp} and
 * {@code ollama}. Each probe has a 2 s timeout and its result is cached for 10 s (see {@link
 * CachedHealthIndicator}). Readiness is {@code readinessState, knowledgeBase, ticketsMcp, ollama}
 * (application.properties). The request log is deliberately not part of readiness: logging is best
 * effort, so a pod must keep serving when the log server is down; it is in the {@code health}
 * details for alerting.
 */
@Configuration
class HealthConfig {

  static final Duration TIMEOUT = Duration.ofSeconds(2);

  static final Duration CACHE_TTL = Duration.ofSeconds(10);

  private static final ObjectMapper JSON = new ObjectMapper();

  @Bean
  HealthIndicator ticketsMcp(ObjectProvider<List<McpSyncClient>> clients) {
    McpSyncClient client = find(clients, TicketDirectoryClient.CONNECTION);
    return cached(() -> ping(client, TicketDirectoryClient.CONNECTION));
  }

  @Bean
  HealthIndicator requestLogMcp(
      ObjectProvider<List<McpSyncClient>> clients, HelpdeskProperties props) {
    if (!props.requestLog().enabled()) {
      return () -> Health.unknown().withDetail("reason", "request logging is disabled").build();
    }
    String connection = props.requestLog().connection();
    McpSyncClient client = find(clients, connection);
    return cached(() -> ping(client, connection));
  }

  /** Down unless the Ollama server answers {@code GET /api/tags} and has the chat model. */
  @Bean
  HealthIndicator ollama(
      @Value("${spring.ai.ollama.base-url:http://localhost:11434}") String baseUrl,
      @Value("${spring.ai.ollama.chat.options.model:llama3.1}") String model) {
    HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    return cached(() -> checkOllama(http, baseUrl, model));
  }

  private static HealthIndicator cached(Supplier<Health> probe) {
    return new CachedHealthIndicator(probe, TIMEOUT, CACHE_TTL, System::nanoTime);
  }

  private static McpSyncClient find(
      ObjectProvider<List<McpSyncClient>> clients, String connection) {
    return clients.getIfAvailable(List::of).stream()
        .filter(c -> RequestLogClient.isConnection(c.getClientInfo(), connection))
        .findFirst()
        .orElse(null);
  }

  static Health ping(McpSyncClient client, String connection) {
    if (client == null) {
      return Health.down().withDetail("error", "no '" + connection + "' MCP connection").build();
    }
    // A ping is safe to repeat, so a call that ran into the lost session of a restarted server is
    // repeated once. With lazy initialization the ping also opens the session.
    McpClientSupervisor.call("ping " + connection, client::ping);
    return Health.up().build();
  }

  static Health checkOllama(HttpClient http, String baseUrl, String model) {
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(baseUrl.replaceAll("/+$", "") + "/api/tags"))
              .timeout(TIMEOUT)
              .GET()
              .build();
      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        return Health.down().withDetail("error", "HTTP " + response.statusCode()).build();
      }
      if (!hasModel(JSON.readTree(response.body()), model)) {
        return Health.down().withDetail("error", "model " + model + " is not pulled").build();
      }
      return Health.up().withDetail("model", model).build();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Health.down().withDetail("error", "interrupted").build();
    } catch (Exception e) {
      return Health.down().withDetail("error", e.getClass().getSimpleName()).build();
    }
  }

  /** Ollama lists "llama3.1:latest" for the model name "llama3.1". */
  static boolean hasModel(JsonNode tags, String model) {
    String wanted = model.contains(":") ? model : model + ":latest";
    for (JsonNode m : tags.path("models")) {
      String name = m.path("name").asText(m.path("model").asText(""));
      if (name.equals(wanted)) {
        return true;
      }
    }
    return false;
  }
}
