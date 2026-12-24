# Github Workflows

## Workflows Triggered by Github Events

The following workflows are triggered according to the Github events:

- `on_pull_request.yml`: triggered when a pull request is created or updated
- `on_push_to_develop.yml`: triggered when a pull request is merged or a commit is pushed to `develop`.
- `on_release_created_or_updated.yml`: triggered when a release is created or updated.

## Scheduled and Manual Workflows

- `socket-basics.yml`: Run the Socket static analysis and secret scanning, every week or manually.
- `socket-scan.yml`: Run the Socket dependency reachability scan, every week or manually.
- `on_testnet_reset.yml`: Prepare the test accounts after a testnet reset, manually.

## Callable Workflows

Here are the callable workflows:

- `sub_gradle_build.yml`: Run Gradle build and unit tests.
- `tests.yml`: Run the essential tests and the extended tests in parallel, only for the suites affected by the change.
- `sub_rust_build.yml`: Build and test the Soroban contracts.

`sub_gradle_build.yml` and `sub_rust_build.yml` can also be started manually. `tests.yml` needs the `anchor-platform-tar`
artifact that `sub_gradle_build.yml` uploads in the same workflow run.


## How to access the test results of the workflows

The test results of the workflows can be accessed from the `Actions` tab of the repository. The test results are stored
in the `Artifacts` section of the workflow run. 

