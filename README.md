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
The program will create the table if needed.

- If `PUT_FILE` is not set or false: it inserts batches using JDBC `addBatch`, committing after each batch and printing timing.
- If `PUT_FILE` is true: for each batch, it generates a CSV locally, `PUT`s it to the table stage `@%<table>`, then `COPY INTO <table>` from that file, printing per-step timings. The local temp CSV is deleted after upload and copy.

## Table schema
```sql
CREATE TABLE IF NOT EXISTS BATCH_INSERT_DEMO (
  id INT NOT NULL,
  name STRING,
  amount NUMBER(10,2),
  created_at TIMESTAMP_NTZ
);
```

## Notes
- All connection settings are provided via environment variables; no credentials in code.
- Uses `maven-shade-plugin` to produce a runnable (fat) JAR including dependencies.
