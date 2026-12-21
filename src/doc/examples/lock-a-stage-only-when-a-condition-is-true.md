# Lock a stage only when a condition is true

Sometimes a stage needs a resource only in some builds, for example only on the
main branch. In a scripted pipeline you wrap `lock` in an `if`. In a
declarative pipeline the lock of a whole stage goes in its `options`, and
`options` always takes the lock. The patterns below run the work in every
build and take the lock only when the condition is true.

The examples check `env.BRANCH_NAME == 'main'`. Multibranch Pipeline jobs set
`BRANCH_NAME`. In other jobs, use any other condition, for example a build
parameter or an environment variable.

## Lock inside a script block

Put the work in a closure, then call it inside `lock` when the condition is
true and without `lock` otherwise:

```groovy
pipeline {
  agent any
  stages {
    stage('Deploy') {
      steps {
        script {
          def deploy = {
            echo 'Deploying'
          }
          if (env.BRANCH_NAME == 'main') {
            lock('staging-server') {
              deploy()
            }
          } else {
            deploy()
          }
        }
      }
    }
  }
}
```

This works with the default settings. The lock covers the steps of this
stage only, not nested stages.

## Use two stages with when

Give the locked case and the unlocked case their own stage, and let `when`
pick one:

```groovy
pipeline {
  agent any
  stages {
    stage('Deploy on main') {
      when {
        beforeOptions true
        expression { env.BRANCH_NAME == 'main' }
      }
      options {
        lock('staging-server')
      }
      steps {
        echo 'Deploying'
      }
    }
    stage('Deploy on other branches') {
      when {
        not {
          expression { env.BRANCH_NAME == 'main' }
        }
      }
      steps {
        echo 'Deploying'
      }
    }
  }
}
```

Keep `beforeOptions true`. Without it, Jenkins takes the lock in `options`
before it checks `when`, so on other branches the skipped stage still waits
for `staging-server`.

This also works with the default settings, and either stage can hold nested
stages instead of steps.

## Lock nothing when the condition is false

Pass a resource name when the condition is true and `null` when it is false:

```groovy
pipeline {
  agent any
  stages {
    stage('Deploy') {
      options {
        lock(resource: env.BRANCH_NAME == 'main' ? 'staging-server' : null)
      }
      steps {
        echo 'Deploying'
      }
    }
  }
}
```

On other branches the build log shows `Lock acquired on [nothing]` and the
stage runs at once, even while `staging-server` is in use.

This needs the **Allow empty or null values** option in the **Lockable
Resources Manager** section of **Manage Jenkins > System**. It is off by
default. Without it, the stage fails with
`Either resource label or resource name must be specified.` The option is
global and its help says to use it at your own risk: once it is on, every
`lock` in every job whose `resource`, `label` and `extra` all end up null or
empty locks nothing instead of failing, so a misspelled environment variable
silently means no lock.

The option also covers an empty `extra` list, so the older pattern
`lock(extra: condition ? [[resource: 'staging-server']] : [])` needs it too.
