package com.example.snowflake;

import java.io.BufferedWriter;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
        String tableName = System.getenv().getOrDefault("SNOWFLAKE_TABLE", "BATCH_INSERT_DEMO");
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

            createTableIfNotExists(connection, tableName);

            Random random = new Random();
            if (putFileMode) {
                int idCounter = 1;
                for (int batchSize = 10000; batchSize <= 1000000; batchSize += 5000) {
                    int startIdThisBatch = idCounter;
                    String fileBase = tableName + "_batch_" + startIdThisBatch + "_" + batchSize + "_"
                            + System.currentTimeMillis() + ".csv";
                    Path csvPath = writeBatchCsv(random, startIdThisBatch, batchSize, fileBase);
                    idCounter += batchSize;

                    String fileUri = csvPath.toUri().toString();
                    long batchStartNs = System.nanoTime();
                    long putStartNs;
                    long putEndNs;
                    long copyStartNs;
                    long copyEndNs;
                    try (Statement st = connection.createStatement()) {
                        String putSql = "PUT '" + fileUri + "' @%" + tableName + " AUTO_COMPRESS=FALSE OVERWRITE=TRUE";
                        putStartNs = System.nanoTime();
                        st.execute(putSql);
                        putEndNs = System.nanoTime();

                        String copySql = "COPY INTO " + tableName + " FROM @%" + tableName + "/" + fileBase +
                                " FILE_FORMAT=(TYPE=CSV FIELD_OPTIONALLY_ENCLOSED_BY='\"' TIMESTAMP_FORMAT='AUTO')";
                        copyStartNs = System.nanoTime();
                        st.execute(copySql);
                        copyEndNs = System.nanoTime();

                        // Clean up staged file to avoid buildup (ignore errors)
                        try {
                            st.execute("REMOVE @%" + tableName + "/" + fileBase);
                        } catch (SQLException ignored) {
                        }
                    } finally {
                        try {
                            Files.deleteIfExists(csvPath);
                        } catch (IOException ignored) {
                        }
                    }

                    long batchEndNs = System.nanoTime();
                    long batchElapsedMs = (batchEndNs - batchStartNs) / 1_000_000L;
                    double copySeconds = Math.max((copyEndNs - copyStartNs) / 1_000_000_000.0, 1e-9);
                    double copyRps = batchSize / copySeconds;
                    System.out
                            .println("PUT_FILE: batch " + batchSize + " rows | total " + batchElapsedMs + " ms | PUT " +
                                    ((putEndNs - putStartNs) / 1_000_000L) + " ms | COPY " +
                                    ((copyEndNs - copyStartNs) / 1_000_000L) + " ms (" + String.format("%.2f", copyRps)
                                    + " rec/s). Total rows: " + (idCounter - 1));
                }
            } else {
                String insertSql = "INSERT INTO " + tableName + " (id, name, amount, created_at) VALUES (?, ?, ?, ?)";
                try (PreparedStatement ps = connection.prepareStatement(insertSql)) {
                    int idCounter = 1;
                    for (int batchSize = 10000; batchSize <= 1000000; batchSize += 5000) {
                        for (int i = 0; i < batchSize; i++) {
                            ps.setInt(1, idCounter);
                            ps.setString(2, randomString(random, 25, 10240));
                            ps.setDouble(3, Math.round((random.nextDouble() * 10000.0) * 100.0) / 100.0);
                            ps.setTimestamp(4, java.sql.Timestamp.from(Instant.now()));
                            ps.addBatch();
                            idCounter++;
                        }
                        long startNs = System.nanoTime();
                        ps.executeBatch();
                        connection.commit();
                        long endNs = System.nanoTime();
                        long elapsedMs = (endNs - startNs) / 1_000_000L;
                        double seconds = Math.max((endNs - startNs) / 1_000_000_000.0, 1e-9);
                        double rps = batchSize / seconds;
                        System.out.println("Inserted batch of " + batchSize + " records in " + elapsedMs +
                                " ms (" + String.format("%.2f", rps) + " rec/s). Total so far: " + (idCounter - 1));
                    }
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

    private static Path writeBatchCsv(Random random, int startId, int batchSize, String fileBase) throws IOException {
        Path tempDir = Files.createTempDirectory("sf_batch_");
        Path csvPath = tempDir.resolve(fileBase);
        DateTimeFormatter tsFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
        try (BufferedWriter writer = Files.newBufferedWriter(csvPath, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            int id = startId;
            for (int i = 0; i < batchSize; i++) {
                String name = randomString(random, 25, 10240);
                double amount = Math.round((random.nextDouble() * 10000.0) * 100.0) / 100.0;
                String createdAt = java.sql.Timestamp.from(Instant.now()).toString();
                // CSV row: id,name,amount,created_at
                writer.write(Integer.toString(id));
                writer.write(',');
                writer.write('"');
                writer.write(name);
                writer.write('"');
                writer.write(',');
                writer.write(Double.toString(amount));
                writer.write(',');
                writer.write(createdAt);
                writer.newLine();
                id++;
            }
        }
        return csvPath;
    }

    private static boolean isTruthy(String value) {
        if (value == null)
            return false;
        String v = value.trim().toLowerCase();
        return v.equals("1") || v.equals("true") || v.equals("yes") || v.equals("on");
    }
}
