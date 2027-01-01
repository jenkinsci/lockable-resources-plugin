# Lock a resource per matrix cell

A Declarative `matrix` runs the same stages once for each combination of axis values.
Each cell often needs its own resource: a Windows test machine for the `Windows` cell,
a Linux one for the `Linux` cell.

## Lock by label in the matrix options

Give the resources labels that contain the axis value, for example `LOCK_Windows` and
`LOCK_Linux`. Write the label in **single quotes** and set `expandVariables: true`:

```groovy
pipeline {
  agent none
  stages {
    stage('test') {
      matrix {
        axes {
          axis {
            name 'PLATFORM'
            values 'Windows', 'Linux'
          }
        }
        options {
          lock(label: 'LOCK_${PLATFORM}', quantity: 1, variable: 'TEST_MACHINE', expandVariables: true)
        }
        stages {
          stage('run tests') {
            steps {
              echo "Testing on ${PLATFORM} with ${env.TEST_MACHINE}"
            }
          }
        }
      }
    }
  }
}
```

The `Windows` cell locks a resource with the label `LOCK_Windows` and the `Linux` cell one with
`LOCK_Linux`. Both cells run at the same time when both resources are free.

The same works in the `options` of a stage inside the matrix, and for a resource name:

```groovy
stage('run tests') {
  options {
    lock(resource: 'printer-${PLATFORM}', expandVariables: true)
  }
  steps {
    echo "Printing on printer-${PLATFORM}"
  }
}
```

## Why single quotes

Declarative evaluates the arguments of `options` when it reads the pipeline, before the axis
values of a cell are set:

- `lock(label: "LOCK_${PLATFORM}")` fails with
  `groovy.lang.MissingPropertyException: No such property: PLATFORM`.
- `lock(label: "LOCK_${env.PLATFORM}")` fails with `The resource label does not exist: LOCK_null.`

With single quotes, `lock` gets the text `LOCK_${PLATFORM}`. With `expandVariables: true` it replaces
`${PLATFORM}` itself when the cell starts, from the environment of the cell. The build log shows the
result:

```text
Expanded [LOCK_${PLATFORM}] to [LOCK_Windows]
Lock acquired on [Label: LOCK_Windows, Quantity: 1] ...
```

## Rules

- `expandVariables` is off by default. Without it, names and labels are used as written.
- `lock` replaces `${NAME}` and `${env.NAME}` in `resource`, `label` and `candidates`, also inside
  `extra`, with the value of the environment variable `NAME`. This works in Scripted Pipeline too,
  for example inside `withEnv(['PLATFORM=Linux']) { lock(resource: 'printer-${PLATFORM}', expandVariables: true) { ... } }`.
- A variable that is not set is left as it is.
- A value used in a label must not contain whitespace, quotes or label operators
  (`& | ! ( ) < >` or a trailing `-`), so it cannot change the label expression. The step fails otherwise.

## Alternative: lock inside the steps

You can also use `lock` as a step inside the cell. Double quotes work there, because the string is
built when the step runs. The lock then covers only the steps inside it, not the whole stage.

```groovy
stage('run tests') {
  steps {
    lock(label: "LOCK_${PLATFORM}", quantity: 1) {
      echo "Testing on ${PLATFORM}"
    }
  }
}
```
