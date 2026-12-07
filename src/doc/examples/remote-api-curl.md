## Remote Lock API — Shell/curl examples

The Remote Lock REST API lets external applications or non-Jenkins scripts acquire a
lockable resource on a Jenkins controller without a Pipeline step.

Another Jenkins controller does not need any of this: it uses `lock(..., serverId: '…')`, described
under [Remote lockable resources](../../../README.md#remote-lockable-resources) in the README. This
page is for everything that is not a Jenkins controller.

### Prerequisites

| Item | Where to configure |
|---|---|
| **Remote API enabled** | Manage Jenkins → Configure System → Lockable Resources (Server) → *Enable remote API* |
| **Resource exposed** | The resource must carry one of the labels listed in *Expose label(s)* |
| **User with API token** | The user must have **Lockable Resources / RemoteUse** permission |
| **API token** | User → Security → API Token |

All examples below use:

```
JENKINS=http://localhost:8080/jenkins   # root URL of the owning controller
USER=lrm                                # Jenkins user with RemoteUse permission
TOKEN=<api-token>                       # API token (NOT account password)
RESOURCE=r1                             # resource name to lock
```

---

### Basic flow: lock → wait → use → release

```bash
#!/usr/bin/env bash
set -euo pipefail

JENKINS="http://localhost:8080/jenkins"
USER="lrm"
TOKEN="<api-token>"
RESOURCE="r1"
CLIENT_ID="my-script-v1"          # arbitrary identifier shown on server dashboard
POLL_INTERVAL=3                    # seconds between status checks
HEARTBEAT_INTERVAL=10              # seconds between heartbeats while lock is held

# ── 1. Acquire ───────────────────────────────────────────────────────────────
ACQUIRE=$(curl -s -u "${USER}:${TOKEN}" \
  -X POST \
  -H "Content-Type: application/json" \
  -d "{
    \"lockRequest\": { \"resource\": \"${RESOURCE}\" },
    \"clientId\": \"${CLIENT_ID}\",
    \"heartbeatIntervalSeconds\": ${HEARTBEAT_INTERVAL}
  }" \
  "${JENKINS}/lockable-resources/remote/v1/acquire/")

echo "Acquire response: ${ACQUIRE}"
LOCK_ID=$(echo "${ACQUIRE}" | grep -o '"lockId":"[^"]*"' | cut -d'"' -f4)

if [ -z "${LOCK_ID}" ]; then
  echo "ERROR: no lockId in response" >&2
  exit 1
fi
echo "Enqueued with lockId=${LOCK_ID}"

# ── 2. Poll until ACQUIRED ───────────────────────────────────────────────────
while true; do
  STATUS=$(curl -s -u "${USER}:${TOKEN}" \
    "${JENKINS}/lockable-resources/remote/v1/acquire/${LOCK_ID}/")

  STATE=$(echo "${STATUS}" | grep -o '"state":"[^"]*"' | cut -d'"' -f4)
  echo "  state=${STATE}"

  case "${STATE}" in
    ACQUIRED) echo "Lock acquired!"; break ;;
    QUEUED)   sleep "${POLL_INTERVAL}" ;;
    SKIPPED)  echo "Resource busy, skipIfLocked=true → skipping"; exit 0 ;;
    FAILED)
      echo "ERROR: acquire failed with state=${STATE}" >&2
      echo "Response: ${STATUS}" >&2
      exit 1 ;;
  esac
done

# ── 3. Send heartbeats in background ────────────────────────────────────────
heartbeat() {
  while true; do
    sleep "${HEARTBEAT_INTERVAL}"
    curl -s -o /dev/null -u "${USER}:${TOKEN}" \
      -X POST \
      "${JENKINS}/lockable-resources/remote/v1/lease/${LOCK_ID}/heartbeat" \
      || echo "WARN: heartbeat failed (will retry)" >&2
  done
}
heartbeat &
HEARTBEAT_PID=$!

# ── 4. Do your work here ─────────────────────────────────────────────────────
echo ">>> Resource ${RESOURCE} is locked — running critical section"
sleep 30   # replace with actual work

# ── 5. Release ───────────────────────────────────────────────────────────────
kill "${HEARTBEAT_PID}" 2>/dev/null || true

curl -s -o /dev/null -u "${USER}:${TOKEN}" \
  -X POST \
  "${JENKINS}/lockable-resources/remote/v1/lease/${LOCK_ID}/release"

echo "Lock released."
```

---

### Lock by label (any matching resource)

```bash
curl -s -u "${USER}:${TOKEN}" \
  -X POST \
  -H "Content-Type: application/json" \
  -d '{
    "lockRequest": { "label": "gpu", "quantity": 1 },
    "clientId": "my-script"
  }' \
  "${JENKINS}/lockable-resources/remote/v1/acquire/"
```

`quantity: 0` (or omit) means _all_ matching resources; `quantity: N` picks N.

---

### Skip if already locked (non-blocking)

```bash
curl -s -u "${USER}:${TOKEN}" \
  -X POST \
  -H "Content-Type: application/json" \
  -d '{
    "lockRequest": { "resource": "r1", "skipIfLocked": true }
  }' \
  "${JENKINS}/lockable-resources/remote/v1/acquire/"
```

Response state will be `SKIPPED` instead of `QUEUED` if the resource is busy.

---

### Lock with a timeout (fail instead of waiting forever)

```bash
curl -s -u "${USER}:${TOKEN}" \
  -X POST \
  -H "Content-Type: application/json" \
  -d '{
    "lockRequest": {
      "resource": "r1",
      "timeoutForAllocateResource": 5,
      "timeoutUnit": "MINUTES"
    },
    "clientId": "my-script"
  }' \
  "${JENKINS}/lockable-resources/remote/v1/acquire/"
```

If not acquired within 5 minutes the state becomes `FAILED` with `errorCode: LOCK_WAIT_TIMEOUT`.

---

### Queue ordering: `priority` and `inversePrecedence`

Remote waiters share one queue with local ones on the server, and both fields mean what they mean
for a local `lock()`:

- `priority` — larger number wins queue position.
- `inversePrecedence` — the request jumps to the front of the queue, so the newest waiter is served
  first. It applies only when `priority` is left at its default; giving both falls back to the
  ordinary priority insert, exactly as a local lock does.

Priority example:

```bash
curl -s -u "${USER}:${TOKEN}" \
  -X POST \
  -H "Content-Type: application/json" \
  -d '{
    "lockRequest": {
      "label": "gpu",
      "quantity": 1,
      "priority": 50
    },
    "clientId": "batch-high-priority"
  }' \
  "${JENKINS}/lockable-resources/remote/v1/acquire/"
```

Inverse precedence example (newest waiter first):

```bash
curl -s -u "${USER}:${TOKEN}" \
  -X POST \
  -H "Content-Type: application/json" \
  -d '{
    "lockRequest": {
      "label": "gpu",
      "quantity": 1,
      "inversePrecedence": true
    },
    "clientId": "batch-lifo"
  }' \
  "${JENKINS}/lockable-resources/remote/v1/acquire/"
```

---

### Take a broken resource out of circulation

A job that finds the resource it holds broken can disable it before it releases it, so that the next
waiter does not get a resource nobody has looked at. The resource stays disabled after the release, until
it is enabled again (the *Enable* button on the server's lockable resources page, or an update with
`"disabledCause": null` from a later holder). The user needs the **Lockable Resources / Disable** permission
for it, besides *RemoteUse*.

```bash
# while holding LOCK_ID, and before releasing it
curl -s -u "${USER}:${TOKEN}" \
  -X POST \
  -H "Content-Type: application/json" \
  -d '{"resource": "r1", "disabledCause": "flashing failed in job 42"}' \
  "${JENKINS}/lockable-resources/remote/v1/lease/${LOCK_ID}/update"
```

The server stores the cause as `[remote: my-script] flashing failed in job 42`, with the `clientId` of the
acquire request, so that its page shows which client disabled the resource. A waiter that was already in
the queue when the resource was disabled does not get it either: nothing is handed out between the
disable and the release.

---

### API reference

#### `POST /lockable-resources/remote/v1/acquire/`

Request body (JSON):

| Field | Type | Required | Description |
|---|---|---|---|
| `lockRequest.resource` | string | one of resource/label/extra | exact resource name |
| `lockRequest.label` | string | one of resource/label/extra | Jenkins label expression |
| `lockRequest.quantity` | int | no | number of label matches to acquire (0 = all) |
| `lockRequest.skipIfLocked` | bool | no | return SKIPPED instead of queuing |
| `lockRequest.timeoutForAllocateResource` | long | no | max wait time (default: unlimited) |
| `lockRequest.timeoutUnit` | string | no | `MINUTES` (default), `SECONDS`, `HOURS` |
| `lockRequest.priority` | int | no | higher number = higher queue priority |
| `lockRequest.inversePrecedence` | bool | no | serve the newest waiter first; ignored when `priority` is also set |
| `lockRequest.resourceSelectStrategy` | string | no | `SEQUENTIAL` (default) or `RANDOM` |
| `lockRequest.variable` | string | no | env var name prefix for the acquired resource names |
| `lockRequest.reason` | string | no | human-readable lock reason |
| `lockRequest.extra` | array | no | additional resources to lock atomically |
| `clientId` | string | no | identifier shown in server dashboard |
| `heartbeatIntervalSeconds` | int | no | must be > 0 when provided. Validated, then **ignored** — the server applies its own stale threshold (see heartbeat below) |

`resource` and `label` are mutually exclusive, and so are `priority` and `inversePrecedence`; the
canonical `lock()` refuses either combination and so does this endpoint. Whether a request with no
target at all is legal follows the server's *Allow empty or null values* setting.

Values that cannot be interpreted are rejected rather than quietly defaulted: a non-numeric
`quantity` or an unknown `timeoutUnit` returns 400 `INVALID_FIELD_VALUE`. Numeric strings (`"2"`)
are still accepted, and JSON `null` counts as absent.

Response `202 Accepted`:
```json
{ "lockId": "lr-abc123", "state": "QUEUED" }
```

Error responses:

| HTTP | errorCode | Meaning |
|---|---|---|
| 400 | `INVALID_JSON` | Body is not valid JSON |
| 400 | `MISSING_LOCK_REQUEST` | No `lockRequest` object in the body |
| 400 | `INVALID_REQUEST` | The request is not a legal `lock()`: no target, `resource` with `label`, `priority` with `inversePrecedence` |
| 400 | `INVALID_FIELD_VALUE` | A field's value cannot be interpreted (non-numeric `quantity`, unknown `timeoutUnit`, …) |
| 400 | `INVALID_EXTRA` | An `extra[i]` entry names neither `resource` nor `label` |
| 400 | `INVALID_HEARTBEAT_INTERVAL` | `heartbeatIntervalSeconds` is not a positive integer |
| 400 | `ACQUIRE_FAILED` | The request was rejected for some other reason |
| 403 | `REMOTE_API_DISABLED` | Remote API not enabled on server |
| 403 | *(no body)* | Authentication failure or missing RemoteUse permission |
| 404 | `UNKNOWN_RESOURCE` | Resource does not exist or is not exposed by exposeLabel |
| 404 | `UNKNOWN_LABEL` | Label does not match any exposed resource |
| 413 | `PAYLOAD_TOO_LARGE` | Request body is over 1 MiB |
| 503 | `ACQUIRES_PAUSED` | The server is not accepting new acquires (maintenance). Retry later — locks already held are unaffected |

`UNKNOWN_RESOURCE` and `UNKNOWN_LABEL` are both returned as a plain 404 whether the target is
absent or merely not exposed, so the API does not reveal what exists on the server.

---

#### `GET /lockable-resources/remote/v1/acquire/{lockId}/`

Response `200 OK`:
```json
{
  "lockId": "lr-abc123",
  "state": "ACQUIRED",
  "lockEnvVars": { "RESOURCE": "r1", "RESOURCE0": "r1" }
}
```

States:

| State | Meaning |
|---|---|
| `QUEUED` | Waiting for resource to become free |
| `ACQUIRED` | Lock held — safe to do work and send heartbeats |
| `SKIPPED` | `skipIfLocked` was true and resource was busy |
| `FAILED` | Acquire rejected or timed out (see `errorCode`) |
| `STALE` | Held, but the heartbeats stopped — see heartbeat below |

A lock that reaches `SKIPPED` or `FAILED` stays readable for 120 seconds and is then forgotten;
polling afterwards returns 404 `LOCK_NOT_FOUND`.

---

#### `POST /lockable-resources/remote/v1/lease/{lockId}/heartbeat`

Send this while holding the lock. Every 10 seconds matches what the Jenkins client does, and is well
inside the threshold below.

If nothing arrives for 60 seconds the server marks the lock `STALE`. It does **not** release it: a
client that has gone quiet may still be using the resource, so handing it to the next waiter on that
guess is exactly what a lock is for preventing. A stale lease is released by an administrator, from
the lockable resources page.

The threshold is the server's, not the client's — `heartbeatIntervalSeconds` in the acquire request
is validated and then ignored in this version.

Response: `204 No Content` on success, `410 Gone` if the lock is no longer active
(`LOCK_STALE` once it has gone stale, `LOCK_NOT_FOUND` if it is already released or unknown).

---

#### `POST /lockable-resources/remote/v1/lease/{lockId}/release`

Releases the lock. Idempotent — safe to call even if already released.

Response: `204 No Content`.

---

#### `POST /lockable-resources/remote/v1/lease/{lockId}/update`

`updateLock` for a resource that the lock holds. The body takes the options of the `updateLock` pipeline step,
with the same names and the same meaning, and the server carries them out with the same code as the step; see
[Take a broken resource out of circulation](#take-a-broken-resource-out-of-circulation) for the common use.

| Field | Type | Required | Description |
|---|---|---|---|
| `resource` | string | yes | name of a resource that this lock holds |
| `disabledCause` | string or `null` | no | disables the resource with this cause, stored as `[remote: <clientId>] <cause>`; `null` or a blank text enables it |
| `setNote` | string | no | replaces the note |
| `setLabels` | string | no | replaces the labels (space separated); not together with `addLabels`/`removeLabels` |
| `addLabels` | string | no | adds labels |
| `removeLabels` | string | no | removes labels |
| `createResource` | boolean | no | as for the step; changes nothing here, since a resource the lock holds exists |
| `deleteResource` | boolean | no | as for the step; refused while the resource is locked, which it is |

A field that is absent is not given. Only `disabledCause` tells `null` from absent: `null` enables the
resource, absent leaves it as it is - the same as `disabledCause: null` and no `disabledCause` for the step.
A value of the wrong type is refused rather than read as something else.

What a request can not do is name a resource that the lock does not hold, so it never creates a resource on
the server. The lock keeps the resource until it is released, in `ACQUIRED` as well as in `STALE`, like release.

Besides *RemoteUse*, the user needs the permission that the same change needs on the server's *Lockable
Resources* page: *Disable* for `disabledCause`, *Configure* for `setLabels`, `addLabels`, `removeLabels`,
`createResource` and `deleteResource`, *Reserve* for `setNote`. It is checked before the lock is looked at.

Response: `204 No Content` on success.

| HTTP | errorCode | Meaning |
|---|---|---|
| 400 | `INVALID_JSON` | Body is not valid JSON |
| 400 | `UNSUPPORTED_FIELD` | The body has a field that `updateLock` does not have; the message names it. It is refused, not ignored |
| 400 | `MISSING_RESOURCE` | `resource` is missing or blank |
| 400 | `INVALID_FIELD_VALUE` | A field has a value of the wrong type (a boolean that is not `true`/`false`, a text that is not a string) |
| 400 | `INVALID_REQUEST` | The options do not go together, by the rules of the step (`setLabels` with `addLabels`, `deleteResource` with other options, ...) |
| 403 | `REMOTE_API_DISABLED` | Remote API not enabled on server |
| 403 | `MISSING_PERMISSION` | The user lacks the permission for one of the options; the message names it, e.g. `Lockable Resources/Disable (disabledCause)`. Nothing is changed |
| 404 | `RESOURCE_NOT_HELD` | The lock is active, but it does not hold `resource` |
| 409 | `UPDATE_REJECTED` | The step would fail the same way, e.g. `deleteResource` on the resource, which is locked |
| 410 | `LOCK_NOT_FOUND` | The lock is unknown, still queued or already released |
| 413 | `PAYLOAD_TOO_LARGE` | Request body is over 1 MiB |

A server of an older plugin version does not have this endpoint and answers it with a bare 404, without
an `errorCode`.

---

#### `GET /lockable-resources/remote/v1/resources/`

Lists what this server exposes, so a client can discover names and labels instead of having them
configured by hand on both sides.

```bash
curl -s -u "${USER}:${TOKEN}" \
  "${JENKINS}/lockable-resources/remote/v1/resources/"
```

Response `200 OK`:
```json
{
  "acceptNewAcquires": true,
  "resources": [
    { "name": "r1", "labels": ["gpu", "remote-enabled"], "description": "", "state": "FREE",
      "disabled": false },
    { "name": "r2", "labels": ["gpu", "remote-enabled"], "description": "", "state": "LOCKED",
      "heldByKind": "REMOTE_CLIENT", "heldByClientId": "my-script", "since": 1723526400000,
      "disabled": false },
    { "name": "r3", "labels": ["gpu", "remote-enabled"], "description": "", "state": "FREE",
      "disabled": true }
  ]
}
```

Only resources carrying one of the server's *expose label(s)* appear. `state` is `FREE`, `QUEUED`,
`LOCKED` or `RESERVED`; when it is held, `heldByKind` says by what — `LOCAL_BUILD`, `REMOTE_CLIENT`
or `ADMIN` — and `since` is an epoch-milliseconds timestamp. `disabled` is `true` when an
administrator disabled the resource: it is not given to new lock requests until it is enabled
again, even when its `state` is `FREE` (a holder keeps a resource that gets disabled). The build
name, its reason, the resource note and the disabled cause are deliberately not included: which
resources exist, whether they are busy and whether they can be taken at all is what a borrower
needs, and nothing more is disclosed.

`acceptNewAcquires` mirrors the maintenance switch, so a client can tell a paused server from an
unreachable one before it tries to acquire.

---

### Credentials note

Use **username + API token** (not the account password).
Sending the plain account password triggers Jenkins CSRF crumb checks, which
returns HTTP 403 even with correct credentials.

Create an API token at:
`${JENKINS}/user/${USER}/security/` → **Add new Token**
