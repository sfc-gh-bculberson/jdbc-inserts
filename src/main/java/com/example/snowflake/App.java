package com.example.snowflake;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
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
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPOutputStream;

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
            String stageName = null;
            if (putFileMode) {
                createTableIfNotExists(connection, putTable);
                stageName = "TMP_STAGE_" + System.currentTimeMillis();
                try (Statement st = connection.createStatement()) {
                    st.execute("CREATE TEMPORARY STAGE " + stageName);
                }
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

                    // PUT/COPY using same records with 32MB chunked uploads to a temporary stage
                    if (putFileMode) {
                        String prefix = putTable + "_batch_" + idCounter + "_" + batchSize + "_"
                                + System.currentTimeMillis();
                        List<Path> chunkFiles = writeBatchCsvChunked(records, prefix);
                        long uploadStartNs = System.nanoTime();
                        try (Statement st = connection.createStatement()) {
                            for (Path p : chunkFiles) {
                                String putSql = "PUT '" + p.toUri() + "' @" + stageName +
                                        " AUTO_COMPRESS=FALSE OVERWRITE=TRUE";
                                st.execute(putSql);
                                try {
                                    Files.deleteIfExists(p);
                                } catch (IOException ignored) {
                                }
                            }
                        }
                        long uploadEndNs = System.nanoTime();

                        String pattern = ".*" + prefix + ".*\\.csv\\.gz";
                        long copyStartNs = System.nanoTime();
                        try (Statement st = connection.createStatement()) {
                            String copySql = "COPY INTO " + putTable + " FROM @" + stageName +
                                    " PATTERN='" + pattern
                                    + "' FILE_FORMAT=(TYPE=CSV COMPRESSION=GZIP FIELD_OPTIONALLY_ENCLOSED_BY='\\\"' TIMESTAMP_FORMAT='AUTO')";
                            st.execute(copySql);
                        }
                        long copyEndNs = System.nanoTime();

                        long uploadMs = (uploadEndNs - uploadStartNs) / 1_000_000L;
                        long copyMs = (copyEndNs - copyStartNs) / 1_000_000L;
                        double copySeconds = Math.max((copyEndNs - copyStartNs) / 1_000_000_000.0, 1e-9);
                        double copyRps = batchSize / copySeconds;
                        System.out.println(
                                "PUT/COPY: rows=" + batchSize +
                                        " | rec/s=" + String.format("%.2f", copyRps) +
                                        " | elapsed_ms=" + copyMs +
                                        " | put_ms=" + uploadMs +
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
        try (GZIPOutputStream gos = new GZIPOutputStream(Files.newOutputStream(csvPath, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING));
                BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(gos, StandardCharsets.UTF_8))) {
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

    private static List<Path> writeBatchCsvChunked(List<Record> records, String prefix) throws IOException {
        final long CHUNK_SIZE_BYTES = 32L * 1024L * 1024L; // 32MB
        Path tempDir = Files.createTempDirectory("sf_batch_");
        List<Path> files = new ArrayList<>();

        CountingOutputStream countingOut = null;
        GZIPOutputStream gz = null;
        BufferedWriter writer = null;
        int part = 1;

        try {
            for (int i = 0; i < records.size(); i++) {
                if (writer == null) {
                    String name = prefix + String.format("_part%03d.csv.gz", part);
                    Path path = tempDir.resolve(name);
                    countingOut = new CountingOutputStream(Files.newOutputStream(path, StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING));
                    gz = new GZIPOutputStream(countingOut);
                    writer = new BufferedWriter(new OutputStreamWriter(gz, StandardCharsets.UTF_8));
                    files.add(path);
                    part++;
                }

                Record r = records.get(i);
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

                if (countingOut.getByteCount() >= CHUNK_SIZE_BYTES) {
                    // close current file fully so it can be uploaded
                    writer.flush();
                    gz.finish();
                    gz.close();
                    countingOut.close();
                    writer = null;
                    gz = null;
                    countingOut = null;
                }
            }
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (IOException ignored) {
                }
            }
        }
        return files;
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private long byteCount = 0L;

        CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            byteCount++;
        }

        @Override
        public void write(byte[] b) throws IOException {
            delegate.write(b);
            byteCount += b.length;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            byteCount += len;
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        long getByteCount() {
            return byteCount;
        }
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
