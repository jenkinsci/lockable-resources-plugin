# Read resource status and statistics from the JSON API

`GET <JENKINS_URL>/lockable-resources/api/json` returns every resource with its state, its holder
and lock statistics. It is read-only and needs the **Lockable Resources / View** permission (granted
with Overall/Read by default).

The response is described by the JSON Schema
[`src/doc/api/lockable-resources-api.schema.json`](../api/lockable-resources-api.schema.json). The
plugin's tests validate real responses against it.

One resource in the response looks like this (other fields left out):

```json
{
  "name": "printer-1",
  "description": "Color printer, floor 2",
  "note": "Toner replaced on Monday",
  "labelsAsList": ["printer"],
  "properties": [{ "name": "IP", "value": "10.0.0.7" }],
  "state": "LOCKED",
  "lockedBy": {
    "remote": false,
    "build": "my-job #12",
    "url": "job/my-job/12/",
    "clientId": null,
    "since": 1764325200000
  },
  "reservedBy": null,
  "reservedTimestamp": 1764325200000,
  "stats": {
    "lockCount": 7,
    "unlockCount": 6,
    "totalLockMillis": 412000,
    "averageLockMillis": 68666,
    "queuedLockCount": 2,
    "totalQueueWaitMillis": 2400,
    "averageQueueWaitMillis": 1200,
    "countingSince": 1764316800000
  }
}
```

- `state` is `FREE`, `RESERVED`, `LOCKED`, `QUEUED` (reserved for a queued freestyle build) or
  `DISABLED`, checked in that order, as on the resources page.
- `lockedBy` is `null` unless the resource is locked. A resource held through the
  [remote lock API](remote-api-curl.md) has `"remote": true`, the `clientId` the remote client sent,
  and `build` and `url` set to `null`.
- `stats` are counted since `countingSince`: the first start of a plugin version that saves them.
  They are saved with the resources, so a restart keeps them (unless Jenkins runs with
  `-Dorg.jenkins.plugins.lockableresources.DISABLE_SAVE_STATISTICS=true`), and they are dropped when
  a resource is deleted (ephemeral resources are deleted when they are released).
- Across a restart, a build that still holds a resource keeps its hold, and the hold time counts from
  the restart, so the time Jenkins was down is not counted. Any other open hold, such as a remote
  lock (those do not survive a restart), counts as ended with no time added, so `lockCount` minus
  `unlockCount` is the number of counted holds open now. A lock step that waits across a restart has
  its wait counted from when it was queued.
- `averageQueueWaitMillis` covers only acquisitions that had to wait in the lockable resources
  queue (lock steps and remote lock requests); freestyle builds wait in the Jenkins build queue and
  are not counted.
- Times are epoch milliseconds.

The examples use an API token (User → Security → API Token):

```sh
JENKINS_URL=https://jenkins.example.com
USER=me
TOKEN=<api-token>
```

## Shell (curl + jq)

Is `printer-1` free?

```sh
curl -sf -u "$USER:$TOKEN" "$JENKINS_URL/lockable-resources/api/json" \
  | jq -r '.resources[] | select(.name == "printer-1") | .state'
```

Who holds each locked resource, and since when:

```sh
curl -sf -u "$USER:$TOKEN" "$JENKINS_URL/lockable-resources/api/json" \
  | jq -r '.resources[] | select(.lockedBy != null)
      | [.name,
         (if .lockedBy.remote then "remote:" + (.lockedBy.clientId // "?") else .lockedBy.build end),
         (if .lockedBy.since then (.lockedBy.since / 1000 | todate) else "?" end)]
      | @tsv'
```

Average hold time and queue wait per resource, in seconds:

```sh
curl -sf -u "$USER:$TOKEN" "$JENKINS_URL/lockable-resources/api/json" \
  | jq -r '.resources[] | [.name, .stats.lockCount, .stats.averageLockMillis / 1000,
      .stats.averageQueueWaitMillis / 1000] | @tsv'
```

Use `tree` to fetch only what you need, which keeps the response small on large instances:

```sh
curl -sf -u "$USER:$TOKEN" \
  "$JENKINS_URL/lockable-resources/api/json?tree=resources[name,state,lockedBy[*],stats[*]]"
```

## Python (standard library only)

```python
import base64
import json
import os
import urllib.request

url = os.environ["JENKINS_URL"].rstrip("/") + "/lockable-resources/api/json"
auth = base64.b64encode(f"{os.environ['USER']}:{os.environ['TOKEN']}".encode()).decode()
request = urllib.request.Request(url, headers={"Authorization": "Basic " + auth})
with urllib.request.urlopen(request) as response:
    resources = json.load(response)["resources"]

for r in resources:
    holder = r["lockedBy"]
    if holder is None:
        who = "-"
    elif holder["remote"]:
        who = "remote client " + (holder["clientId"] or "?")
    else:
        who = holder["build"]
    stats = r["stats"]
    print(
        f"{r['name']:20} {r['state']:9} {who:30} "
        f"locks={stats['lockCount']} avg_hold={stats['averageLockMillis'] / 1000:.1f}s "
        f"avg_wait={stats['averageQueueWaitMillis'] / 1000:.1f}s"
    )
```

To check a response against the schema in your own tests, use any JSON Schema (draft-07) validator,
for example `jsonschema` in Python:

```python
import json
import jsonschema  # pip install jsonschema

with open("src/doc/api/lockable-resources-api.schema.json") as f:
    jsonschema.validate(instance=response_json, schema=json.load(f))
```
