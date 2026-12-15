package com.reliefgrid;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class StorageCoordinator {
  private static final Logger log = LoggerFactory.getLogger(StorageCoordinator.class);
  private static final String NODE_COLLECTION = "service_nodes";

  private final AppProperties properties;
  private final List<MongoClient> clients = new ArrayList<>();
  private final List<MongoDatabase> databases = new ArrayList<>();
  private final String nodeId;

  StorageCoordinator(AppProperties properties) {
    this.properties = properties;
    String hostname = System.getenv("HOSTNAME");
    this.nodeId = hostname == null || hostname.isBlank()
        ? properties.role() + "-" + UUID.randomUUID()
        : properties.role() + "-" + hostname;
  }

  @PostConstruct
  void connect() {
    for (String uri : List.of(
        properties.mongo().shard0Uri(),
        properties.mongo().shard1Uri(),
        properties.mongo().shard2Uri())) {
      MongoClientSettings settings = MongoClientSettings.builder()
          .applyConnectionString(new ConnectionString(uri))
          .writeConcern(WriteConcern.MAJORITY)
          .build();

      MongoClient client = MongoClients.create(settings);

      try {
        client.getDatabase("admin").runCommand(new Document("ping", 1));
      } catch (Exception error) {
        client.close();
        clients.forEach(MongoClient::close);
        throw new IllegalStateException(
            "MongoDB is required but one or more shard replica sets are unavailable",
            error);
      }

      clients.add(client);
      databases.add(client.getDatabase(properties.mongo().db()));
    }
    publishServiceHeartbeat();
  }

  public void checkReady() {
    clients.forEach(client -> client.getDatabase("admin").runCommand(new Document("ping", 1)));
  }

  public static int shardFor(String id) {
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256")
          .digest(id.getBytes(StandardCharsets.UTF_8));
      return new java.math.BigInteger(1, hash)
          .mod(java.math.BigInteger.valueOf(3))
          .intValue();
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  private MongoCollection<Document> collection(String id, String kind) {
    return databases.get(shardFor(id)).getCollection(kind);
  }

  private static Map<String, Object> map(Document source) {
    if (source == null) {
      return null;
    }

    var copy = new LinkedHashMap<String, Object>(source);
    copy.remove("_id");
    return copy;
  }

  private static Document document(Map<String, Object> value, String id) {
    var result = new Document(value);
    result.put("_id", id);
    return result;
  }

  public Map<String, Object> put(String id, String kind, Map<String, Object> value) {
    collection(id, kind).replaceOne(
        Filters.eq("_id", id),
        document(value, id),
        new ReplaceOptions().upsert(true));
    return new LinkedHashMap<>(value);
  }

  public Map<String, Object> get(String id, String kind) {
    return map(collection(id, kind).find(Filters.eq("_id", id)).first());
  }

  public boolean delete(String id, String kind) {
    return collection(id, kind)
        .deleteOne(Filters.eq("_id", id))
        .getDeletedCount() == 1;
  }

  public List<Map<String, Object>> list(String kind, Map<String, Object> filters) {
    List<Bson> criteria = new ArrayList<>();

    filters.forEach((key, value) -> {
      if (value != null) {
        criteria.add(Filters.eq(key, value));
      }
    });

    Bson query = criteria.isEmpty() ? new Document() : Filters.and(criteria);
    List<Map<String, Object>> values = new ArrayList<>();

    for (MongoDatabase database : databases) {
      database.getCollection(kind)
          .find(query)
          .sort(Sorts.descending("created_at"))
          .forEach(document -> values.add(map(document)));
    }

    values.sort((first, second) ->
        String.valueOf(second.get("created_at")).compareTo(
            String.valueOf(first.get("created_at"))));
    return values;
  }

  public Map<String, Object> reserveResource(
      String resourceId,
      String requestId,
      int quantity) {
    return reserveResource(
        resourceId,
        requestId,
        UUID.randomUUID().toString(),
        quantity);
  }

  public Map<String, Object> claimRequest(String requestId, String attemptId) {
    Bson query = Filters.and(
        Filters.eq("_id", requestId),
        Filters.eq("status", "PENDING"),
        Filters.eq("assigned_resource_id", null));

    Bson update = Updates.combine(
        Updates.set("status", "PROCESSING"),
        Updates.set("match_attempt_id", attemptId),
        Updates.set("match_attempt_started_at", Instant.now().toString()),
        Updates.set("updated_at", Instant.now().toString()));

    return map(collection(requestId, "requests").findOneAndUpdate(
        query,
        update,
        new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)));
  }

  public Map<String, Object> reserveResource(
      String resourceId,
      String requestId,
      String attemptId,
      int quantity) {
    if (quantity < 1) {
      throw new IllegalArgumentException("Reservation quantity must be positive");
    }
    Bson query = Filters.and(
        Filters.eq("_id", resourceId),
        Filters.eq("availability_status", "AVAILABLE"),
        Filters.eq("match_attempt_id", null),
        Filters.gte("available_quantity", quantity));

    Bson update = Updates.combine(
        Updates.set("availability_status", "RESERVED"),
        Updates.set("assigned_request_id", requestId),
        Updates.set("match_attempt_id", attemptId),
        Updates.set("reserved_quantity", quantity),
        Updates.set("updated_at", Instant.now().toString()),
        Updates.inc("available_quantity", -quantity));

    return map(collection(resourceId, "resources").findOneAndUpdate(
        query,
        update,
        new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)));
  }

  public Map<String, Object> finalizeMatch(
      String requestId,
      String attemptId,
      String resourceId) {
    Bson query = Filters.and(
        Filters.eq("_id", requestId),
        Filters.eq("status", "PROCESSING"),
        Filters.eq("match_attempt_id", attemptId));

    Bson update = Updates.combine(
        Updates.set("status", "MATCHED"),
        Updates.set("assigned_resource_id", resourceId),
        Updates.set("allocation_attempt_id", attemptId),
        Updates.set("updated_at", Instant.now().toString()),
        Updates.unset("match_attempt_id"),
        Updates.unset("match_attempt_started_at"));

    return map(collection(requestId, "requests").findOneAndUpdate(
        query,
        update,
        new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)));
  }

  public boolean markPending(String requestId, String attemptId) {
    Bson query = Filters.and(
        Filters.eq("_id", requestId),
        Filters.eq("status", "PROCESSING"),
        Filters.eq("match_attempt_id", attemptId));

    Bson update = Updates.combine(
        Updates.set("status", "PENDING"),
        Updates.set("updated_at", Instant.now().toString()),
        Updates.unset("match_attempt_id"),
        Updates.unset("match_attempt_started_at"));

    return collection(requestId, "requests")
        .updateOne(query, update)
        .getModifiedCount() == 1;
  }

  public boolean releaseReservation(
      String resourceId,
      String requestId,
      String attemptId) {
    MongoCollection<Document> resources = collection(resourceId, "resources");

    Document resource = resources.find(Filters.and(
        Filters.eq("_id", resourceId),
        Filters.eq("assigned_request_id", requestId),
        Filters.eq("match_attempt_id", attemptId))).first();

    if (resource == null) {
      return false;
    }

    int quantity = resource.getInteger("reserved_quantity", 0);
    if (quantity < 1) {
      return false;
    }

    Bson query = Filters.and(
        Filters.eq("_id", resourceId),
        Filters.eq("assigned_request_id", requestId),
        Filters.eq("match_attempt_id", attemptId),
        Filters.eq("reserved_quantity", quantity));

    Bson update = Updates.combine(
        Updates.set("availability_status", "AVAILABLE"),
        Updates.set("updated_at", Instant.now().toString()),
        Updates.inc("available_quantity", quantity),
        Updates.unset("assigned_request_id"),
        Updates.unset("match_attempt_id"),
        Updates.unset("reserved_quantity"));

    return resources.updateOne(query, update).getModifiedCount() == 1;
  }

  public void finishReservation(
      String resourceId,
      String requestId,
      String attemptId) {
    Bson query = Filters.and(
        Filters.eq("_id", resourceId),
        Filters.eq("assigned_request_id", requestId),
        Filters.eq("match_attempt_id", attemptId));

    // Compute availability in MongoDB from the remaining quantity while clearing
    // this attempt's lock. The update is atomic and safe to repeat after a crash.
    List<Bson> update = List.of(
        new Document("$set", new Document("availability_status",
            new Document("$cond", List.of(
                new Document("$gt", List.of("$available_quantity", 0)),
                "AVAILABLE", "UNAVAILABLE")))
            .append("updated_at", Instant.now().toString())),
        new Document("$unset", List.of(
            "assigned_request_id", "match_attempt_id", "reserved_quantity")));

    collection(resourceId, "resources").updateOne(query, update);
  }

  public boolean abandonStaleAttempt(
      String requestId,
      String attemptId,
      Instant cutoff) {
    Bson query = Filters.and(
        Filters.eq("_id", requestId),
        Filters.eq("status", "PROCESSING"),
        Filters.eq("match_attempt_id", attemptId),
        Filters.lte("match_attempt_started_at", cutoff.toString()));

    Bson update = Updates.combine(
        Updates.set("status", "PENDING"),
        Updates.set("updated_at", Instant.now().toString()),
        Updates.unset("match_attempt_id"),
        Updates.unset("match_attempt_started_at"));

    return collection(requestId, "requests")
        .updateOne(query, update)
        .getModifiedCount() == 1;
  }

  public void reconcileReservations() {
    for (MongoDatabase database : databases) {
      for (Document resource : database.getCollection("resources")
          .find(Filters.exists("match_attempt_id"))) {
        String requestId = resource.getString("assigned_request_id");
        String attemptId = resource.getString("match_attempt_id");
        String resourceId = resource.getString("resource_id");

        if (requestId == null || attemptId == null || resourceId == null) {
          continue;
        }

        Map<String, Object> request = get(requestId, "requests");

        if (request != null
            && resourceId.equals(request.get("assigned_resource_id"))
            && (request.get("allocation_attempt_id") == null
                || attemptId.equals(request.get("allocation_attempt_id")))) {
          finishReservation(resourceId, requestId, attemptId);
        } else if (request == null
            || !"PROCESSING".equals(request.get("status"))
            || !attemptId.equals(request.get("match_attempt_id"))) {
          releaseReservation(resourceId, requestId, attemptId);
        }
      }
    }
  }

  public Map<String, Object> updateStatus(
      String id,
      String kind,
      String status) {
    Bson query = Filters.eq("_id", id);
    String field = "status";
    if ("resources".equals(kind)) {
      if (!List.of("AVAILABLE", "UNAVAILABLE").contains(status)) {
        throw new IllegalArgumentException("Resources may be set to AVAILABLE or UNAVAILABLE only");
      }
      query = Filters.and(query, Filters.eq("match_attempt_id", null));
      if ("AVAILABLE".equals(status)) {
        query = Filters.and(query, Filters.gt("available_quantity", 0));
      }
      field = "availability_status";
    }

    // Never replace the full document: that could overwrite a concurrent match
    // or quantity deduction with the stale values read by a status update.
    Map<String, Object> updated = map(collection(id, kind).findOneAndUpdate(
        query,
        Updates.combine(Updates.set(field, status),
            Updates.set("updated_at", Instant.now().toString())),
        new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)));
    if (updated == null && "resources".equals(kind) && get(id, kind) != null) {
      throw new Conflict(
          "Resource is being matched or has no stock; refresh before changing availability");
    }
    return updated;
  }

  public Map<String, Object> stats() {
    List<Map<String, Object>> requests = list("requests", Map.of());
    List<Map<String, Object>> resources = list("resources", Map.of());

    return Map.of(
        "requests", requests.size(),
        "resources", resources.size(),
        "requests_by_status", counts(
            requests,
            "status",
            List.of("PENDING", "PROCESSING", "MATCHED", "ASSIGNED", "COMPLETED", "CANCELLED")),
        "resources_by_status", counts(
            resources,
            "availability_status",
            List.of("AVAILABLE", "RESERVED", "ASSIGNED", "UNAVAILABLE")));
  }

  private Map<String, Long> counts(
      List<Map<String, Object>> values,
      String key,
      List<String> statuses) {
    var result = new LinkedHashMap<String, Long>();

    for (String status : statuses) {
      result.put(status, values.stream()
          .filter(value -> status.equals(value.get(key)))
          .count());
    }

    return result;
  }

  public List<Map<String, Object>> distribution() {
    var result = new ArrayList<Map<String, Object>>();

    for (int index = 0; index < 3; index++) {
      long count = databases.get(index).getCollection("requests").countDocuments()
          + databases.get(index).getCollection("resources").countDocuments();

      result.add(Map.of(
          "shard_id", index,
          "record_count", count,
          "healthy", true,
          "replica_set", "rs" + index));
    }

    return result;
  }

  public List<Map<String, Object>> storageStatus() {
    Instant staleBefore = Instant.now().minusSeconds(properties.heartbeatTimeoutSeconds());
    return databases.get(0).getCollection(NODE_COLLECTION).find().map(document -> {
      var node = new LinkedHashMap<String, Object>(document);
      node.remove("_id");
      Object lastHeartbeat = node.get("last_heartbeat");
      boolean healthy = false;
      if (lastHeartbeat instanceof String timestamp) {
        try {
          healthy = Instant.parse(timestamp).isAfter(staleBefore);
        } catch (RuntimeException ignored) {
          // An invalid or missing timestamp is treated as stale.
        }
      }
      node.put("health", healthy ? "HEALTHY" : "UNHEALTHY");
      return (Map<String, Object>) node;
    }).into(new ArrayList<>());
  }

  @Scheduled(fixedDelayString = "${app.heartbeat-timeout-ms:5000}")
  public void publishServiceHeartbeat() {
      try {
          heartbeatNode(nodeId, null, properties.role());
      } catch (RuntimeException error) {
          log.warn("Heartbeat write failed for {}; it will retry", nodeId, error);
      }
  }

  @Scheduled(fixedDelay = 1000)
  public void monitorHeartbeats() {
    try {
      Instant staleBefore = Instant.now().minusSeconds(properties.heartbeatTimeoutSeconds());
      MongoCollection<Document> nodes = databases.get(0).getCollection(NODE_COLLECTION);
      for (Document node : nodes.find()) {
        Object timestamp = node.get("last_heartbeat");
        boolean healthy = false;
        if (timestamp instanceof String value) {
          try {
            healthy = Instant.parse(value).isAfter(staleBefore);
          } catch (RuntimeException ignored) {
            // Invalid timestamps are unhealthy.
          }
        }
        String status = healthy ? "HEALTHY" : "UNHEALTHY";
        if (!status.equals(node.getString("health"))) {
          var update = nodes.updateOne(
              Filters.and(
                  Filters.eq("_id", node.getString("_id")),
                  Filters.eq("last_heartbeat", timestamp)),
              Updates.set("health", status));
          if (update.getModifiedCount() == 1) {
            if (healthy) {
              log.info("Heartbeat recovered for node {}", node.getString("node_id"));
            } else {
              log.warn("Heartbeat timed out for node {}", node.getString("node_id"));
            }
          }
        }
      }
    } catch (RuntimeException error) {
      log.debug("Heartbeat monitor pass failed; it will retry", error);
    }
  }

  public Map<String, Object> registerNode(
      String id,
      int shard,
      String role) {
    return heartbeatNode(id, shard, role);
  }

  public Map<String, Object> heartbeatService(String id, String role) {
    return heartbeatNode(id, null, role);
  }

  private Map<String, Object> heartbeatNode(String id, Integer shard, String role) {
    var node = new LinkedHashMap<String, Object>(Map.of(
        "node_id", id,
        "role", role,
        "last_heartbeat", Instant.now().toString()));
    if (shard != null) {
      node.put("shard_id", shard);
    }
    node.put("health", "HEALTHY");
    databases.get(0).getCollection(NODE_COLLECTION).replaceOne(
        Filters.eq("_id", id),
        document(node, id),
        new ReplaceOptions().upsert(true));
    if (shard != null) {
      node.put("replica_set", "rs" + shard);
    }
    return node;
  }
}
