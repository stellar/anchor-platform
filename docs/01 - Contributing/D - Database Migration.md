# Database Migrations

- [Database Migrations](#database-migrations)
  - [Applying Migrations](#applying-migrations)
  - [Adding a New Migration](#adding-a-new-migration)
    - [A. Adding a Database Connection](#a-adding-a-database-connection)
    - [B. Generating & Registering a new Changelog File](#b-generating--registering-a-new-changelog-file)

[Flyway] is used by this project for database migrations. Flyway is able to generate migration scripts (via JPA buddy) 
and Spring will automatically apply the changes to the database (if Flyway is enabled).

## Applying Migrations

Flyway is disabled by default. When it is enabled, the pending migrations are applied automatically when the
application starts. It applies to the `postgres` and `aurora` database types. Enable it in the Anchor Platform
configuration, or with the `DATA_FLYWAY_ENABLED` environment variable:
```yaml
data:
  flyway_enabled: true
```

When it is disabled, Hibernate updates the schema from the entities instead (`spring.jpa.hibernate.ddl-auto: update`) and
no migration runs. Flyway cannot take over a schema that Hibernate created: `V1` creates the same tables and fails. Use an
empty database or schema when you enable it. `data.flyway_baseline_on_migrate: true` only lets Flyway start in a schema
that holds other tables: the baseline is version 0, so every migration still runs.

## Adding a New Migration

We usually generate the migrations using IntelliJ IDEA's JPA Buddy plugin. If you don't have it installed yet, please 
go ahead and download it at https://plugins.jetbrains.com/plugin/15075-jpa-buddy.

There's also an option to generate the migration from command-line or even manually, but we won't be covering that in 
this tutorial.

### A. Adding a Database Connection

Flyway migration generator tool will need to compare your current database state with the project database entities, 
in order to be able to generate a diff that can bring your database to the desired state mapped in the code.

To connect a database, go to JPA Structure -> DB connections -> right click `new` -> DB connection

![img_4.png](/docs/resources/img/flyway-db-connection.png)

### B. Generating & Registering a new Changelog File

1. When data models or table names are changed, a new changelog can be generated. New(+) -> Diff Versioned Migration:

    ![img.png](/docs/resources/img/flyway-changelog1.png)

2. Select the DB connection to create a "diff" against

    ![img_3.png](/docs/resources/img/flyway-changelog2.png)

3. Review the changes and generate the migration file.
   > Note: The migration file format =`<Prefix><Version>__<Description>.sql`

    > Note: `Directory` should be set to `platform/src/main/resources/db/migration/` so all the SQL migrations are in one place.

    > Note: A migration that needs code, such as a data backfill, is a Java class in `platform/src/main/java/db/migration/`.
    > SQL and Java migrations share one version sequence, so check both directories for the next number.

    > Note: Never edit a migration that was released. Flyway compares the checksums of the SQL migrations and refuses
    > to start when one changed.

    ![img_1.png](/docs/resources/img/flyway-changelog3.png)



[Flyway]: https://flywaydb.org/
