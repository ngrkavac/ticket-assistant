package com.example.assistant;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

/**
 * Calls the LLM, with a cap on concurrent in-flight requests so slow model calls cannot pile up. A
 * request waits up to helpdesk.queue-wait for a permit before it is rejected with 429. Every
 * request that reaches the model is stored via {@link RequestLogClient}.
 */
@Service
class AssistantService {

  private static final Logger log = LoggerFactory.getLogger(AssistantService.class);

  /** K9 {@code helpdesk_ask_seconds{outcome=ok|error}}. */
  static final String ASK_METRIC = "helpdesk.ask";

  /** The {@code reason} of {@code helpdesk_ask_rejected_total} when no permit became free. */
  static final String REASON_BUSY = "busy";

  private final ChatClient chat;

  private final ModelTools tools;

  private final Semaphore permits;

  private final RequestLogClient requestLog;

  private final Duration queueWait;

  private final Duration retryAfter;

  private final MeterRegistry meters;

  AssistantService(
      ChatClient chat,
      ModelTools tools,
      HelpdeskProperties props,
      RequestLogClient requestLog,
      MeterRegistry meters) {
    this.chat = chat;
    this.meters = meters;
    this.tools = tools;
    this.requestLog = requestLog;
    this.permits = new Semaphore(props.maxConcurrentRequests());
    this.queueWait = props.queueWait();
    this.retryAfter = props.retryAfter();
  }

  /**
   * Asks the model on behalf of {@code principal}, for {@code customer} (already checked against
   * the principal by the caller). The user text is the question as typed. The customer goes into
   * the system prompt and, with the principal, into the tool context, where {@link
   * CustomerScopedToolCallback} limits every ticket tool call to it. The model is offered only the
   * tools the principal may use ({@link ModelTools}), and every tool call is collected in a {@link
   * ToolCallAudit}.
   */
  public String ask(String question, String customer, HelpdeskPrincipal principal) {
    Objects.requireNonNull(customer, "customer");
    Objects.requireNonNull(principal, "principal");
    try {
      if (!permits.tryAcquire(queueWait.toNanos(), TimeUnit.NANOSECONDS)) {
        throw busy();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw busy();
    }
    MDC.put("customer", customer);
    MDC.put("sub", hashed(principal.subject()));
    String requestId = currentRequestId();
    long start = System.nanoTime();
    String answer = null;
    String errorType = null;
    ToolCallAudit audit = new ToolCallAudit();
    try {
      answer =
          chat.prompt()
              .system(s -> s.param(ChatConfig.CUSTOMER_PARAM, customer))
              .toolCallbacks(tools.offeredTo(principal))
              .toolContext(
                  Map.of(
                      CustomerScopedToolCallback.CUSTOMER, customer,
                      CustomerScopedToolCallback.PRINCIPAL, principal,
                      CustomerScopedToolCallback.AUDIT, audit))
              .user(question)
              .call()
              .content();
      return answer;
    } catch (RuntimeException | Error e) {
      errorType = e.getClass().getSimpleName();
      throw e;
    } finally {
      Timer.builder(ASK_METRIC)
          .description("Time to answer an /ask request that reached the model")
          .tag("outcome", errorType == null ? "ok" : "error")
          .publishPercentileHistogram()
          .register(meters)
          .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
      permits.release();
      logWrites(requestId, principal, audit);
      requestLog.record(
          requestId,
          question,
          customer,
          answer,
          errorType,
          (System.nanoTime() - start) / 1_000_000,
          principal.subject(),
          audit.toJson());
      MDC.remove("customer");
      MDC.remove("sub");
    }
  }

  private TooManyRequestsException busy() {
    meters.counter(AskRateLimiter.REJECTED_METRIC, "reason", REASON_BUSY).increment();
    return new TooManyRequestsException(retryAfter);
  }

  /**
   * The user's subject for the logs: a short hash, so log lines of one user can be correlated
   * without the identifier itself being in the logs.
   */
  static String hashed(String subject) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(String.valueOf(subject).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest, 0, 6);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Every call of a write tool (e.g. {@code createTicket}) is logged with the user's subject, so
   * created tickets can be traced to a user (T1.5). The request log also gets the subject and
   * {@link ToolCallAudit#toJson()} as the K4 {@code userSubject} and {@code toolCalls}.
   */
  private static void logWrites(
      String requestId, HelpdeskPrincipal principal, ToolCallAudit audit) {
    for (ToolCallAudit.ToolCall call : audit.calls()) {
      if (CustomerScopedToolCallback.WRITE_TOOLS.contains(call.tool())) {
        log.info(
            "Request {}: tool {} by {} for customer {}: {} {}",
            requestId,
            call.tool(),
            principal.subject(),
            call.customer(),
            call.outcome(),
            call.resultId() == null ? "" : call.resultId());
      }
    }
    if (audit.dropped() > 0) {
      log.warn("Request {}: {} tool calls not audited (limit reached)", requestId, audit.dropped());
    }
  }

  /** Same id as the X-Request-Id header (set by {@link RequestIdFilter}). */
  private static String currentRequestId() {
    String id = MDC.get("requestId");
    return id != null ? id : UUID.randomUUID().toString();
  }
}
