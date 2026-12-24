# How to contribute

<!-- TOC -->

* [How to contribute](#how-to-contribute)
    * [Set up the Development Environment](#set-up-the-development-environment)
    * [Git Guidelines](#git-guidelines)
    * [Secret Management](#secret-management)
    * [Logging Guidelines](#logging-guidelines)
    * [Database Migration](#database-migration)
    * [Github Workflows](#github-workflows)
    * [Flow Diagrams](#flow-diagrams)

<!-- TOC -->

👍🎉 First off, thanks for taking the time to contribute! 🎉👍

Check out the [Stellar Contribution Guide](https://github.com/stellar/.github/blob/master/CONTRIBUTING.md) that apply to
all Stellar projects.

## Set up the Development Environment

Check out
the [How to set up the development environment](A%20-%20Development%20Environment.md) guide.

## Git Guidelines

Check out the [Git Guidelines](B%20-%20Git%20Guidelines.md) guide.

## Secret Management

Do not check in secrets into the repository. This includes passwords, API keys or Stellar private keys. If you need
to add any secrets, update your local `.env` file and the `.env.example` describing the new secret.

## Logging Guidelines

When contributing code, think twice about a given log message because not every bit of information is equally important.
Therefore, the logging levels should be used consistently.

Please follow the [Logging Guidelines](C%20-%20Logging%20Guidelines.md).

## Database Migration

Please refer to [Database Migration](D%20-%20Database%20Migration.md) for information on
this topic.

## Github Workflows

Please refer to [Github Workflows](E%20-%20Github%20Workflows.md) for information on how the Github workflows are setup.

## Flow Diagrams

The SEP-6 [deposit](../diagrams/sep6/deposit.md) and [withdraw](../diagrams/sep6/withdraw.md) diagrams show the calls
between the wallet, the platform and the anchor.
