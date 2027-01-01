# Jenkins Lockable Resources Plugin

[![Jenkins Plugin](https://img.shields.io/jenkins/plugin/v/lockable-resources.svg)](https://plugins.jenkins.io/lockable-resources)
[![GitHub release](https://img.shields.io/github/release/jenkinsci/lockable-resources-plugin.svg?label=release)](https://github.com/jenkinsci/lockable-resources-plugin/releases/latest)
[![Jenkins Plugin Installs](https://img.shields.io/jenkins/plugin/i/lockable-resources.svg?color=blue)](https://plugins.jenkins.io/lockable-resources)
[![Build Status](https://ci.jenkins.io/buildStatus/icon?job=Plugins%2Flockable-resources-plugin%2Fmaster)](https://ci.jenkins.io/job/Plugins/job/lockable-resources-plugin/job/master/)
[![GitHub license](https://img.shields.io/github/license/jenkinsci/lockable-resources-plugin.svg)](https://github.com/jenkinsci/lockable-resources-plugin/blob/master/LICENSE.txt)
[![Maintenance](https://img.shields.io/maintenance/yes/2026.svg)](https://github.com/jenkinsci/lockable-resources-plugin)
[![Crowdin](https://badges.crowdin.net/e/656dcffac5a09ad0fbdedcb430af1904/localized.svg)](https://jenkins.crowdin.com/lockable-resources-plugin)
[![Join the chat at https://gitter.im/jenkinsci/lockable-resources](https://badges.gitter.im/jenkinsci/lockable-resources.svg)](https://gitter.im/jenkinsci/lockable-resources?utm_source=badge&utm_medium=badge&utm_campaign=pr-badge&utm_content=badge)

This plugin allows defining lockable resources (such as printers, phones,
computers, etc.) that can be used by builds. If a build requires a resource
which is already locked, it will wait for the resource to be free.


----
## Support

“Open source” does not mean “includes free support”

You can support the contributor and buy him a coffee.
[![coffee](https://www.buymeacoffee.com/assets/img/custom_images/black_img.png)](https://www.buymeacoffee.com/mpokornyetm)
Every second invested in an open-source project is a second you can't invest in your own family / friends / hobby.
That`s the reason, why supporting the contributors is so important.

Thx very much for supporting us.

----

## Usage

### Adding lockable resources

1. In *Manage Jenkins* > *Lockable Resources* (under the Configuration category)
2. Click *Add Resource* in the top bar

Each lockable resource has the following properties:

- **Name** - A mandatory name (not containing spaces!) for this particular resource, i.e.
  `DK_Printer_ColorA3_2342`
- **Description** - Optional verbose description of this particular resource,
  i.e. `Printers in the Danish Office`
- **Labels** - Optional space-delimited list of Labels (A label can not containing spaces) used to
  identify shared capabilities. i.e. `DK_Printers_Office Country:DK device:printer`,
  `DK_Printer_Production`, `DK_Printer_Engineering`
- **Group** - Optional allocation group. Empty means `common`. Resources in other
  groups are only selected by requests that explicitly choose that group.
  Each resource belongs to exactly one group.
- **Reserved by** - Optional reserved / locked cause. If non-empty,
  the resource will be unavailable for jobs. i.e. `All printers are currently not available due to maintenance.`
  This option is still possible, but we recommend to use the *Manage Jenkins* > *Lockable Resources* page

A resource is always the one thing that is locked (or free or reserved).
It exists once and has an unique name (if we take the hardware example, this may be `office_printer_14`).
Every resource can have multiple labels (the printer could be labeled `dot-matrix-printer`, `in-office-printer`, `a4-printer`, etc.).
Within the selected resource group, labels select matching resources, so if you try to lock an `a4-printer`, one of the resources with the label `a4-printer` will be locked when it is available.
If all resources with the label `a4-printer` are in use, your job waits until one is available.
This is similar to nodes and node labels.

### Global resource groups

Groups isolate resource selection independently of capability labels. Configure
groups in Jenkins global configuration and assign each resource a **Group**.
Existing resources and requests without a group use `common`.
The single-group membership is intentional: groups define separate allocation
boundaries, while labels describe shared capabilities. A group can contain many
resources, and each resource can have multiple labels.

Create the `plc` group and assign resources with the `S7` label to it before using
this example:

```groovy
lock(group: 'plc', label: 'S7', quantity: 1) {
    // Only matching devices in plc are eligible; no fallback to other groups.
}
```

The management page offers **All**, **common**, and custom group filters.
Groups prevent accidental selection, not unauthorized access; folder scoping is
not implemented. See [resource groups](src/doc/examples/resource-groups.md) for
configuration, selection rules, migration, and examples.

### Keep resources that a build creates

By default, a resource that a build creates because it asks for a name that does
not exist is ephemeral: it is removed when no build uses it anymore. You can keep
such a resource instead: it is then created as a regular resource and stays
after the build releases it. Choose this per `lock` step, per freestyle job, or
for all of them.

In a Pipeline, set `keepResource: true` on the `lock` step. It applies to the
resources that this step creates: `resource`, `extra` resources, and
`candidates` without a `quantity`.

```groovy
lock(resource: 'staging-db', keepResource: true) {
  echo 'staging-db stays after this block'
}
```

In a freestyle job, check **Keep resources this job creates after they are
released** under **This build requires lockable resources**.

To keep the resources of every `lock` step and every freestyle job, enable
**Keep resources created by a build after they are released** under
**Manage Jenkins > System > Lockable Resources Manager**. A resource is kept when
the step or the job asks for it, or when this option is enabled.
Configuration as Code uses:

```yaml
unclassified:
  lockableResourcesManager:
    keepEphemeralResources: true
```

Resources that already exist are not changed, and nothing is created when
ephemeral resources are not allowed. Things to know before you keep resources:

- The resource is created when the build asks for it, so it stays even if the
  build is aborted while it waits.
- A name that changes with every build, like `lock("deploy-${BUILD_NUMBER}")`,
  leaves one resource per build behind.
- A kept resource is a declared resource. When Configuration as Code sets
  `declaredResources`, it replaces the whole list, so a kept resource that is not
  in the YAML file is removed. Add the resources you want to keep to the file.

### Using a resource in a freestyle job

When configuring the job, select **This build requires lockable resources**.
Please see the help item for each field for details.

As with the `lock` step in a Pipeline, a resource name that isn't defined yet
is created as an ephemeral resource when the build needs it, and removed again
when no build uses it anymore. The job configuration page shows a warning for
such a name.
To keep such resources, see
[Keep resources that a build creates](#keep-resources-that-a-build-creates).

For a complete example using a build parameter to select a resource by name or
label, see [Use build parameters in a Freestyle resource-selection script](src/doc/examples/groovy-script-build-parameters.md).

### Using a resource in a pipeline job

When the `lock` step is used in a Pipeline, if the resource to be locked isn't
already defined in the Jenkins global configuration, an ephemeral resource is
used: These resources only exist as long as any running build is referencing
them.
To keep them, see [Keep resources that a build creates](#keep-resources-that-a-build-creates).

Examples:

#### Acquire lock

Example for scripted pipeline:

```groovy
echo 'Starting'
lock('my-resource-name') {
  echo 'Do something here that requires unique access to the resource'
  // any other build will wait until the one locking the resource leaves this block
}
echo 'Finish'

```

#### Lock with a reason

You can specify a reason why the resource is being locked. This is displayed
in the lockable resources UI while the resource is locked:

```groovy
lock(resource: 'staging-server', reason: 'Running integration tests') {
    echo 'Deploying to staging'
}
```

The reason helps other users understand why a resource is unavailable.

Example for declarative pipeline:

```groovy
pipeline {
  agent any

  stages {
    stage("Build") {
      steps {
        lock(label: 'printer', quantity: 1, resource : null) {
          echo 'printer locked'
        }
      }
    }
  }
}
```

Setting `quantity` to `null`, `0` or a smaller number, all available resources of that label are locked at once.

#### Fail fast when a label has too few resources

By default, a `lock` step that requests a label `quantity` bigger than the number
of resources with that label waits until enough resources exist. This is useful
when resources appear later, for example cloud nodes. To fail the step right away
instead, enable **Fail immediately when a label has fewer resources than the
requested quantity** under **Manage Jenkins > System > Lockable Resources
Manager**. Configuration as Code uses:

```yaml
unclassified:
  lockableResourcesManager:
    failFastOnInsufficientResources: true
```

#### Wait for a label that no resource has yet

By default, a `lock` step on a label that no resource in the selected group has
fails right away. If your resources are created on demand, for example by another
job, and the pool can be empty for a while, enable
**Wait for a label that no resource has yet, instead of failing** under
**Manage Jenkins > System > Lockable Resources Manager**. The step then waits
until a resource with that label is added. A mistyped label also waits, so use
`timeoutForAllocateResource` to limit the wait. With `skipIfLocked`, the step
skips its body instead. Freestyle jobs, locks on a remote server (`serverId`)
and `lockNode` are not affected. Configuration as Code uses:

```yaml
unclassified:
  lockableResourcesManager:
    waitForMissingLabels: true
```

#### Distinct resources across overlapping selectors

By default, resources selected by one entry may also satisfy another entry in
the same `lock` request. To require separate devices, enable **Require distinct
resources for each lock request entry** under **Manage Jenkins > System >
Lockable Resources Manager**. Configuration as Code uses:

```yaml
unclassified:
  lockableResourcesManager:
    requireDistinctResources: true
```

With this option enabled, the manager uses bipartite matching instead of greedy
selection across a request and its `extra` entries. For example, if `device1`
has labels `device special` and `device2` has label `device`, this request locks
`device2` for the first entry and `device1` for the second, regardless of their
configured resource order:

```groovy
lock(label: 'device', quantity: 1,
     extra: [[label: 'device && special', quantity: 1]],
     variable: 'DEVICES') {
    echo "Distinct devices: ${env.DEVICES}"
}
```

Each named resource and each unit of a label quantity needs a distinct resource.
If no complete assignment is available, the request waits (or skips with
`skipIfLocked`); it never proceeds with a smaller or partially locked set.
An omitted or non-positive quantity requires **all matching resources** in the
caller-visible pool, including those currently unavailable. Combining an "all"
selector with an overlapping selector, or repeating a resource name, can never
be satisfied while distinct matching is enabled.

The setting is disabled by default for compatibility. It applies to local
Pipeline requests and remote requests resolved by this controller, including
queue retries. Delegated requests use the resolving server's setting.
Freestyle allocation and priority between separate requests are unchanged.
Sequential candidate order or shuffled candidates for `random` remain
preferences, not guarantees of a uniformly random complete assignment.

#### Lock from a list of candidates

`candidates` is a list of resource names. Use exactly one of `resource`,
`label` or `candidates` per entry (main entry or `extra` entry).

- Without `quantity`, all listed resources are locked, like a list of named
  resources. A missing one is created as an ephemeral resource if ephemeral
  resources are allowed (kept after the build when the step sets
  [keepResource](#keep-resources-that-a-build-creates) or
  [keepEphemeralResources](#keep-resources-that-a-build-creates) is enabled), and
  is skipped with a line in the build log otherwise.
  If none of the listed resources exist then, the step fails. In a group other
  than `common` every listed resource must exist, as for `resource`.
- With `quantity`, only resources that exist are used. They are tried in list
  order and the first free ones are locked. Missing names are skipped with one
  line in the build log. If fewer resources exist than requested,
  *fail fast on insufficient resources* decides, as for labels: the step fails
  when it is on and waits in the queue when it is off.
- With `group`, only candidates of that group are used.
- `resourceSelectStrategy: 'random'` shuffles the candidates before picking.
- The list is stored with the queued request and checked again every time the
  queue is processed, so a resource deleted while waiting simply drops out.

`findLockableResources(label: ...)` returns the local resources matching a
label (same label syntax as `lock`) as a list of maps with `name`, `labels`,
`group`, `description`, `note`, `properties` (a map of property name to
value) and `disabled` (`true` when the resource is disabled), so the list can
be built in the Pipeline. Disabled resources are returned too. The optional `group`
parameter returns only the resources of that group
(`findLockableResources(label: 'nwcard:1', group: 'plc')`); without it,
matching resources of every group are returned.

```groovy
// Skip test agents, then prefer resources that also carry nwcard:2.
// Note: list.sort { ... } does not work in a sandboxed Pipeline (CPS), findAll does.
def preferred = findLockableResources(label: 'os:Debian && nwcard:1').findAll { r -> !r.description.contains('Test-agent') }
def sorted = preferred.findAll { r -> r.labels.contains('nwcard:2') } + preferred.findAll { r -> !r.labels.contains('nwcard:2') }
lock(candidates: sorted*.name, quantity: 2, variable: 'LOCKED') { echo 'Locked: ' + env.LOCKED }
```

`findLockableResources` is read-only and only sees resources on this
controller. `candidates` is not in the Snippet Generator form, because a text
field cannot hold a list; write it in the Pipeline script directly.

**`candidates` applies to local locks only.** A lock that goes to a
[remote server](#remote-lockable-resources) (`serverId`, or a forced server ID
in delegated mode) with `candidates` fails with an error.

#### Take first position in queue

```groovy
lock(resource: 'staging-server', inversePrecedence: true) {
    node {
        servers.deploy 'staging'
    }
    input message: "Does ${jettyUrl}staging/ look good?"
}
```

> It is not allowed to mixed **inversePrecedence** and **priority**.

start time | job | resource | inversePrecedence
------ |--- |--- |---
00:01 | j1 | resource1 | false
00:02 | j2 | resource1 | false
00:03 | j3 | resource1 | true
00:04 | j4 | resource1 | false
00:05 | j5 | resource1 | true
00:06 | j6 | resource1 | false

Resulting lock order: j1 -> j5 -> j3 -> j2 -> j4 -> j6

#### lock (queue) priority

```groovy
lock(resource: 'staging-server', priority: 10) {
    node {
        servers.deploy 'staging'
    }
    input message: "Does ${jettyUrl}staging/ look good?"
}
```

  start time | job | resource  | priority
  ------     |---  |---        |---
  00:01      | j1  | resource1 | 0
  00:02      | j2  | resource1 | <default == 0>
  00:03      | j3  | resource1 | -1
  00:04      | j4  | resource1 | 10
  00:05      | j5  | resource1 | -2
  00:06      | j6  | resource1 | 100

  Resulting lock order: j1 -> j6 -> j4 -> j2 -> j3 -> j5

#### Resolve a variable configured with the resource name and properties

```groovy
lock(label: 'some_resource', variable: 'LOCKED_RESOURCE') {
  echo env.LOCKED_RESOURCE
  // properties of the first acquired resource are available both without an index ...
  echo env.LOCKED_RESOURCE_PROP_ABC
  // ... and with the numeric index (0 == first acquired resource)
  echo env.LOCKED_RESOURCE0_PROP_ABC
}
```

The properties of the first acquired resource are exposed both with the `0` index
(`LOCKED_RESOURCE0_PROP_ABC`) and without it (`LOCKED_RESOURCE_PROP_ABC`). The un-indexed form is a
convenience alias for the first acquired resource and is always present, even when multiple resources
are locked.

When multiple locks are acquired, each will be assigned to a numbered variable:

```groovy
lock(label: 'some_resource', variable: 'LOCKED_RESOURCE', quantity: 2) {
  // comma separated names of all acquired locks
  echo env.LOCKED_RESOURCE

  // first lock
  echo env.LOCKED_RESOURCE0
  echo env.LOCKED_RESOURCE0_PROP_ABC
  // the un-indexed alias always refers to the first lock's properties
  echo env.LOCKED_RESOURCE_PROP_ABC

  // second lock
  echo env.LOCKED_RESOURCE1
  echo env.LOCKED_RESOURCE1_PROP_ABC
}
```

> *Note:* The combined variable joins the names with commas, so splitting it is only safe while no
resource name contains a comma. Resource names may contain one. Prefer the numbered variables
(`LOCKED_RESOURCE0`, `LOCKED_RESOURCE1`, …) whenever a lock can resolve to more than one resource.

#### Use a matrix axis in the resource name or label

In a Declarative `matrix`, set `expandVariables: true` and write the name or label in single quotes, so
that `lock` itself replaces `${PLATFORM}` with the axis value of the cell:

```groovy
matrix {
  axes {
    axis {
      name 'PLATFORM'
      values 'Windows', 'Linux'
    }
  }
  options {
    lock(label: 'LOCK_${PLATFORM}', quantity: 1, expandVariables: true)   // single quotes
  }
  stages {
    stage('test') {
      steps {
        echo "Testing on ${PLATFORM}"
      }
    }
  }
}
```

With double quotes (`"LOCK_${PLATFORM}"` or `"LOCK_${env.PLATFORM}"`) Declarative builds the string
before the axis values are set, so the build fails with `No such property: PLATFORM` or locks `LOCK_null`.

With `expandVariables: true`, the `lock` step replaces `${NAME}` and `${env.NAME}` with the value of the
environment variable `NAME` in `resource`, `label` and `candidates`, also inside `extra`. It works the same
in Scripted Pipeline. Freestyle jobs already expand variables in their resource names and labels.

- A variable that is not set is left as it is.
- A value used in a label must not contain whitespace, quotes or label operators (`& | ! ( ) < >` or a
  trailing `-`), so it cannot change the label expression. The step fails otherwise.
- Without `expandVariables` (the default) names and labels are used as written.

More in [Lock a resource per matrix cell](src/doc/examples/lock-per-matrix-cell.md).

#### Skip executing the block if there is a queue

```groovy
lock(resource: 'some_resource', skipIfLocked: true) {
  echo 'Do something now or never!'
}
```

#### Share a lock with downstream builds and nested blocks

By default a `lock` block waits while any other block holds the resource, even one of the same
build. With `shareId`, a block **joins** a hold of the same resources instead of waiting for it, when
the hold was taken under the same `shareId` by this build or by one of its upstream builds:

```groovy
// upstream job
lock(resource: 'test-env', shareId: 'release-42') {
    build job: 'integration-tests'   // would wait forever for 'test-env' without shareId
}

// integration-tests job
lock(resource: 'test-env', shareId: 'release-42') {
    echo 'Runs while the upstream build still holds test-env'
}
```

The same works inside one build. Parallel branches with the same `shareId` run together, and a
nested block joins an outer `lock` of the same build, also one without `shareId`:

```groovy
lock(resource: 'test-env') {              // outer lock, no shareId
    lock(resource: 'test-env', shareId: 'suite') {   // joins the outer lock instead of a deadlock
        parallel(
            a: { lock(resource: 'test-env', shareId: 'suite') { echo 'a' } },
            b: { lock(resource: 'test-env', shareId: 'suite') { echo 'b' } }   // runs together with a
        )
    }
}
```

Rules:

- A downstream build joins only when it was started by a holder, i.e. it has an upstream cause
  pointing to a build that holds the resource (the `build` step sets it; the chain may be several
  builds long). A build started by hand, by a timer, by an SCM change, or replayed or rebuilt is not
  downstream and waits as usual. Unrelated builds never join each other, even with the same
  `shareId`; a different `shareId` waits too.
- A resource is released only when the last block holding it ends. If the first holder ends earlier,
  the oldest remaining holder build becomes the one shown as holder.
- `shareId` works with named resources only: it cannot be combined with `label`, `quantity`, or
  `extra` entries that use them.
- `shareId` works with local resources only: it cannot be combined with `serverId`, nor be used when
  the controller forwards its locks to a remote server (`forcedServerId`).
- **Unlock** or **Reset** on the resources page ends the hold for every holder.

The resources page shows the first holder build and, below it, *shared as `<shareId>` with N more*,
which expands to the other holder builds. The build's *Lockable resources* page logs `joined` and
`left` for the blocks that joined a hold, and the share id of each block.

More in [Share a lock with downstream builds](src/doc/examples/share-lock-with-downstream-builds.md).

#### Keep the resource locked for a while after the block (release delay)

Some resources need a cooldown before the next build may use them, for example a license
server that only gives a license back a few minutes after it was used.

```groovy
lock(resource: 'licenseServer1', onReleaseDelay: 300, onCancelDelay: 0) {
  echo 'Use the license'
}
echo 'Continues right away, licenseServer1 stays locked for 5 more minutes'
```

- `onReleaseDelay`: delay in seconds the resources stay locked after the block ends normally or fails.
- `onCancelDelay`: delay in seconds the resources stay locked after the build is aborted, including by
  `timeout` or a `failFast` parallel branch.

Both are optional and default to `0`, which releases the resources immediately. The pipeline does not
wait for the delay: it continues with the steps after the block, the resources stay locked in the background,
and when the delay is over they are released and the next waiting build gets them. The resources page shows
the resource as locked until that time. The pending release survives a Jenkins restart. Unlocking or
resetting the resource on the resources page ends the delay right away.

With `shareId`, the delay starts only when the last block holding the resource ends, that is when the
resource is actually freed; the delay of that last block is used. A block that ends while other blocks
still hold the resource does not start a delay.

Not supported for remote locks (`serverId`): the step fails with an error before anything is sent to the
remote server.

More in [Keep a resource locked for a while after the lock block](src/doc/examples/release-delay.md).

#### Update resource properties

The `updateLock` step allows pipelines to dynamically manage lockable resources without using the Jenkins UI.

**Create a new resource:**

```groovy
updateLock(resource: 'my-resource', createResource: true, setLabels: 'env-test team-a')
```

**Modify labels on an existing resource:**

```groovy
// Replace all labels
updateLock(resource: 'my-resource', setLabels: 'new-label1 new-label2')

// Add labels (keeps existing)
updateLock(resource: 'my-resource', addLabels: 'additional-label')

// Remove specific labels
updateLock(resource: 'my-resource', removeLabels: 'old-label')

// Add and remove in one step
updateLock(resource: 'my-resource', addLabels: 'new', removeLabels: 'old')
```

**Set a note on a resource:**

```groovy
updateLock(resource: 'my-resource', setNote: 'Updated by build #${BUILD_NUMBER}')
```

**Disable and enable a resource:**

```groovy
// Disable: new lock() requests for this resource (by name or by label) wait as if it were busy.
// A build that currently holds the resource keeps it.
updateLock(resource: 'my-resource', disabledCause: "Something goes wrong in ${env.BUILD_ID}")

// Enable again: builds waiting for the resource can take it.
updateLock(resource: 'my-resource', disabledCause: null)
```

The cause can also be set with Configuration as Code (`disabledCause` on a declared resource).

For a resource that a remote `lock(serverId: ...)` holds, add the `serverId` to update it on the server, see
[Updating a resource you hold on a server](#updating-a-resource-you-hold-on-a-server).

On the *Lockable Resources* page, users with the *Disable* permission (implied by *Configure*) can disable a resource
(a cause is required) and enable it again. A disabled resource is shown as *DISABLED* with its cause, and it can not
be reserved, stolen or reassigned until it is enabled again.

To book a resource for a person at a fixed time, for example for manual testing, disable and enable it with two
scheduled jobs. See [Book a resource for a time slot](src/doc/examples/book-a-resource-for-a-time-slot.md).

**Delete a resource:**

```groovy
updateLock(resource: 'my-resource', deleteResource: true)
```

> **Note:** Resources cannot be deleted while locked, queued, or reserved.

Detailed documentation can be found as part of the
[Pipeline Steps](https://jenkins.io/doc/pipeline/steps/lockable-resources/)
documentation.

### Jenkins label parser allows sophisticated filtering

The plugin uses the Jenkins-internal label parser for filtering lockable resources. A full list of supported operators and syntax examples can be found in the [official documentation](https://www.jenkins.io/doc/pipeline/steps/workflow-durable-task-step/#node-allocate-node).

```groovy
lock(label: 'labelA && labelB', variable : 'someVar') {
    echo 'labelA && labelB acquired by: ' + env.someVar;
}

lock(label: 'labelA || labelB', variable : 'someVar') {
    echo 'labelA || labelB acquired by: ' + env.someVar;
}

lock(label: 'labelA || labelB || labelC', variable : 'someVar', quantity : 100) {
    echo 'labelA || labelB || labelC acquired by: ' + env.someVar;
}
```

#### Multiple resource lock

```groovy
lock(label: 'label1', extra: [[resource: 'resource1']]) {
	echo 'Do something now or never!'
}
echo 'Finish'
```

```groovy
lock(
  variable: 'var',
  extra: [
    [resource: 'resource4'],
    [resource: 'resource2'],
    [label: 'label1', quantity: 2]
  ]
) {
  def lockedResources = env.var.split(',').sort()
  echo "Resources locked: ${lockedResources}"
}
echo 'Finish'
```

More examples are [here](src/doc/examples/readme.md).

----

## Dynamic resource behavior

When new resources are added to the system, waiting jobs can automatically pick them up:

- **Pipeline jobs** waiting in the lock step queue are re-evaluated immediately
- **Freestyle jobs** waiting in the Jenkins build queue are re-evaluated via queue maintenance

This allows you to dynamically add resources to your resource pool without requiring waiting jobs to be restarted.

### Example

If a job is waiting for a resource with label `printer` and all existing printer resources are locked, adding a new resource with the label `printer` will allow the waiting job to acquire it immediately.

### Limitations

- **Modifying labels on existing resources does NOT trigger re-evaluation.** Only adding new resources triggers waiting jobs to re-evaluate. If you change labels on an existing resource, you can manually call `LockableResourcesManager.get().refreshQueue()` via Script Console to notify waiting jobs.
- **Removing resources** does not affect waiting jobs (they continue waiting for other resources with matching criteria).

----

## Node mirroring

Lockable resources plugin allow to mirror nodes (agents) into lockable resources. This eliminate effort by re-creating resources on every node change.

That means when you create new node, it will be also created new lockable-resource with the same name. When the node has been deleted, lockable-resource will be deleted too.

Following properties are mirrored:

- name.
- labels. Please note, that labels still contains node-name self.
- description.

To allow this behavior start jenkins with option `-Dorg.jenkins.plugins.lockableresources.ENABLE_NODE_MIRROR=true` or run this groovy code.

```groovy
System.setProperty("org.jenkins.plugins.lockableresources.ENABLE_NODE_MIRROR", "true");
```

> *Note:* When the node has been deleted, during the lockable-resource is locked / reserved / queued, then the lockable-resource will be NOT deleted.

### Cloud agents (Kubernetes and similar)

Node mirroring also works for cloud agents, but only after Jenkins has created them. When a cloud agent is added or removed, Jenkins fires the same configuration change event that triggers mirroring. The agent then gets a lockable resource with the same name and labels, and that resource is removed again when the agent goes away (unless it is locked or reserved at that moment, see the note above).

Because the resource only exists once the agent is running, node mirroring can't limit how many cloud agents Jenkins starts at the same time. To do that, create a fixed set of resources with a shared label, one per allowed agent (for example `k8s-slot-1` to `k8s-slot-5`, all with the label `k8s-slot`). Then lock one of them before asking for the agent:

```groovy
lock(label: 'k8s-slot', quantity: 1) {
    node('kubernetes') {
        // build steps
    }
}
```

----

## Remote lockable resources

A resource can be locked from a *different* Jenkins controller. This is for hardware that only one
controller owns but several need to use - a test rig, a licence dongle, a PLC - without duplicating
the resource definition on every controller and hoping the duplicates never disagree.

The controller that owns the resource is the **server**. Any controller that locks it is a **client**.
A controller can be both. From the pipeline it is one extra argument:

```groovy
lock(resource: 'plc-01', serverId: 'server-a') {
  echo 'This build holds plc-01, which lives on server-a'
}
```

Everything else about `lock()` behaves as it does locally: `label`, `quantity`, `variable`, `extra`,
`priority`, `skipIfLocked`, `inversePrecedence` and the allocate timeout all work the same way, and
the queue on the server is shared between local and remote waiters. The exceptions are `candidates`,
`onReleaseDelay` and `onCancelDelay`, which are local only: a remote lock with any of them fails with an
error. A remote lock **fails closed**:
if the server cannot be reached, the step fails rather than running the block unlocked.

`updateLock` works on the resource a remote lock holds as well, see
[Updating a resource you hold on a server](#updating-a-resource-you-hold-on-a-server).

### On the server (the controller that owns the resource)

1. *Manage Jenkins* → *Configure System* → *Lockable Resources (Server)* → **Enable remote API**.
2. Set **Expose label(s)** - one or more labels, separated by spaces. Only resources carrying one of
   them can be seen or locked remotely. It is empty by default, which exposes nothing: an enabled
   API on its own hands out no resources.
3. Create a Jenkins user for the clients, give it the **Lockable Resources / RemoteUse** permission,
   and generate an API token for it (*User* → *Security* → *API Token*).

A client holding a lock heartbeats while it works. If the heartbeats stop for 60 seconds the server
marks the lease `STALE` and says so on the lockable resources page, but it does **not** release it:
a client that has gone quiet may still be driving the hardware, and handing the resource to someone
else on that guess is the one outcome a lock exists to prevent. Releasing a stale lease is an
administrator's decision, taken from that page.

### On the client (the controller that locks it)

Add the server under *Lockable Resources (Client)* → **Remote servers**: a **Server ID** (the name
used in `serverId:`), the **Remote Jenkins URL**, and a **Credentials ID** - a username/password
credential holding the server user's name and API token. Set **Client ID** to something that
identifies this controller; it is what the server shows next to the lock.

### Updating a resource you hold on a server

Inside the `lock()` block that holds a resource on a server, `updateLock` with the same `serverId` changes that
resource on the server. The typical use is taking a broken resource out of circulation before the lock is
released, so that the next build does not get a resource nobody has looked at:

```groovy
lock(resource: 'plc-01', serverId: 'server-a') {
  try {
    runTests()
  } catch (e) {
    updateLock(serverId: 'server-a', resource: 'plc-01',
               disabledCause: "Tests crashed in ${env.BUILD_URL}")
    throw e
  }
}
```

The resource stays with the build until the block ends. It is then free but disabled: no waiting build gets it,
including the ones that were already in the queue when it was disabled, until it is enabled again - with the
*Enable* button on the server's *Lockable Resources* page, or with `disabledCause: null`. The server shows the
cause as `[remote: <Client ID>] <cause>`.

The options mean on the server what they mean locally, and the server carries them out with the same code. What
differs is which resource can be named, and who has to be allowed to change it:

* **Only a resource that the enclosing remote `lock()` of this build holds.** A remote `updateLock` therefore never
  creates a resource on the server: `createResource` changes nothing for a resource the build holds (it exists, as
  locally), and naming a resource the build does not hold fails the step.
* **The server checks the permission that the same change needs on its *Lockable Resources* page**, for the user
  whose API token the client uses, besides *RemoteUse*: *Disable* for `disabledCause`, *Configure* for the labels,
  `createResource` and `deleteResource`, *Reserve* for `setNote`. Without it the step fails and nothing is changed.
  To allow it for some clients only, give each client controller its own user on the server.
* `deleteResource` fails, as it does locally for a resource that is locked.
* **It fails closed**, like the remote `lock()`: an error from the server fails the step, and so does a server of an
  older plugin version, which does not have this call.
* With **Forced server ID** (delegated mode) `updateLock` goes to the server with or without `serverId`, as `lock()`
  does, since no local resource can be reached from a pipeline then.

The same call is available over REST for tools that are not Jenkins, see
[remote-api-curl.md](src/doc/examples/remote-api-curl.md).

### Delegated mode

Setting **Forced server ID** on a client sends *every* `lock()` on that controller to the named
server, including locks that name no `serverId` at all. It also **overrides a `serverId` a pipeline
did name**, which is the point of it - the administrator decides where locks go - but it does mean a
pipeline cannot opt out. The override is logged in the build log.

### Maintenance

Turning off **Accept new acquire requests** on a server refuses new acquires while leaving locks
already held alone: heartbeats and releases keep working, and waiting clients retry rather than
fail. Use it to drain a server before taking it down.

A remote can also be switched off from the client side (**Enabled** on the entry) without deleting
its configuration.

### Locking from something that is not Jenkins

The same locks are reachable over REST, so scripts and non-Jenkins tools can take them too. See
[remote-api-curl.md](src/doc/examples/remote-api-curl.md) for the endpoints and a worked example.

From GitHub Actions, use
[Jenkins Lockable Resources Connector](https://github.com/kohtaro-satoh/jenkins-lockable-resources-connector),
a separately maintained action built on this API. A job's acquire request joins the same queue as
`lock()` steps, and the lock is released when the job ends, like at the end of a `lock()` block.

----

## Improve performance

To be safe thread over all jobs and resources, need to be all operations synchronized.
This might lead to slow down your jobs. The jenkins self, has low CPU usage, but your jobs are very slow. Why?

The most time are spend to write the lockable-resources states into local file system. This is important to get the correct state after Jenkins reboots.

To eliminate this saving time has been added a property *DISABLE_SAVE*.

+ The best way is to use it with JCaC plugin. So you are sure, you have still correct
resources on Jenkins start.
+ When you set pipeline durability level to *PERFORMANCE_OPTIMIZED*, it makes also sense to set this property to true.

> *Note:* Keep in mind, that you will lost all your manual changes!

> *Note:* This option is experimental. It has been tested in many scenarios, but no body know.

To allow this behavior start jenkins with option `-Dorg.jenkins.plugins.lockableresources.DISABLE_SAVE=true` or run this groovy code.

```groovy
System.setProperty("org.jenkins.plugins.lockableresources.DISABLE_SAVE", "true");
```

## Detailed lock cause

Tle plugin step lock() will inform you in the build log detailed block cause. The size of cause depends on count of ordered resources and size of current queue. To eliminate big unreadable logs we limited the size. To see all cause change the properties as follow:

```groovy
System.setProperty("org.jenkins.plugins.lockableresources.PRINT_BLOCKED_RESOURCE", "-1");
System.setProperty("org.jenkins.plugins.lockableresources.PRINT_QUEUE_INFO", "-1");
```

*PRINT_BLOCKED_RESOURCE* means how many of ordered resources are printed. Per default 2.
*PRINT_QUEUE_INFO* how many queue items are printed. Per default 2.

 0 means disabled
 -1 means all / unlimited.

## Locked resources on the build page

A build that locks a resource gets a **Lockable resources** entry in its sidebar at
`<build URL>/locked-resources/`. The page lists the lock events for that build.

The same data is available as JSON at `<build URL>/locked-resources/api/json`:

```sh
curl -s "$JENKINS_URL/job/my-job/12/locked-resources/api/json"
```

Notes:

- Only builds that used a lockable resource have this page. For any other build the URL returns 404.
- `logs` is the event history, oldest first. Each entry has:
  - `name`: the resource name.
  - `step`: the event type. The values are `try` (the build started waiting for the resource), `acquired`, `released`, and `skipped` (a remote lock that the server skipped, so the block did not run).
  - `action`: the description of the `lock` step.
  - `timeStamp`: the event time in epoch milliseconds.
- `resourcesInUse` lists the resources this build holds right now. It is empty once the build has released them.
- The page shows the same data as the build page. The JSON layout is not yet a stable public API, so scripts that depend on it may need updating after a plugin upgrade.

## Resource status and statistics API

`<JENKINS_URL>/lockable-resources/api/json` lists every resource with its `state` (`FREE`,
`RESERVED`, `LOCKED`, `QUEUED` or `DISABLED`), the holder of the lock in `lockedBy` (a build, or a
remote client with `"remote": true`), its `description`, `note` and `properties`, and lock
statistics in `stats`: lock count, total and average hold time and average queue wait, counted in
memory since the plugin started. It is read-only and needs the **Lockable Resources / View**
permission.

```sh
curl -s -u "$USER:$TOKEN" "$JENKINS_URL/lockable-resources/api/json" | jq '.resources[] | {name, state, lockedBy, stats}'
```

- The response follows the JSON Schema in
  [`src/doc/api/lockable-resources-api.schema.json`](src/doc/api/lockable-resources-api.schema.json).
- Shell and Python examples, and what each field means:
  [Read resource status and statistics from the JSON API](src/doc/examples/resource-status-api.md).
- The statistics are not saved: a restart starts counting from zero.

## Configuration as Code

This plugin can be configured via
[Configuration-as-Code](https://github.com/jenkinsci/configuration-as-code-plugin).

### Example configuration

```yml
unclassified:
  lockableResourcesManager:
    declaredResources:
      - name: "S7_1200_1"
        description: "S7 PLC model 1200"
        labels: "plc:S7 model:1200"
      - name: "S7_1200_2"
        labels: "plc:S7 model:1200"
      - name: "Resource-with-properties"
        properties:
          - name: "Property-A"
            value: "Value"
```

Properties *description*, *labels* and *properties* are optional.

Fields like *reservedBy*, *reservedTimestamp* or *note* are not supported, they will be ignored.

### Remote locking

[Remote locking](#remote-lockable-resources) is configured under the same key. A controller may act
as a server, as a client, or as both, so the two groups are independent:

```yml
unclassified:
  lockableResourcesManager:
    # Server side: this controller lets others lock its resources
    remoteApiEnabled: true
    exposeLabel: "remote-enabled"
    acceptNewAcquires: true      # maintenance switch; default is true

    # Client side: this controller locks resources on others
    clientId: "jenkins-client-1"
    forcedServerId: ""           # non-empty enables delegated mode
    remotes:
      - serverId: "server-a"
        url: "http://jenkins-server-a:8080/jenkins"
        credentialsId: "server-a-token"
      - serverId: "server-b"
        url: "https://jenkins-server-b.example.com/"
        credentialsId: "server-b-token"
        enabled: false           # configured but not used; default is true

    declaredResources:
      - name: "plc-01"
        labels: "plc remote-enabled"
```

Only resources whose labels include one of the *exposeLabel* labels are reachable remotely, so
`plc-01` above is, and a resource labelled only `plc` is not.

----

## lockable-resources overview

The page *Manage Jenkins* > *Lockable Resources* (also accessible at `<jenkinsRootUrl>/lockable-resources/`) provides a management dashboard for all lockable resources. When accessed from Manage Jenkins, it renders with the sidebar layout; when accessed directly via the URL, it renders as a standalone page.

The page has four tabs: **Overview**, **Resources**, **Labels**, and **Queue**.

### Overview

Provides at-a-glance stats including a resource donut chart (locked/reserved/free), utilization percentages, top labels, and queue metrics (longest wait, most contended resource). Cards are clickable to jump to the relevant tab.

### Resources

Provides a status overview of all resources and actions to change resource status.

Resources can be created, edited, and deleted directly from this tab using the **Add Resource** button and per-row edit/delete actions (requires CONFIGURE permission). Bulk actions (reserve, unreserve, unlock, steal) are available via multi-select checkboxes.

Name | Permission | Description
-----|------------|------------
Add Resource | CONFIGURE | Creates a new lockable resource.
Edit (Gear Icon) | CONFIGURE | Edits an existing resource (name, description, labels, properties).
Delete | CONFIGURE | Deletes a resource (only if not locked, reserved, or queued).
Move up / Move down | CONFIGURE | Moves a resource one position up or down in the resource list. See [Resource order](#resource-order).
Reserve | RESERVE | Reserves an available resource for currently logged user indefinitely (until that person, or some explicit scripted action, decides to release the resource).
Unreserve | RESERVE | Un-reserves a resource that may be reserved by some person already. The user can unreserve only own resource. Administrator can unreserve any resource.
Unlock | UNLOCK | Unlocks a resource that may be or not be locked by some job (or reserved by some user) already.
Steal lock | STEAL | Reserves a resource that may be or not be locked by some job (or reserved by some user) already. Giving it away to currently logged user indefinitely (until that person, or some explicit scripted action, later decides to release the resource).
Reassign | STEAL | Reserves a resource that may be or not be reserved by some person already. Giving it away to currently logged user indefinitely (until that person, or some explicit scripted action, decides to release the resource).
Reset | UNLOCK | Reset a resource that may be reserved, locked or queued.
Note | RESERVE | Add or edit resource note.

#### Resource order

New resources are added at the end of the list. Use the *Move up* and *Move down* buttons of a row
to change the order; the new order is saved immediately.

The order matters when a `lock` asks for a label (or for a group only) with a quantity and the
default `resourceSelectStrategy: 'sequential'`: the first free matching resources in this order
are locked. With **Require distinct resources** enabled the order is a preference only.
The order has no effect on `resourceSelectStrategy: 'random'`, on resources requested by name, or on
`candidates`, which are tried in the order of the given list.

Resources declared with [Configuration as Code](#configuration-as-code) are put in the order of the
YAML file each time the configuration is applied, so change the order there for those resources.

### Labels

Provides an overview over all lockable-resources labels.

> *Note:* Please keep in mind, that lockable-resource-label is not the same as node-label!

### Queue

Provides an overview of currently queued requests with server-side pagination for performance with large queues.
A request is queued by the pipeline step `lock()`. When the requested resource(s) is currently in use (not free), then any new request for this resource will be added into the queue.

A resource may be requested by:

- name, such as in `lock('ABC') { ... }`
- label, such as in `lock(label : 'COFFEE_MACHINE')`

> *Note:* Please keep in mind that groovy expressions are currently supported only in free-style jobs. Free-style jobs do not update this queue and therefore can not be shown in this view.

> *Note:* An empty value in the column 'Requested at' means that this build has been started in an older plugin version - [1117.v157231b_03882](https://github.com/jenkinsci/lockable-resources-plugin/releases/tag/1117.v157231b_03882) and early. In this case we cannot recognize the timestamp.

### Permissions

The plugin defines its own permission group under *Manage Jenkins* > *Security* > *Authorization*:

Permission | Implied by | Description
-----------|------------|------------
View | Jenkins.READ | See the lockable resources page and resource status.
Configure | Jenkins.ADMINISTER | Create, edit, and delete resources.
Unlock | Jenkins.ADMINISTER | Manually unlock a resource.
Reserve | Jenkins.ADMINISTER | Reserve or unreserve a resource, and edit its note.
Steal | Jenkins.ADMINISTER | Steal a lock from another build.
Disable | Configure | Disable or enable a resource: take it out of service and put it back.
Queue | Jenkins.ADMINISTER | Reorder the lock wait queue.
RemoteUse | Jenkins.ADMINISTER | Acquire and release locks through the [remote lock REST API](#remote-lockable-resources). Grant it to the machine users whose API tokens remote client controllers use. To change a resource that such a lock holds with `updateLock`, the user also needs the permission for that change, see [Updating a resource you hold on a server](#updating-a-resource-you-hold-on-a-server).

All mutating permissions default to `ADMINISTER`, preserving existing behavior. Admins can delegate individual permissions to specific roles without granting full admin access.

----

## Upgrading scripts from versions before 1309

Release [1309.ve21874387edf](https://github.com/jenkinsci/lockable-resources-plugin/releases/tag/1309.ve21874387edf) removed some deprecated `LockableResourcesManager` methods that trusted Groovy scripts (Script Console, global shared libraries) used to call. See [#712](https://github.com/jenkinsci/lockable-resources-plugin/issues/712).

Old call | Use now
---------|--------
`lrm.unlock(resources, build)` | `lrm.unlockResources(resources, build)`
`lrm.unlock(resources, build, inversePrecedence)` | `lrm.unlockResources(resources, build)`
`lrm.unlockNames(names, build, inversePrecedence)` | `lrm.unlockNames(names, build)`
`lrm.getResourcesFromBuild(build)` | `lrm.getReadOnlyResources().findAll { it.build == build }`

Pass `null` as the build to unlock each resource from whatever build holds it, as the old `unlock(resources, null)` did:

```groovy
def lrm = org.jenkins.plugins.lockableresources.LockableResourcesManager.get()
lrm.unlockResources([lrm.fromName('testSUT-1')], null)
```

`lrm.unlockResources(resources)` without a build does the same. To free every resource that one build holds, call `lrm.unlockBuild(build)`.

----

## Upgrading from 1102.vde5663d777cf

Due an [issue](https://github.com/jenkinsci/lockable-resources-plugin/issues/434) **is not possible anymore to read resource-labels** from the config file org.jenkins.plugins.lockableresources.LockableResourcesManager.xml, **which is generated in the release** [1102.vde5663d777cf](https://github.com/jenkinsci/lockable-resources-plugin/releases/tag/1102.vde5663d777cf)

This issue does not **effect** instances configured by [Configuration-as-Code](https://github.com/jenkinsci/configuration-as-code-plugin) plugin.

A possible solution is to remove the `<string>` tags from your `org.jenkins.plugins.lockableresources.LockableResourcesManager.xml` config file manually, before you upgrade to new version (Keep in mind that a backup is still good idea).

Example:

change this one

```xml
<labels>
  <string>tests-integration-installation</string>
</labels>
```

to

```xml
<labels>
  tests-integration-installation
</labels>
```

----

## Changelog

- See [GitHub Releases](https://github.com/jenkinsci/lockable-resources-plugin/releases)
  for recent versions.
- See the [old changelog](CHANGELOG.old.md) for versions 2.5 and older.

----

## Report an Issue

Please report issues and enhancements through the [Jenkins issue tracker in GitHub](https://github.com/jenkinsci/lockable-resources-plugin/issues/new/choose)

----

## Contributing

Contributions are welcome, please
refer to the separate [CONTRIBUTING](CONTRIBUTING.md) document
for details on how to proceed!
Join [Gitter channel](https://gitter.im/jenkinsci/lockable-resources) to discuss your ideas with the community.

----

## License

All source code is licensed under the MIT license.
See [LICENSE](LICENSE.txt)
