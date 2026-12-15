package com.reliefgrid;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "app.role", havingValue = "worker")
public class MatchingWorker {
  private static final Logger log = LoggerFactory.getLogger(MatchingWorker.class);

  private final StorageCoordinator storage;
  private final MatchingService matching;
  private final RabbitListenerEndpointRegistry listeners;
  private final RabbitTemplate rabbit;

  @Value("${app.matching.recovery-timeout-seconds:120}")
  private long recoveryTimeoutSeconds;

  @Autowired
  MatchingWorker(StorageCoordinator storage, MatchingService matching,
      RabbitListenerEndpointRegistry listeners, RabbitTemplate rabbit) {
    this.storage = storage;
    this.matching = matching;
    this.listeners = listeners;
    this.rabbit = rabbit;
  }

  MatchingWorker(StorageCoordinator storage, MatchingService matching) {
    this(storage, matching, null, null);
  }

  @RabbitListener(id = "matchingWorkerListener", queues = MessagingConfiguration.QUEUE)
  public void handle(Map<String, Object> event) {
    String type = String.valueOf(event.getOrDefault("event_type", "request.created"));

    if ("request.created".equals(type)) {
      Map<String, Object> request = storage.get(
          String.valueOf(event.get("request_id")),
          "requests");

      if (request != null
          && !Set.of("MATCHED", "ASSIGNED", "COMPLETED", "CANCELLED")
              .contains(String.valueOf(request.get("status")))) {
        matching.match(request);
      }
      return;
    }

    if ("resource.created".equals(type) || "resource.available".equals(type)) {
      Map<String, Object> resource = storage.get(
          String.valueOf(event.get("resource_id")),
          "resources");

      if (resource == null) {
        return;
      }

      String resourceType = String.valueOf(resource.get("resource_type"));
      List<Map<String, Object>> requests = storage.list(
          "requests",
          Map.of("request_type", resourceType, "status", "PENDING"));
      Collections.reverse(requests);

      int matched = 0;
      for (Map<String, Object> request : requests) {
        Map<String, Object> result = matching.match(request);
        if (result != null && "MATCHED".equals(result.get("status"))) {
          matched++;
        }
      }
      log.info(
          "Resource event {} for {} ({}) triggered retries for {} pending requests; {} matched",
          type, resource.get("resource_id"), resourceType, requests.size(), matched);
      return;
    }

    throw new IllegalArgumentException("Unsupported matching event: " + type);
  }

  @Scheduled(fixedDelayString = "${app.matching.recovery-interval-ms:30000}")
  public void recoverStaleMatchingAttempts() {
    try {
      matching.recoverStaleAttempts(Duration.ofSeconds(recoveryTimeoutSeconds));
      matching.retryPendingRequests();
    } catch (RuntimeException error) {
      log.warn("Matching saga recovery pass failed; it will retry on the next scheduled pass", error);
    }
  }

  @GetMapping("/health")
  public ResponseEntity<Map<String, String>> health() {
    return ResponseEntity.ok(Map.of("status", "ok", "service", "matching-worker"));
  }

  @GetMapping("/health/live")
  public ResponseEntity<Map<String, String>> live() {
    if (!listenerRunning()) {
      return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
          .body(Map.of("status", "unhealthy", "service", "matching-worker"));
    }
    return ResponseEntity.ok(Map.of("status", "live", "service", "matching-worker"));
  }

  @GetMapping("/health/ready")
  public ResponseEntity<Map<String, String>> ready() {
    if (!listenerRunning()) {
      return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
          .body(Map.of("status", "not-ready", "reason", "message listener is stopped"));
    }
    try {
      storage.checkReady();
      rabbit.execute(channel -> channel.queueDeclarePassive(MessagingConfiguration.QUEUE));
      return ResponseEntity.ok(Map.of("status", "ready", "service", "matching-worker"));
    } catch (RuntimeException error) {
      return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
          .body(Map.of("status", "not-ready", "reason", "storage unavailable"));
    }
  }

  private boolean listenerRunning() {
    if (listeners == null) {
      return false;
    }
    var listener = listeners.getListenerContainer("matchingWorkerListener");
    return listener != null && listener.isRunning();
  }
}
