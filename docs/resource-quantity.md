# Quantity-based resource matching

A resource represents stock that can serve multiple requests. Matching a request
for 2 units against 100 units leaves 98 units available. When remaining quantity
reaches zero, the resource becomes `UNAVAILABLE`; its record is retained.
Requests still require their full quantity from a single suitable resource. This
change does not introduce partial fulfillment across several resources.

## Reservation and recovery

The matching process atomically checks availability and sufficient stock, deducts
the requested quantity, and marks the resource `RESERVED`. Only one allocation
attempt holds a resource at a time. After the request is finalized, the resource
becomes `AVAILABLE` if stock remains, otherwise `UNAVAILABLE`. Its temporary
reservation fields are cleared. The request retains its assigned resource ID and
allocation attempt ID, so several requests can reference the same stock source.

Rollback returns the reserved quantity only if that exact reservation still
exists. A repeated rollback cannot return it twice. Recovery recognizes committed
allocations even after request status progresses beyond `MATCHED`.

The worker's existing scheduled recovery pass also retries pending requests for
resource types with available stock. The default interval is 30 seconds; this
catches requests that arrived while stock was temporarily reserved or whose
availability event was missed. Request/resource creation events still trigger
the existing immediate matching behavior.

Manual resource status changes accept `AVAILABLE` and `UNAVAILABLE` only.
`RESERVED` belongs to matching. A resource with an active reservation cannot be
manually changed, and zero-stock resources cannot be marked available. Such
conflicts return HTTP 409. Status updates change only the status/timestamp rather
than replacing a stale copy of the entire document.

Changing an already matched request's status does not return stock. Cancellation
refunds, replenishment, and fulfillment tracking are separate features.

## UI

The overview refreshes every five seconds. It displays remaining stock, temporary
reservation quantities, depleted stock, and the resource matched to each recent
request. Legacy `ASSIGNED` resource records remain visible when present.

## Existing records and deployment

No database records are automatically migrated or deleted. Previously matched
resources may still be `ASSIGNED` despite having remaining stock. Review each
record before explicitly changing it to `AVAILABLE` through the existing
`PUT /resources/{id}/status` API. Use `UNAVAILABLE` for depleted records. Never
bulk-reset statuses or quantities blindly; unresolved reservations must first
be reconciled.

Deploy the updated backend image to both API and matching-worker, and deploy the
updated frontend. Old workers still implement the old assignment behavior, so
do not evaluate the new behavior until the backend rollout has completed for
both roles. This code change does not deploy images or modify the running cluster.

ELK manifests and parsing configuration are unchanged. Logs remain observations
of application activity; Elasticsearch is not the inventory source of truth.
No end-to-end correlation-ID propagation is added by this feature.
