# Check a resource before use

A resource can be free in Jenkins and still be unusable: the device does not answer, the
license server is down, the board hangs. The `lock` step cannot know that. This example shows
how a build checks the resource it got, takes it out of service when the check fails, and
continues with the next one.

It needs no special option, only three existing steps:

- `findLockableResources` to list the resources and see which ones are disabled,
- `lock(candidates: ...)` to lock one resource from that list,
- `updateLock(disabledCause: ...)` to disable a resource that failed the check.

## Pipeline

With three resources `device1`, `device2` and `device3`, all with the label `device`:

```groovy
// Replace this with your own check. It returns true when the device can be used.
def isHealthy(String device) {
    def healthy = false
    node {
        healthy = sh(script: "ping -c 1 ${device}", returnStatus: true) == 0
    }
    return healthy
}

def tried = []
def done = false
while (!done) {
    // Ask again in every round: other builds may have disabled or enabled resources meanwhile.
    def names = findLockableResources(label: 'device')
        .findAll { r -> !r.disabled && !tried.contains(r.name) }
        .collect { r -> r.name }
    if (names.isEmpty()) {
        error("No usable resource with label 'device' is left. Failed the health check in this build: ${tried}")
    }

    lock(candidates: names, quantity: 1, variable: 'DEVICE') {
        def device = env.DEVICE
        tried.add(device)
        if (isHealthy(device)) {
            echo "Using ${device}"
            // Do the real work here, inside the same lock block.
            done = true
        } else {
            updateLock(resource: device, disabledCause: "Health check failed in ${env.BUILD_URL}")
        }
    }
}
```

This is a scripted Pipeline. In a declarative Pipeline put it in a `script { }` block.

## What happens

- Each round locks one free resource from the list, in list order. The check runs while the
  build holds the lock, so no other build can take the resource between the check and the work.
- When the check passes, the work runs in that same `lock` block and the loop ends.
- When the check fails, the resource is disabled with a cause that points to the build. The
  build keeps the lock until the block ends, and after that no build gets the resource. The next
  round locks another one.
- A resource that was already disabled before the build is never locked and never checked.
- `tried` makes sure that a resource is checked at most once per build, also when somebody
  enables it again while the build is still running. The loop therefore always ends.
- When no resource is left, the build fails with a message that lists the resources that
  failed the check in this build. It does not wait in the queue.
- When all remaining resources are in use by other builds, `lock` waits as usual. It also
  waits when the remaining resources get disabled after the list was built; put a `timeout`
  around the `lock` step if the build shall not wait for that.

## The resource stays disabled

A disabled resource is not enabled again by itself. Until somebody enables it, no build gets
it: a `lock` by label takes another matching resource or waits, a `lock` by name waits. The log
of a waiting build shows the cause:

```text
The resource [device1] is disabled: Health check failed in https://jenkins.example.com/job/test/12/
```

After the device is repaired, enable it again with the **Enable** button on the
*Lockable Resources* page, or from a Pipeline:

```groovy
updateLock(resource: 'device1', disabledCause: null)
```

See *Update resource properties* in the [README](../../../README.md#update-resource-properties)
for the `updateLock` step, [Lock from a list of candidates](lock-from-a-list-of-candidates.md)
for `findLockableResources` and `candidates`, and
[Book a resource for a time slot](book-a-resource-for-a-time-slot.md) for disabling and enabling
a resource on a schedule.
