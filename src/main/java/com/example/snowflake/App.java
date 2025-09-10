package com.example.snowflake;

import java.io.BufferedWriter;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Random;

public class App {

    private static final char[] ALPHANUMERIC_CHARS = ("abcdefghijklmnopqrstuvwxyz" +
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ" +
            "0123456789").toCharArray();

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required environment variable: " + name);
        }
        return value;
    }

    public static void main(String[] args) throws Exception {
        String account = requireEnv("SNOWFLAKE_ACCOUNT");
        String user = requireEnv("SNOWFLAKE_USER");
        String password = requireEnv("SNOWFLAKE_PASSWORD");
        String database = requireEnv("SNOWFLAKE_DATABASE");
        String schema = requireEnv("SNOWFLAKE_SCHEMA");
        String warehouse = requireEnv("SNOWFLAKE_WAREHOUSE");

        String role = System.getenv("SNOWFLAKE_ROLE");
        String baseTableName = System.getenv().getOrDefault("SNOWFLAKE_TABLE", "BATCH_INSERT_DEMO");
        boolean putFileMode = isTruthy(System.getenv("PUT_FILE"));

        String url = "jdbc:snowflake://" + account + ".snowflakecomputing.com";

        Properties properties = new Properties();
        properties.put("user", user);
        properties.put("password", password);
        properties.put("db", database);
        properties.put("schema", schema);
        properties.put("warehouse", warehouse);
        if (role != null && !role.isBlank()) {
            properties.put("role", role);
        }

        try (Connection connection = DriverManager.getConnection(url, properties)) {
            connection.setAutoCommit(false);

            String jdbcTable = baseTableName + "_JDBC";
            String putTable = baseTableName + "_PUT";

            createTableIfNotExists(connection, jdbcTable);
            if (putFileMode) {
                createTableIfNotExists(connection, putTable);
            }

            Random random = new Random();
            // Generate each batch once, insert via JDBC always; if PUT_FILE is enabled,
            // also PUT/COPY same batch
            String insertSqlJdbc = "INSERT INTO " + jdbcTable + " (id, name, amount, created_at) VALUES (?, ?, ?, ?)";
            try (PreparedStatement ps = connection.prepareStatement(insertSqlJdbc)) {
                int idCounter = 1;
                for (int batchSize = 1; batchSize <= 100000; batchSize += 1000) {
                    var records = generateBatchRecords(random, idCounter, batchSize);

                    // JDBC insert
                    for (Record r : records) {
                        ps.setInt(1, r.id);
                        ps.setString(2, r.name);
                        ps.setDouble(3, r.amount);
                        ps.setTimestamp(4, r.createdAt);
                        ps.addBatch();
                    }
                    long jdbcStartNs = System.nanoTime();
                    ps.executeBatch();
                    connection.commit();
                    long jdbcEndNs = System.nanoTime();
                    long jdbcElapsedMs = (jdbcEndNs - jdbcStartNs) / 1_000_000L;
                    double jdbcSeconds = Math.max((jdbcEndNs - jdbcStartNs) / 1_000_000_000.0, 1e-9);
                    double jdbcRps = batchSize / jdbcSeconds;
                    System.out.println(
                            "JDBC: rows=" + batchSize +
                                    " | rec/s=" + String.format("%.2f", jdbcRps) +
                                    " | elapsed_ms=" + jdbcElapsedMs +
                                    " | table=" + jdbcTable +
                                    " | total_rows=" + (idCounter + batchSize - 1));

                    // PUT/COPY using same records
                    if (putFileMode) {
                        String fileBase = putTable + "_batch_" + idCounter + "_" + batchSize + "_"
                                + System.currentTimeMillis() + ".csv";
                        Path csvPath = writeBatchCsv(records, fileBase);
                        String fileUri = csvPath.toUri().toString();
                        long putStartNs;
                        long putEndNs;
                        long copyStartNs;
                        long copyEndNs;
                        try (Statement st = connection.createStatement()) {
                            String putSql = "PUT '" + fileUri + "' @%" + putTable
                                    + " AUTO_COMPRESS=FALSE OVERWRITE=TRUE";
                            putStartNs = System.nanoTime();
                            st.execute(putSql);
                            putEndNs = System.nanoTime();

                            String copySql = "COPY INTO " + putTable + " FROM @%" + putTable + "/" + fileBase +
                                    " FILE_FORMAT=(TYPE=CSV FIELD_OPTIONALLY_ENCLOSED_BY='\\\"' TIMESTAMP_FORMAT='AUTO')";
                            copyStartNs = System.nanoTime();
                            st.execute(copySql);
                            copyEndNs = System.nanoTime();

                            try {
                                st.execute("REMOVE @%" + putTable + "/" + fileBase);
                            } catch (SQLException ignored) {
                            }
                        } finally {
                            try {
                                Files.deleteIfExists(csvPath);
                            } catch (IOException ignored) {
                            }
                        }

                        long copyElapsedMs = (copyEndNs - copyStartNs) / 1_000_000L;
                        double copySeconds = Math.max((copyEndNs - copyStartNs) / 1_000_000_000.0, 1e-9);
                        double copyRps = batchSize / copySeconds;
                        System.out.println(
                                "PUT/COPY: rows=" + batchSize +
                                        " | rec/s=" + String.format("%.2f", copyRps) +
                                        " | elapsed_ms=" + copyElapsedMs +
                                        " | put_ms=" + ((putEndNs - putStartNs) / 1_000_000L) +
                                        " | table=" + putTable +
                                        " | total_rows=" + (idCounter + batchSize - 1));
                    }

                    idCounter += batchSize;
                }
            }
        }
    }

    private static void createTableIfNotExists(Connection connection, String tableName) throws SQLException {
        String createSql = "CREATE OR REPLACE TABLE " + tableName + " (" +
                "id INT NOT NULL, " +
                "name STRING, " +
                "amount NUMBER(10,2), " +
                "created_at TIMESTAMP_NTZ" +
                ")";
        try (Statement st = connection.createStatement()) {
            st.execute(createSql);
        }
    }

    private static String randomString(Random random, int minLength, int maxLength) {
        int lengthRange = maxLength - minLength + 1;
        int length = minLength + random.nextInt(lengthRange);
        char[] buffer = new char[length];
        for (int i = 0; i < length; i++) {
            buffer[i] = ALPHANUMERIC_CHARS[random.nextInt(ALPHANUMERIC_CHARS.length)];
        }
        return new String(buffer);
    }

    private static Path writeBatchCsv(List<Record> records, String fileBase) throws IOException {
        Path tempDir = Files.createTempDirectory("sf_batch_");
        Path csvPath = tempDir.resolve(fileBase);
        try (BufferedWriter writer = Files.newBufferedWriter(csvPath, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            for (Record r : records) {
                writer.write(Integer.toString(r.id));
                writer.write(',');
                writer.write('"');
                writer.write(r.name);
                writer.write('"');
                writer.write(',');
                writer.write(Double.toString(r.amount));
                writer.write(',');
                writer.write(r.createdAt.toString());
                writer.newLine();
            }
        }
        return csvPath;
    }

    private static java.util.List<Record> generateBatchRecords(Random random, int startId, int batchSize) {
        List<Record> list = new ArrayList<>(batchSize);
        int id = startId;
        for (int i = 0; i < batchSize; i++) {
            String name = randomString(random, 25, 10240);
            double amount = Math.round((random.nextDouble() * 10000.0) * 100.0) / 100.0;
            java.sql.Timestamp createdAt = java.sql.Timestamp.from(Instant.now());
            list.add(new Record(id, name, amount, createdAt));
            id++;
        }
        return list;
    }

    private static final class Record {
        final int id;
        final String name;
        final double amount;
        final java.sql.Timestamp createdAt;

        Record(int id, String name, double amount, java.sql.Timestamp createdAt) {
            this.id = id;
            this.name = name;
            this.amount = amount;
            this.createdAt = createdAt;
        }
    }

    private static boolean isTruthy(String value) {
        if (value == null)
            return false;
        String v = value.trim().toLowerCase();
        return v.equals("1") || v.equals("true") || v.equals("yes") || v.equals("on");
    }
}
