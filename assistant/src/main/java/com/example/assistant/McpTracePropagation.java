package com.example.assistant;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.common.McpTransportContext;
import java.net.URI;
import java.net.http.HttpRequest;

/**
 * Sends the current trace to the MCP servers (T4.2): every MCP HTTP request carries the W3C {@code
 * traceparent} header of the span that is current on the calling thread, so a tool call shows up as
 * a child in the ticket server's trace. The MCP client does not do this on its own. Requests made
 * with no current span (for example the MCP session handshake outside a request) carry none. Runs
 * after {@code delegate} (the service tokens).
 */
final class McpTracePropagation implements McpSyncHttpClientRequestCustomizer {

  private final McpSyncHttpClientRequestCustomizer delegate;

  private final Tracer tracer;

  private final Propagator propagator;

  McpTracePropagation(
      McpSyncHttpClientRequestCustomizer delegate, Tracer tracer, Propagator propagator) {
    this.delegate = delegate;
    this.tracer = tracer;
    this.propagator = propagator;
  }

  @Override
  public void customize(
      HttpRequest.Builder builder,
      String method,
      URI endpoint,
      String body,
      McpTransportContext context) {
    delegate.customize(builder, method, endpoint, body, context);
    Span span = tracer.currentSpan();
    if (span != null) {
      propagator.inject(span.context(), builder, HttpRequest.Builder::setHeader);
    }
  }
}
