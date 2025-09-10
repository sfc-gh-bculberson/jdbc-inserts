package com.example.snowflake;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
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
}
