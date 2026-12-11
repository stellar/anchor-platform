> [!WARNING]
> **The Anchor Platform is deprecated.**
>
> This project is no longer under active development and will reach end-of-life (EOL) **no earlier than
> the end of Q1 2027**. We will announce a firm EOL date here and on the
> [releases page](https://github.com/stellar/anchor-platform/releases) at least **60 days** in advance.
>
> **Until EOL:**
> - We will only ship fixes for **critical** security vulnerabilities, as determined by the Stellar Development
>   Foundation.
> - We are not accepting new features or feature requests.
>
> **At EOL:**
> - This repository will be archived and become read-only.
> - Existing releases and Docker images will remain available, but will no longer receive updates of any kind,
>   including security fixes.

[![License](https://badgen.net/badge/license/Apache%202/blue?icon=github&label=License)](https://github.com/stellar/anchor-platform/blob/develop/LICENSE)
[![GitHub Version](https://badgen.net/github/release/stellar/anchor-platform?icon=github&label=Latest%20release)](https://github.com/stellar/anchor-platform/releases)
[![Docker](https://badgen.net/badge/Latest%20Release/v5.0.2/blue?icon=docker)](https://hub.docker.com/r/stellar/anchor-platform/tags?page=1&name=5.0.2)
![Develop Branch](https://github.com/stellar/anchor-platform/actions/workflows/on_push_to_develop.yml/badge.svg?branch=develop)

<div style="text-align: center">
<img alt="Stellar" src="https://github.com/stellar/.github/raw/master/stellar-logo.png" width="558" />
<br/>
<strong>Creating equitable access to the global financial system</strong>
</div>

# Stellar Anchor Platform

The Anchor Platform is the easiest and fastest way to deploy
a [SEP-compatible](https://github.com/stellar/stellar-protocol/tree/master/ecosystem) anchor service.

It implements the majority of standardized API (`SEP`) endpoints that wallets, exchanges, and other applications use,
and provides a set of backend HTTPS APIs & callbacks for the anchor to integrate with for specifying fees, exchange
rates, and off-chain transaction status updates.

The goal of the Anchor Platform is to abstract all Stellar-specific functionality and requirements for running an
anchor, allowing businesses to focus on the core business logic necessary to provide these services.

## Reporting Security Vulnerabilities

> [!NOTE]
> Please do not report security vulnerabilities through public GitHub issues. Report them privately through
> [GitHub private vulnerability reporting](https://github.com/stellar/anchor-platform/security/advisories/new).
> See [SECURITY.md](SECURITY.md) for details.

## Getting Started

To get started, visit the [Anchor Platform documentation](https://developers.stellar.org/docs/platforms/anchor-platform).
Release notes can be found on the
project's [releases page](https://github.com/stellar/anchor-platform/releases).

## Contributing

Please refer to our [How to contribute](/docs/01%20-%20Contributing/README.md) guide for more information on how to
contribute to this project.

## Directory Layout

- __docs__: Contains the documentation for the Anchor Platform.
- __api_schema__: Contains the Java classes and interfaces that represent the API schema.
- __core__: Contains the core Anchor Platform implementation. Most of the SEP business logics are implemented here. No
  infrastructures, such as database, configuration, queue, or logging implementations are assumed in this sub-project.
- __platform__: Contains the Anchor Platform implementation that uses Spring Boot as the underlying framework. This
  sub-project is responsible for providing the infrastructure implementations, such as database, configuration, queue,
  and logging. The `sep-server`, `platform-server`, `event-processor` and `stellar-observer` services
  are also implemented here.
- __kotlin_reference_server__: Contains the anchor's reference server implementation in Kotlin.
- __wallet_reference_server__: Contains the wallet's reference server implementation in Kotlin.
- __service_runner__: Contains the service runner implementation that runs services, such as SEP, platform, payment
  observer, and reference servers, etc. It also contains the main entry point of the Anchor Platform.
- __essential-tests__: Contains the essential integration tests and end-2-end tests for the Anchor Platform.
- __extended-tests__: Contains the extended integration tests and end-2-end tests for the Anchor Platform.

## Quickstart

Anchor Platform can be run locally using Docker Compose.

Run the Anchor Platform using Docker Compose:

```shell
cd quick-run
docker-compose up -d
```

This will start all services:
- **Platform** (ports 8080, 8085) - SEP server, platform API, event processor, and observer
- **Reference Server** (port 8091) - Reference anchor backend implementation
- **SEP-24 UI** (port 3000) - Interactive flow reference UI
- **Kafka** (port 29092) - Event processing message broker
- **PostgreSQL** (ports 5432, 5433) - Databases for platform and reference server

Verify the platform is running:
```shell
curl http://localhost:8080/.well-known/stellar.toml
```

To stop all services:
```shell
docker-compose down
```

The [Stellar Demo Wallet](https://demo-wallet.stellar.org) can be used to interact with the Anchor Platform. To get
started, create and fund a new account, then add a new asset with the following parameters.

| Parameter          | Value                                                      |
|--------------------|------------------------------------------------------------|
| Asset Code         | `USDC`                                                     |
| Anchor Home Domain | `localhost:8080`                                           |
| Issuer Public Key  | `GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP` |

Now you can deposit and withdraw USDC using the Stellar Demo Wallet.

## JVM options for the official image

The image starts the platform with `scripts/docker-start.sh`, which runs `java $JVM_FLAGS -jar ...`, so extra JVM
options go in the `JVM_FLAGS` environment variable.

JDK 17 from 17.0.6 up to, but not including, 17.0.21.1 has CVE-2026-114938, a memory-safety flaw in the accelerated
`java.util.Base64` decoder. Images are built on a fixed JDK. If you run an older image tag, or your own JDK below
17.0.21.1, upgrade, and until then disable the accelerated decoder:

```shell
JVM_FLAGS=-XX:-UseBASE64Intrinsics
```

The option needs no other flag and takes effect on restart.

## References

[SEP-1](https://stellar.org/protocol/sep-6): Stellar Info File

[SEP-6](https://stellar.org/protocol/sep-6): Deposit and Withdrawal API

[SEP-10](https://stellar.org/protocol/sep-10): Stellar Web Authentication

[SEP-12](https://stellar.org/protocol/sep-12): KYC API

[SEP-24](https://stellar.org/protocol/sep-24): Hosted Deposit and Withdrawal

[SEP-31](https://stellar.org/protocol/sep-31): Cross-Border Payments API

[SEP-38](https://stellar.org/protocol/sep-38): Anchor RFQ API
