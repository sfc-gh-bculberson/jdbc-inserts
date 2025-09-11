# Snowflake JDBC Batch Inserts

Maven Java app that connects to Snowflake and inserts randomly generated records using `addBatch`, starting with 1 record and increasing up to 10,000 by 100-record increments (1, 101, 201, ..., 9901).

## Prerequisites
- Java 17+
- Maven 3.8+
- Network access to your Snowflake account

## Environment variables
Set these before running:

```bash
export SNOWFLAKE_ACCOUNT="<account_identifier>"       # e.g. abcd-xy12345
export SNOWFLAKE_USER="<username>"
export SNOWFLAKE_PASSWORD="<password>"
export SNOWFLAKE_DATABASE="<database>"
export SNOWFLAKE_SCHEMA="<schema>"
export SNOWFLAKE_WAREHOUSE="<warehouse>"
# Optional
export SNOWFLAKE_ROLE="<role>"
export SNOWFLAKE_TABLE="BATCH_INSERT_DEMO"
export PUT_FILE="false"  # set to true/1 to use CSV + PUT + COPY
```

## Build
```bash
cd /Users/bculberson/projects/jdbc-inserts
mvn -q -DskipTests clean package
```
Produces an executable JAR at `target/jdbc-inserts-1.0.0.jar`.

## Run
```bash
java -jar target/jdbc-inserts-1.0.0.jar
```
Behavior and tables:

- The app creates destination tables automatically with the same schema:
  - `<SNOWFLAKE_TABLE>_JDBC` is always created and used for JDBC inserts
  - `<SNOWFLAKE_TABLE>_PUT` is created and used only when `PUT_FILE=true`

- If `PUT_FILE` is not set or false:
  - Each batch is inserted via JDBC `addBatch` into `<SNOWFLAKE_TABLE>_JDBC`, committing after each batch

- If `PUT_FILE` is true:
  - Each batch is inserted twice using the exact same generated rows:
    - JDBC `addBatch` into `<SNOWFLAKE_TABLE>_JDBC`
    - CSV generated to a temp file, `PUT` to `@%<SNOWFLAKE_TABLE>_PUT`, then `COPY INTO <SNOWFLAKE_TABLE>_PUT`
  - The local temp CSV and staged file are cleaned up after load

Example logs (format is consistent across modes):

```text
JDBC: rows=1000 | rec/s=54321.09 | elapsed_ms=18 | table=BATCH_INSERT_DEMO_JDBC | total_rows=1000
PUT/COPY: rows=1000 | rec/s=81234.56 | elapsed_ms=12 | put_ms=7 | table=BATCH_INSERT_DEMO_PUT | total_rows=1000
```

## Table schema
```sql
-- Both tables share the same schema; names are derived from SNOWFLAKE_TABLE
CREATE TABLE IF NOT EXISTS BATCH_INSERT_DEMO_JDBC (
  id INT NOT NULL,
  name STRING,
  amount NUMBER(10,2),
  created_at TIMESTAMP_NTZ
);

CREATE TABLE IF NOT EXISTS BATCH_INSERT_DEMO_PUT (
  id INT NOT NULL,
  name STRING,
  amount NUMBER(10,2),
  created_at TIMESTAMP_NTZ
);
```

## Notes
- All connection settings are provided via environment variables; no credentials in code.
- Uses `maven-shade-plugin` to produce a runnable (fat) JAR including dependencies.
