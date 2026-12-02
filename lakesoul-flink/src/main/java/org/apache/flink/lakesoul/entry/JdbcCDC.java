// SPDX-FileCopyrightText: 2023 LakeSoul Contributors
//
// SPDX-License-Identifier: Apache-2.0
package org.apache.flink.lakesoul.entry;

import com.dmetasoul.lakesoul.meta.external.NameSpaceManager;
import com.dmetasoul.lakesoul.meta.external.mysql.MysqlDBManager;
import com.ververica.cdc.connectors.base.options.StartupOptions;
import com.ververica.cdc.connectors.base.source.jdbc.JdbcIncrementalSource;
import com.ververica.cdc.connectors.mysql.source.MySqlSource;
import com.ververica.cdc.connectors.mysql.source.MySqlSourceBuilder;
import com.ververica.cdc.connectors.oracle.source.OracleSourceBuilder;
import com.ververica.cdc.connectors.postgres.source.PostgresSourceBuilder;
import com.ververica.cdc.connectors.mongodb.source.MongoDBSource;

import org.apache.flink.api.common.restartstrategy.RestartStrategies;
import org.apache.flink.api.common.time.Time;
import com.ververica.cdc.connectors.sqlserver.source.SqlServerSourceBuilder;
import org.apache.flink.api.java.utils.ParameterTool;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.lakesoul.sink.LakeSoulMultiTableSinkStreamBuilder;
import org.apache.flink.lakesoul.tool.LakeSoulSinkOptions;
import org.apache.flink.lakesoul.types.BinaryDebeziumDeserializationSchema;
import org.apache.flink.lakesoul.types.BinarySourceRecord;
import org.apache.flink.lakesoul.types.BinarySourceRecordSerializer;
import org.apache.flink.lakesoul.types.LakeSoulRecordConvert;
import org.apache.flink.streaming.api.CheckpointingMode;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.DataStreamSink;
import org.apache.flink.streaming.api.datastream.DataStreamSource;
import org.apache.flink.streaming.api.environment.CheckpointConfig;
import org.apache.flink.streaming.api.environment.ExecutionCheckpointingOptions;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.catalog.ObjectPath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.apache.flink.lakesoul.tool.JobOptions.*;
import static org.apache.flink.lakesoul.tool.LakeSoulDDLSinkOptions.*;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.BUCKET_PARALLELISM;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.SERVER_TIME_ZONE;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.SOURCE_PARALLELISM;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.WAREHOUSE_PATH;

public class JdbcCDC {
    private static final Logger LOG = LoggerFactory.getLogger(JdbcCDC.class);

    /**
     * 无主键表快照分片键优先类型白名单：可做 MIN/MAX 范围比较、切分友好（数值/时间/定长字符串）。
     */
    private static final Set<String> CHUNK_KEY_PREFERRED_TYPES = new HashSet<>(Arrays.asList(
            "tinyint", "smallint", "mediumint", "int", "integer", "bigint",
            "decimal", "numeric", "float", "double", "real",
            "date", "datetime", "timestamp", "time", "year",
            "char", "varchar"));

    /**
     * 不能作分片键的类型：JSON/空间类型无法稳定做范围比较，bit/binary/blob 值不适合切分。
     */
    private static final Set<String> CHUNK_KEY_FORBIDDEN_TYPES = new HashSet<>(Arrays.asList(
            "json", "geometry", "point", "linestring", "polygon", "multipoint", "multilinestring",
            "multipolygon", "geometrycollection",
            "bit", "binary", "varbinary", "tinyblob", "blob", "mediumblob", "longblob"));

    private static String host;
    private static String dbName;
    private static String userName;
    private static String passWord;
    private static int port;
    private static int splitSize;
    private static String slotName;
    private static String[] schemaList;
    private static String[] tableList;
    private static String serverTimezone;
    private static String pluginName;
    private static int batchSize;

    public static void main(String[] args) throws Exception {
        ParameterTool parameter = ParameterTool.fromArgs(args);
        String dbType = parameter.get(SOURCE_DB_TYPE.key(), SOURCE_DB_TYPE.defaultValue());
        dbName = parameter.get(SOURCE_DB_DB_NAME.key());
        userName = parameter.get(SOURCE_DB_USER.key());
        passWord = parameter.get(SOURCE_DB_PASSWORD.key());
        host = parameter.get(SOURCE_DB_HOST.key());
        port = parameter.getInt(SOURCE_DB_PORT.key(), MysqlDBManager.DEFAULT_MYSQL_PORT);
        // Postgres / Oracle 场景公共参数解析
        if (dbType.equalsIgnoreCase("oracle") || dbType.equalsIgnoreCase("postgres")) {
            schemaList = parameter.get(SOURCE_DB_SCHEMA_LIST.key()).split(",");
            splitSize = parameter.getInt(SOURCE_DB_SPLIT_SIZE.key(), SOURCE_DB_SPLIT_SIZE.defaultValue());
        }
        // Postgres 整库/整 schema 捕获模式与兼容行为
        if (dbType.equalsIgnoreCase("postgres")) {
            // 是否开启整库/整 schema 表自动发现功能
            boolean captureAllTables = parameter.getBoolean(
                    LakeSoulSinkOptions.SOURCE_DB_CAPTURE_ALL_TABLES.key(),
                    LakeSoulSinkOptions.SOURCE_DB_CAPTURE_ALL_TABLES.defaultValue());
            if (captureAllTables) {
                // 开启整库模式：基于 schemaList 从 Postgres 元数据发现所有用户表
                tableList = discoverAllTablesFromPostgres();
            } else {
                // 兼容旧行为：仍然要求显式提供 schema_tables 白名单
                String rawTables = parameter.get(SOURCE_DB_SCHEMA_TABLES.key(), "").trim();
                if (rawTables.isEmpty()) {
                    throw new IllegalArgumentException(
                            "Postgres CDC requires either non-empty --source_db.schema_tables "
                                    + "or enabling --source_db.capture_all_tables=true");
                }
                String[] tables = rawTables.split(",");
                tableList = new String[tables.length];
                for (int i = 0; i < tables.length; i++) {
                    tableList[i] = tables[i].toUpperCase();
                }
            }
        }
        // Oracle 仍然采用 schema_tables 白名单模式
        if (dbType.equalsIgnoreCase("oracle")) {
            String rawTables = parameter.get(SOURCE_DB_SCHEMA_TABLES.key(), "").trim();
            if (rawTables.isEmpty()) {
                throw new IllegalArgumentException(
                        "Oracle CDC requires non-empty --source_db.schema_tables configuration.");
            }
            String[] tables = rawTables.split(",");
            tableList = new String[tables.length];
            for (int i = 0; i < tables.length; i++) {
                tableList[i] = tables[i].toUpperCase();
            }
        }
        if (dbType.equalsIgnoreCase("sqlserver")) {
            tableList = parameter.get(SOURCE_DB_SCHEMA_TABLES.key()).split(",");
        }
        if (dbType.equalsIgnoreCase("mongodb")) {
            batchSize = parameter.getInt(BATCH_SIZE.key(), BATCH_SIZE.defaultValue());
            tableList = parameter.get(SOURCE_DB_SCHEMA_TABLES.key()).split(",");
        }
        pluginName = parameter.get(PLUGIN_NAME.key(), PLUGIN_NAME.defaultValue());
        // flink
        String databasePrefixPath = parameter.get(WAREHOUSE_PATH.key());
        serverTimezone = parameter.get(SERVER_TIME_ZONE.key(), SERVER_TIME_ZONE.defaultValue());
        int sourceParallelism = parameter.getInt(SOURCE_PARALLELISM.key());
        int bucketParallelism = parameter.getInt(BUCKET_PARALLELISM.key());
        int checkpointInterval = parameter.getInt(JOB_CHECKPOINT_INTERVAL.key(),
                JOB_CHECKPOINT_INTERVAL.defaultValue());// mill second

        Configuration conf = new Configuration();
        // parameters for mutil tables ddl sink
        conf.set(SOURCE_DB_DB_NAME, dbName);
        conf.set(SOURCE_DB_USER, userName);
        conf.set(SOURCE_DB_PASSWORD, passWord);
        conf.set(SOURCE_DB_HOST, host);
        conf.set(SOURCE_DB_PORT, port);
        conf.set(WAREHOUSE_PATH, databasePrefixPath);
        conf.set(SERVER_TIME_ZONE, serverTimezone);
        conf.set(SOURCE_DB_TYPE, dbType);
        // mysql include/exclude tables (comma-separated; no regex)
        conf.set(SOURCE_DB_EXCLUDE_TABLES, parameter.get(SOURCE_DB_EXCLUDE_TABLES.key(), ""));
        conf.set(SOURCE_DB_INCLUDE_TABLES, parameter.get(SOURCE_DB_INCLUDE_TABLES.key(), ""));

        // naming rules for target namespace / table name
        // - keep unified option names (naming.*)
        // - if user sets naming.target_namespace or naming.table_format without
        // naming.enable,
        // auto-enable naming to make them effective
        boolean hasNamingEnable = parameter.has(LakeSoulSinkOptions.NAMING_ENABLE.key());
        boolean hasNamingDetails = parameter.has(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE.key())
                || parameter.has(LakeSoulSinkOptions.NAMING_TABLE_FORMAT.key())
                || parameter.has(LakeSoulSinkOptions.NAMING_CASE.key());
        if (hasNamingEnable) {
            conf.set(LakeSoulSinkOptions.NAMING_ENABLE,
                    Boolean.parseBoolean(parameter.get(LakeSoulSinkOptions.NAMING_ENABLE.key())));
        } else if (hasNamingDetails) {
            conf.set(LakeSoulSinkOptions.NAMING_ENABLE, true);
        }
        if (parameter.has(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE.key())) {
            conf.set(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE,
                    parameter.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE.key()));
        }
        if (parameter.has(LakeSoulSinkOptions.NAMING_TABLE_FORMAT.key())) {
            conf.set(LakeSoulSinkOptions.NAMING_TABLE_FORMAT,
                    parameter.get(LakeSoulSinkOptions.NAMING_TABLE_FORMAT.key()));
        }
        if (parameter.has(LakeSoulSinkOptions.NAMING_CASE.key())) {
            conf.set(LakeSoulSinkOptions.NAMING_CASE,
                    parameter.get(LakeSoulSinkOptions.NAMING_CASE.key()));
        }
        // parameters for mutil tables dml sink
        conf.set(LakeSoulSinkOptions.USE_CDC, true);
        conf.set(LakeSoulSinkOptions.isMultiTableSource, true);
        conf.set(LakeSoulSinkOptions.WAREHOUSE_PATH, databasePrefixPath);
        conf.set(LakeSoulSinkOptions.SOURCE_PARALLELISM, sourceParallelism);
        conf.set(LakeSoulSinkOptions.BUCKET_PARALLELISM, bucketParallelism);
        conf.set(LakeSoulSinkOptions.HASH_BUCKET_NUM, bucketParallelism);
        conf.set(ExecutionCheckpointingOptions.ENABLE_CHECKPOINTS_AFTER_TASKS_FINISH, true);
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment(conf);
        env.getConfig().registerTypeWithKryoSerializer(BinarySourceRecord.class, BinarySourceRecordSerializer.class);

        ParameterTool pt = ParameterTool.fromMap(conf.toMap());
        env.getConfig().setGlobalJobParameters(pt);

        env.enableCheckpointing(checkpointInterval);
        env.getCheckpointConfig().setMinPauseBetweenCheckpoints(4023);

        CheckpointingMode checkpointingMode = CheckpointingMode.EXACTLY_ONCE;
        if (parameter.get(JOB_CHECKPOINT_MODE.key(), JOB_CHECKPOINT_MODE.defaultValue()).equals("AT_LEAST_ONCE")) {
            checkpointingMode = CheckpointingMode.AT_LEAST_ONCE;
        }
        env.getCheckpointConfig().setTolerableCheckpointFailureNumber(5);
        env.getCheckpointConfig().setCheckpointingMode(checkpointingMode);
        env.getCheckpointConfig()
                .setExternalizedCheckpointCleanup(
                        CheckpointConfig.ExternalizedCheckpointCleanup.RETAIN_ON_CANCELLATION);

        env.getCheckpointConfig().setCheckpointStorage(parameter.get(FLINK_CHECKPOINT.key()));
        env.setRestartStrategy(RestartStrategies.failureRateRestart(
                3, // max failures per interval
                Time.of(10, TimeUnit.MINUTES), // time interval for measuring failure rate
                Time.of(20, TimeUnit.SECONDS) // delay
        ));
        LakeSoulRecordConvert lakeSoulRecordConvert = new LakeSoulRecordConvert(conf, conf.getString(SERVER_TIME_ZONE));

        if (dbType.equalsIgnoreCase("mysql")) {
            mysqlCdc(lakeSoulRecordConvert, conf, env);
        }
        if (dbType.equalsIgnoreCase("postgres")) {
            slotName = parameter.get(SOURCE_DB_SLOT_NAME.key(), SOURCE_DB_SLOT_NAME.defaultValue());
            postgresCdc(lakeSoulRecordConvert, conf, env);
        }
        if (dbType.equalsIgnoreCase("oracle")) {
            oracleCdc(lakeSoulRecordConvert, conf, env);
        }
        if (dbType.equalsIgnoreCase("sqlserver")) {
            sqlserverCdc(lakeSoulRecordConvert, conf, env);
        }
        if (dbType.equalsIgnoreCase("mongodb")) {
            mongoCdc(lakeSoulRecordConvert, conf, env);
        }

    }

    private static void mysqlCdc(LakeSoulRecordConvert lakeSoulRecordConvert, Configuration conf,
            StreamExecutionEnvironment env) throws Exception {
        // whitelist/blacklist (no regex; comma-separated)
        HashSet<String> excludeTables = parseTableNameSet(conf.getString(SOURCE_DB_EXCLUDE_TABLES));
        HashSet<String> includeTables = parseTableNameSet(conf.getString(SOURCE_DB_INCLUDE_TABLES));
        // Always filter internal tables
        excludeTables.add("sys_config");

        String[] capturedTables = buildCapturedTableList(
                dbName,
                host,
                port,
                userName,
                passWord,
                includeTables,
                excludeTables);

        // 无主键表：Flink CDC 3.x 增量快照对无主键表要求显式指定分片键列（scan.incremental.snapshot.chunk.key-column），
        // 否则快照阶段直接报错。这里自动为每张无主键表选一个 NOT NULL 列做分片键；选不到的表无法快照，
        // 排除并 WARN，避免整库任务因一张表失败。目标端以 uzs_id 作主键（见 BinarySourceRecord/LakeSoulRecordConvert）。
        List<String> excludedNoPkTables = new ArrayList<>();
        Map<String, String> chunkKeyColumns = findNoPkChunkKeyColumns(
                dbName, host, port, userName, passWord,
                tableNamesOf(capturedTables, dbName), excludedNoPkTables);
        if (!excludedNoPkTables.isEmpty()) {
            Set<String> excluded = new HashSet<>(excludedNoPkTables);
            capturedTables = Arrays.stream(capturedTables)
                    .filter(t -> !excluded.contains(tableNameOf(t, dbName)))
                    .toArray(String[]::new);
            LOG.warn("MySQL tables without primary key are excluded from CDC: no usable NOT NULL chunk key column "
                    + "or source table already has uzs_id column. tables={}", excludedNoPkTables);
            if (capturedTables.length == 0) {
                throw new IllegalArgumentException(
                        "No tables to capture after excluding no-primary-key tables without chunk key column: "
                                + excludedNoPkTables);
            }
        }

        MySqlSourceBuilder<BinarySourceRecord> sourceBuilder = MySqlSource.<BinarySourceRecord>builder()
                .hostname(host)
                .port(port)
                .databaseList(dbName) // set captured database
                .tableList(capturedTables) // set captured table (explicit list; no regex from params)
                .serverTimeZone(serverTimezone) // default -- Asia/Shanghai
                // .scanNewlyAddedTableEnabled(true)
                .username(userName)
                .password(passWord);
        for (Map.Entry<String, String> entry : chunkKeyColumns.entrySet()) {
            sourceBuilder.chunkKeyColumn(new ObjectPath(dbName, entry.getKey()), entry.getValue());
            LOG.info("MySQL table without primary key uses chunk key column for incremental snapshot. "
                    + "table={}, chunkKeyColumn={}", entry.getKey(), entry.getValue());
        }
        sourceBuilder.deserializer(new BinaryDebeziumDeserializationSchema(lakeSoulRecordConvert,
                // conf.getString(WAREHOUSE_PATH)));
                conf.getString(WAREHOUSE_PATH), conf));
        Properties jdbcProperties = new Properties();
        jdbcProperties.put("allowPublicKeyRetrieval", "true");
        jdbcProperties.put("useSSL", "false");
        sourceBuilder.jdbcProperties(jdbcProperties);
        MySqlSource<BinarySourceRecord> mySqlSource = sourceBuilder.build();

        NameSpaceManager manager = new NameSpaceManager();
        String targetNamespace = dbName;
        if (conf.getBoolean(LakeSoulSinkOptions.NAMING_ENABLE)
                && conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE) != null
                && !conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE).isEmpty()) {
            targetNamespace = conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE);
        }
        manager.importOrSyncLakeSoulNamespace(targetNamespace);
        LakeSoulMultiTableSinkStreamBuilder.Context context = new LakeSoulMultiTableSinkStreamBuilder.Context();
        context.env = env;
        context.conf = (Configuration) env.getConfiguration();
        LakeSoulMultiTableSinkStreamBuilder builder = new LakeSoulMultiTableSinkStreamBuilder(mySqlSource, context,
                lakeSoulRecordConvert);
        DataStreamSource<BinarySourceRecord> source = builder.buildMultiTableSource("MySQL Source");

        DataStream<BinarySourceRecord> stream = builder.buildHashPartitionedCDCStream(source);
        DataStreamSink<BinarySourceRecord> dmlSink = builder.buildLakeSoulDMLSink(stream);
        env.execute("LakeSoul CDC Sink From MySQL Database " + dbName);

    }

    private static void postgresCdc(LakeSoulRecordConvert lakeSoulRecordConvert, Configuration conf,
            StreamExecutionEnvironment env) throws Exception {
        JdbcIncrementalSource<BinarySourceRecord> pgSource = PostgresSourceBuilder.PostgresIncrementalSource
                .<BinarySourceRecord>builder()
                .hostname(host)
                .schemaList(schemaList)
                .tableList(tableList)
                .database(dbName)
                .port(port)
                .username(userName)
                .password(passWord)
                .decodingPluginName(pluginName)
                .splitSize(splitSize)
                .slotName(slotName)
                .deserializer(new BinaryDebeziumDeserializationSchema(lakeSoulRecordConvert,
                        conf.getString(WAREHOUSE_PATH), conf))
                .build();

        NameSpaceManager manager = new NameSpaceManager();
        if (conf.getBoolean(LakeSoulSinkOptions.NAMING_ENABLE)
                && conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE) != null) {
            manager.importOrSyncLakeSoulNamespace(conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE));
        } else {
            for (String schema : schemaList) {
                manager.importOrSyncLakeSoulNamespace(schema);
            }
        }
        LakeSoulMultiTableSinkStreamBuilder.Context context = new LakeSoulMultiTableSinkStreamBuilder.Context();
        context.env = env;
        context.conf = (Configuration) env.getConfiguration();
        LakeSoulMultiTableSinkStreamBuilder builder = new LakeSoulMultiTableSinkStreamBuilder(pgSource, context,
                lakeSoulRecordConvert);
        DataStreamSource<BinarySourceRecord> source = builder.buildMultiTableSource("Postgres Source");

        DataStream<BinarySourceRecord> stream = builder.buildHashPartitionedCDCStream(source);
        DataStreamSink<BinarySourceRecord> dmlSink = builder.buildLakeSoulDMLSink(stream);
        env.execute("LakeSoul CDC Sink From Postgres Database " + dbName);
    }

    /**
     * 基于当前配置的 Postgres 连接信息与 schemaList，查询 information_schema.tables，
     * 自动发现所有用户表并构造 schema.table 形式的表名列表，用于整库/整 schema 捕获。
     *
     * @return 包含 schema.table 形式的表名数组
     */
    private static String[] discoverAllTablesFromPostgres() {
        // 简单的 JDBC 元数据查询实现，要求 Flink 集群 classpath 中存在 Postgres JDBC Driver。
        String jdbcUrl = String.format("jdbc:postgresql://%s:%d/%s", host, port, dbName);
        String[] schemas = schemaList != null ? schemaList : new String[0];
        if (schemas.length == 0) {
            throw new IllegalArgumentException(
                    "Postgres CDC capture_all_tables is enabled, but source_db.schemaList is empty. "
                            + "Please configure at least one schema, e.g. --source_db.schemaList \"public\"");
        }
        // 构造 schema 过滤条件占位符
        StringBuilder schemaPlaceholders = new StringBuilder();
        for (int i = 0; i < schemas.length; i++) {
            if (i > 0) {
                schemaPlaceholders.append(",");
            }
            schemaPlaceholders.append("?");
        }
        String sql = "SELECT table_schema, table_name "
                + "FROM information_schema.tables "
                + "WHERE table_type = 'BASE TABLE' "
                + "AND table_schema IN (" + schemaPlaceholders + ") "
                + "ORDER BY table_schema, table_name";

        List<String> tables = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection(jdbcUrl, userName, passWord);
                PreparedStatement ps = conn.prepareStatement(sql)) {
            // 绑定 schema 参数
            for (int i = 0; i < schemas.length; i++) {
                ps.setString(i + 1, schemas[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String schema = rs.getString("table_schema");
                    String table = rs.getString("table_name");
                    // CDC 入口内部使用 schema.table 的形式，再在后续逻辑中统一转大写/命名处理
                    tables.add((schema + "." + table).toUpperCase());
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to discover Postgres tables for schemas "
                    + String.join(",", schemas) + " from " + jdbcUrl, e);
        }
        if (tables.isEmpty()) {
            throw new IllegalArgumentException(
                    "No base tables found for Postgres schemas: " + String.join(",", schemas)
                            + ". Please check schemaList configuration and database metadata.");
        }
        return tables.toArray(new String[0]);
    }

    /**
     * Parse comma-separated table identifiers into a set of "table" names (no
     * schema/db),
     * supporting both "table" and "db.table".
     */
    private static HashSet<String> parseTableNameSet(String raw) {
        HashSet<String> set = new HashSet<>();
        if (raw == null) {
            return set;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return set;
        }
        String[] parts = trimmed.split(",");
        for (String p : parts) {
            if (p == null) {
                continue;
            }
            String s = p.trim();
            if (s.isEmpty()) {
                continue;
            }
            int dot = s.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < s.length()) {
                s = s.substring(dot + 1);
            }
            if (!s.isEmpty()) {
                set.add(s);
            }
        }
        return set;
    }

    /**
     * Build the captured table list for MySQL CDC.
     * - If includeTables is non-empty: only capture those tables (minus
     * excludeTables if provided).
     * - Else: enumerate all base tables in the database, then exclude
     * excludeTables.
     *
     * Returned entries are qualified as "db.table".
     */
    private static String[] buildCapturedTableList(
            String dbName,
            String host,
            int port,
            String userName,
            String passWord,
            Set<String> includeTables,
            Set<String> excludeTables) {
        LinkedHashSet<String> finalTables = new LinkedHashSet<>();

        if (includeTables != null && !includeTables.isEmpty()) {
            for (String t : includeTables) {
                if (t == null) {
                    continue;
                }
                String table = t.trim();
                if (table.isEmpty()) {
                    continue;
                }
                if (excludeTables != null && excludeTables.contains(table)) {
                    continue;
                }
                finalTables.add(dbName + "." + table);
            }
        } else {
            List<String> allTables = listAllBaseTables(dbName, host, port, userName, passWord);
            for (String table : allTables) {
                if (excludeTables != null && excludeTables.contains(table)) {
                    continue;
                }
                finalTables.add(dbName + "." + table);
            }
        }

        if (finalTables.isEmpty()) {
            throw new IllegalArgumentException(
                    "No tables to capture after applying include/exclude. "
                            + "include_tables=" + (includeTables == null ? "" : includeTables)
                            + ", exclude_tables=" + (excludeTables == null ? "" : excludeTables));
        }

        return finalTables.toArray(new String[0]);
    }

    // ------------------------------------------------------------------------
    //  无主键表快照分片键自动选择（Flink CDC 3.x：scan.incremental.snapshot.chunk.key-column）
    // ------------------------------------------------------------------------

    /** information_schema.columns 单列元数据（表名、列名、类型、是否可空、序号）。 */
    static final class MySqlColumnMeta {
        final String table;
        final String name;
        final String dataType;
        /** information_schema.columns.is_nullable = 'YES'。 */
        final boolean nullable;
        final int ordinal;

        MySqlColumnMeta(String table, String name, String dataType, boolean nullable, int ordinal) {
            this.table = table;
            this.name = name;
            this.dataType = dataType;
            this.nullable = nullable;
            this.ordinal = ordinal;
        }
    }

    /**
     * 为一张无主键表挑选快照分片键列（入列已按 ordinal 排序）。
     *
     * <p>Flink CDC 增量快照按分片键 MIN/MAX 范围切分，NULL 值不在任何区间内会被静默跳过，因此必须 NOT NULL。
     * 优先白名单类型（数值/时间/定长字符串），其次任意 NOT NULL 且不在禁止列表中的列；都不满足返回 null。</p>
     */
    static String selectChunkKeyColumn(List<MySqlColumnMeta> columns) {
        String fallback = null;
        for (MySqlColumnMeta column : columns) {
            if (column.nullable) {
                continue;
            }
            String type = column.dataType == null ? "" : column.dataType.toLowerCase(Locale.ROOT);
            if (CHUNK_KEY_PREFERRED_TYPES.contains(type)) {
                return column.name;
            }
            if (fallback == null && !CHUNK_KEY_FORBIDDEN_TYPES.contains(type)) {
                fallback = column.name;
            }
        }
        return fallback;
    }

    /**
     * 查询 information_schema，为无主键表挑选快照分片键列。
     *
     * @param capturedTableNames 纳管表名（不含 db 前缀）
     * @param excluded           出参：无主键但选不到可用列、或源表已有 uzs_id 列的表
     * @return key=表名，value=选中的分片键列名
     */
    static Map<String, String> findNoPkChunkKeyColumns(
            String dbName,
            String host,
            int port,
            String userName,
            String passWord,
            List<String> capturedTableNames,
            List<String> excluded) {
        String jdbcUrl = String.format(
                "jdbc:mysql://%s:%d/%s?useSSL=false&allowPublicKeyRetrieval=true",
                host,
                port,
                dbName);
        Set<String> captured = new HashSet<>(capturedTableNames);
        Set<String> pkTables = new HashSet<>();
        Map<String, List<MySqlColumnMeta>> columnsByTable = new LinkedHashMap<>();
        try (Connection conn = DriverManager.getConnection(jdbcUrl, userName, passWord)) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT DISTINCT table_name FROM information_schema.key_column_usage "
                            + "WHERE table_schema = ? AND constraint_name = 'PRIMARY'")) {
                ps.setString(1, dbName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        pkTables.add(rs.getString(1));
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT table_name, column_name, data_type, is_nullable, ordinal_position "
                            + "FROM information_schema.columns WHERE table_schema = ? "
                            + "ORDER BY table_name, ordinal_position")) {
                ps.setString(1, dbName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String table = rs.getString(1);
                        if (!captured.contains(table) || pkTables.contains(table)) {
                            continue;
                        }
                        columnsByTable.computeIfAbsent(table, k -> new ArrayList<>()).add(new MySqlColumnMeta(
                                table, rs.getString(2), rs.getString(3),
                                "YES".equalsIgnoreCase(rs.getString(4)), rs.getInt(5)));
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException(
                    "Failed to inspect MySQL primary keys / columns via JDBC url=" + jdbcUrl, e);
        }

        Map<String, String> result = new LinkedHashMap<>();
        for (String table : capturedTableNames) {
            if (pkTables.contains(table)) {
                continue;
            }
            List<MySqlColumnMeta> columns =
                    columnsByTable.getOrDefault(table, Collections.emptyList());
            boolean hasUzsId = columns.stream().anyMatch(
                    c -> LakeSoulRecordConvert.UZS_ID_COLUMN.equalsIgnoreCase(c.name));
            String chunkKey = hasUzsId ? null : selectChunkKeyColumn(columns);
            if (chunkKey == null) {
                excluded.add(table);
            } else {
                result.put(table, chunkKey);
            }
        }
        return result;
    }

    /** "db.table" 清单 → 纯表名清单。 */
    private static List<String> tableNamesOf(String[] capturedTables, String dbName) {
        List<String> names = new ArrayList<>(capturedTables.length);
        for (String captured : capturedTables) {
            names.add(tableNameOf(captured, dbName));
        }
        return names;
    }

    private static String tableNameOf(String captured, String dbName) {
        String prefix = dbName + ".";
        return captured.startsWith(prefix) ? captured.substring(prefix.length()) : captured;
    }

    /**
     * List all base tables in a MySQL database (table names only; no columns/PKs)
     * for thousand-table scale.
     */
    private static List<String> listAllBaseTables(
            String dbName,
            String host,
            int port,
            String userName,
            String passWord) {
        String jdbcUrl = String.format(
                "jdbc:mysql://%s:%d/%s?useSSL=false&allowPublicKeyRetrieval=true",
                host,
                port,
                dbName);
        List<String> tables = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection(jdbcUrl, userName, passWord)) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getTables(dbName, null, null, new String[] { "TABLE" })) {
                while (rs.next()) {
                    String tableName = rs.getString("TABLE_NAME");
                    if (tableName != null && !tableName.trim().isEmpty()) {
                        tables.add(tableName);
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list MySQL tables via JDBC url=" + jdbcUrl, e);
        }
        if (tables.isEmpty()) {
            throw new IllegalArgumentException(
                    "No base tables found in MySQL database " + dbName + " from " + host + ":" + port);
        }
        return tables;
    }

    private static void oracleCdc(LakeSoulRecordConvert lakeSoulRecordConvert, Configuration conf,
            StreamExecutionEnvironment env) throws Exception {

        Properties debeziumProperties = new Properties();
        debeziumProperties.setProperty("log.mining.strategy", "online_catalog");
        debeziumProperties.setProperty("log.mining.continuous.mine", "true");
        JdbcIncrementalSource<BinarySourceRecord> oracleChangeEventSource = new OracleSourceBuilder()
                .hostname(host)
                .schemaList(schemaList)
                .tableList(tableList)
                .databaseList(dbName)
                .port(port)
                .username(userName)
                .serverTimeZone(serverTimezone)
                .password(passWord)
                .deserializer(new BinaryDebeziumDeserializationSchema(lakeSoulRecordConvert,
                        conf.getString(WAREHOUSE_PATH), conf))
                .includeSchemaChanges(true) // output the schema changes as well
                .startupOptions(StartupOptions.initial())
                .debeziumProperties(debeziumProperties)
                .splitSize(splitSize)
                .build();

        NameSpaceManager manager = new NameSpaceManager();
        if (conf.getBoolean(LakeSoulSinkOptions.NAMING_ENABLE)
                && conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE) != null) {
            manager.importOrSyncLakeSoulNamespace(conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE));
        } else {
            for (String schema : schemaList) {
                manager.importOrSyncLakeSoulNamespace(schema);
            }
        }

        LakeSoulMultiTableSinkStreamBuilder.Context context = new LakeSoulMultiTableSinkStreamBuilder.Context();
        context.env = env;
        context.conf = (Configuration) env.getConfiguration();
        LakeSoulMultiTableSinkStreamBuilder builder = new LakeSoulMultiTableSinkStreamBuilder(oracleChangeEventSource,
                context, lakeSoulRecordConvert);
        DataStreamSource<BinarySourceRecord> source = builder.buildMultiTableSource("Postgres Source");

        DataStream<BinarySourceRecord> stream = builder.buildHashPartitionedCDCStream(source);
        DataStreamSink<BinarySourceRecord> dmlSink = builder.buildLakeSoulDMLSink(stream);
        env.execute("LakeSoul CDC Sink From Oracle Database " + dbName);
    }

    public static void sqlserverCdc(LakeSoulRecordConvert lakeSoulRecordConvert, Configuration conf,
            StreamExecutionEnvironment env) throws Exception {
        SqlServerSourceBuilder.SqlServerIncrementalSource<String> sqlServerSource = new SqlServerSourceBuilder()
                .hostname(host)
                .port(port)
                .databaseList(dbName)
                .tableList(tableList)
                .username(userName)
                .password(passWord)
                .deserializer(new BinaryDebeziumDeserializationSchema(lakeSoulRecordConvert,
                        conf.getString(WAREHOUSE_PATH), conf))
                .startupOptions(StartupOptions.initial())
                .build();
        NameSpaceManager manager = new NameSpaceManager();
        if (conf.getBoolean(LakeSoulSinkOptions.NAMING_ENABLE)
                && conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE) != null) {
            manager.importOrSyncLakeSoulNamespace(conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE));
        } else {
            manager.importOrSyncLakeSoulNamespace(dbName);
        }
        LakeSoulMultiTableSinkStreamBuilder.Context context = new LakeSoulMultiTableSinkStreamBuilder.Context();
        context.env = env;
        context.conf = (Configuration) env.getConfiguration();
        LakeSoulMultiTableSinkStreamBuilder builder = new LakeSoulMultiTableSinkStreamBuilder(sqlServerSource, context,
                lakeSoulRecordConvert);
        DataStreamSource<BinarySourceRecord> source = builder.buildMultiTableSource("Sqlserver Source");

        DataStream<BinarySourceRecord> stream = builder.buildHashPartitionedCDCStream(source);
        DataStreamSink<BinarySourceRecord> dmlSink = builder.buildLakeSoulDMLSink(stream);
        env.execute("LakeSoul CDC Sink From sqlserver Database " + dbName);
    }

    private static void mongoCdc(LakeSoulRecordConvert lakeSoulRecordConvert, Configuration conf,
            StreamExecutionEnvironment env) throws Exception {
        MongoDBSource<BinarySourceRecord> mongoSource = MongoDBSource.<BinarySourceRecord>builder()
                .hosts(host)
                .databaseList(dbName)
                .collectionList(tableList)
                .startupOptions(StartupOptions.initial())
                .scanFullChangelog(true)
                .batchSize(batchSize)
                .username(userName)
                .password(passWord)
                .deserializer(new BinaryDebeziumDeserializationSchema(lakeSoulRecordConvert,
                        conf.getString(WAREHOUSE_PATH), conf))
                .build();
        NameSpaceManager manager = new NameSpaceManager();
        if (conf.getBoolean(LakeSoulSinkOptions.NAMING_ENABLE)
                && conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE) != null) {
            manager.importOrSyncLakeSoulNamespace(conf.get(LakeSoulSinkOptions.NAMING_TARGET_NAMESPACE));
        } else {
            manager.importOrSyncLakeSoulNamespace(dbName);
        }
        LakeSoulMultiTableSinkStreamBuilder.Context context = new LakeSoulMultiTableSinkStreamBuilder.Context();
        context.env = env;
        context.conf = (Configuration) env.getConfiguration();
        LakeSoulMultiTableSinkStreamBuilder builder = new LakeSoulMultiTableSinkStreamBuilder(mongoSource, context,
                lakeSoulRecordConvert);
        DataStreamSource<BinarySourceRecord> source = builder.buildMultiTableSource("mongodb Source");

        DataStream<BinarySourceRecord> stream = builder.buildHashPartitionedCDCStream(source);
        DataStreamSink<BinarySourceRecord> dmlSink = builder.buildLakeSoulDMLSink(stream);
        env.execute("LakeSoul CDC Sink From mongo Database " + dbName);

    }
}