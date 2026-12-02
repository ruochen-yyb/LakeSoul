### LakeSoul Flink CDC 整库千表同步指引（含命名规范扩展）

本文档说明如何使用 LakeSoul Flink CDC 实现整库/多表实时入湖，并介绍可配置的 ODS 命名规范扩展参数与常见问题处理。

参考官方文档（Flink 1.17）：
- LakeSoul Flink CDC 整库千表同步入湖：[文档链接](https://lakesoul-io.github.io/zh-Hans/docs/Usage%20Docs/flink-cdc-sync)

## 前置条件
- Flink 集群（1.17）已部署，客户端可执行 `flink run`。
- LakeSoul Flink Jar 已准备（建议使用官方发布版本）。
- Flink 集群 classpath 需包含所需的 CDC Connector 依赖（推荐全部放入以避免类加载错误）：
  - flink-connector-mysql-cdc-2.4.x.jar
  - flink-connector-postgres-cdc-2.4.x.jar
  - flink-connector-oracle-cdc-2.4.x.jar
  - flink-connector-sqlserver-cdc-2.4.x.jar
  - flink-connector-mongodb-cdc-2.4.x.jar
  将上述 jar 置于 `$FLINK_HOME/lib/`，并重启集群。

## LakeSoul 元数据库环境变量（必须）
Session 模式提交作业时需在 Client 环境也导出以下变量（JM/TM 也需配置）：

```bash
export LAKESOUL_PG_DRIVER=com.lakesoul.shaded.org.postgresql.Driver
export LAKESOUL_PG_URL=jdbc:postgresql://<meta_host>:5432/<meta_db>?stringtype=unspecified
export LAKESOUL_PG_USERNAME=<meta_user>
export LAKESOUL_PG_PASSWORD=<meta_pass>
```

## 命名规范扩展（仅 ODS 层，通用化配置）
- 目标：CDC 作业仅负责 ODS 层；允许自定义命名空间与表名模板。
- 占位符：
  - `{db}`：MySQL 为 catalog（库名），Postgres/Oracle 为 schema，MongoDB 为 database
  - `{table}`：源表名
- 参数：
  - `--naming.enable true|false`：启用命名扩展
  - `--naming.target_namespace <命名空间>`：如 `ods`、`ods123`、`ods_new`
  - `--naming.table_format <模板>`：如 `ods_{db}_plantA_{table}`（可内联厂区名等）
  - `--naming.case preserve|lower|upper`：表名大小写处理（默认 `preserve`）

生成路径：`{warehouse_path}/{target_namespace}/{render(table_format)}`。

示例：
- 源端：`ventilation.FanEquipment`（Postgres schema=ventilation 或 MySQL db=ventilation）
- 参数：`--naming.enable true --naming.target_namespace ods_new --naming.table_format ods_{db}_plantA_{table}`
- 结果：写入 `.../ods_new/ods_ventilation_plantA_FanEquipment`。

## 运行示例（PostgreSQL，多表）

```bash
flink run -c org.apache.flink.lakesoul.entry.JdbcCDC $LAKESOUL_FLINK_JAR \
  --source_db.db_type "postgres" \
  --source_db.host "<host>" \
  --source_db.port 5432 \
  --source_db.db_name "<database>" \
  --source_db.user "<user>" \
  --source_db.password "<pass>" \
  --source_db.schemaList "public" \
  --source_db.schema_tables "public.tbl_a,public.tbl_b" \
  --source_db.slot_name flinkcdc \
  --pluginName "pgoutput" \
  --source.parallelism 4 \
  --sink.parallelism 4 \
  --job.checkpoint_interval 60000 \
  --warehouse_path s3://<bucket>/lakesoul/flink/data \
  --flink.checkpoint s3://<bucket>/lakesoul/flink/checkpoints \
  --flink.savepoint  s3://<bucket>/lakesoul/flink/savepoints \
  --naming.enable true \
  --naming.target_namespace ods_new \
  --naming.table_format ods_{db}_plantA_{table} \
  --naming.case preserve
```

## Postgres 整库/整 schema 模式（新增）

- **目标**：对于 Postgres 源端，支持仅指定库名与 `schemaList`，无需逐一维护 `schema_tables`，由作业在启动时自动发现 schema 下所有用户表并同步入湖。
- **关键参数**：
  - `--source_db.capture_all_tables true|false`：是否开启整库/整 schema 表自动发现（目前仅对 `postgres` 生效），默认 `false`。
  - `--source_db.schemaList "<schema1,schema2,...>"`：指定需要同步的 schema 列表（整库模式下为必填）。
  - `--source_db.schema_tables`：在 `capture_all_tables=false` 时仍然生效，用于显式白名单；在 `capture_all_tables=true` 时会被忽略。

### 示例：Postgres 整库（按 schemaList 捕获全部表）

```bash
flink run -c org.apache.flink.lakesoul.entry.JdbcCDC $LAKESOUL_FLINK_JAR \
  --source_db.db_type "postgres" \
  --source_db.host "<host>" \
  --source_db.port 5432 \
  --source_db.db_name "<database>" \
  --source_db.user "<user>" \
  --source_db.password "<pass>" \
  --source_db.schemaList "public,dim" \
  --source_db.capture_all_tables true \
  --source_db.slot_name flinkcdc \
  --pluginName "pgoutput" \
  --source.parallelism 4 \
  --sink.parallelism 4 \
  --job.checkpoint_interval 60000 \
  --warehouse_path s3://<bucket>/lakesoul/flink/data \
  --flink.checkpoint s3://<bucket>/lakesoul/flink/checkpoints \
  --flink.savepoint  s3://<bucket>/lakesoul/flink/savepoints \
  --naming.enable true \
  --naming.target_namespace ods_new \
  --naming.table_format ods_{db}_plantA_{table} \
  --naming.case preserve
```

### 行为说明（Postgres）

- 当 `--source_db.db_type=postgres` 且：
  - `--source_db.capture_all_tables=true` 时：
    - 作业启动前会基于 `schemaList` 使用 JDBC 查询 `information_schema.tables`；
    - 自动发现所有 `BASE TABLE` 类型的表，组装为 `schema.table` 形式的列表传入 CDC Source；
    - 若未发现任何表，将以明确异常失败，提示检查 `schemaList` 与库内元数据。
  - `--source_db.capture_all_tables=false`（默认）时：
    - 保持原有行为：必须显式提供 `--source_db.schema_tables "schema.tbl_a,schema.tbl_b,..."`；
    - 若缺失或为空，将抛出异常，提示用户补齐参数或开启整库模式。
- 对 Oracle / SQLServer / MongoDB 行为不变，仍按原有 `schema_tables` 或 `collectionList` 机制工作。

## MySQL 示例（整库）：

```bash
flink run -c org.apache.flink.lakesoul.entry.JdbcCDC $LAKESOUL_FLINK_JAR \
  --source_db.db_type "mysql" \
  --source_db.host "<host>" \
  --source_db.port 3306 \
  --source_db.db_name "<database>" \
  --source_db.user "<user>" \
  --source_db.password "<pass>" \
  --source.parallelism 4 \
  --sink.parallelism 4 \
  --job.checkpoint_interval 60000 \
  --warehouse_path s3://<bucket>/lakesoul/flink/data \
  --flink.checkpoint s3://<bucket>/lakesoul/flink/checkpoints \
  --flink.savepoint  s3://<bucket>/lakesoul/flink/savepoints \
  --naming.enable true \
  --naming.target_namespace ods \
  --naming.table_format ods_{db}_plantB_{table} \
  --naming.case preserve
```

## MySQL 无主键表与异常类型兜底（JdbcCDC mysql 分支）

- 无主键表：自动选择 NOT NULL 分片键列（Flink CDC 增量快照要求），目标表以 `uzs_id`（随机 UUID）作主键；追加式语义（update 追加新行、delete 丢弃），下游按 `__sort_filed__` 取最新。
- 选不到分片键列或源表已有 `uzs_id` 列的无主键表会被排除并 WARN。
- `DECIMAL/NUMERIC`、空间类型（WKB 的 Base64）、未知类型一律落 STRING，不再中断作业；详见 `lakesoul-flink/README.md`。

## 常见问题与排查
- 启动或快照阶段报 `'scan.incremental.snapshot.chunk.key-column' must be set when the table doesn't have primary keys`：
  - 原因：Flink CDC 3.x 增量快照对无主键表要求显式分片键列。
  - 处理：`JdbcCDC` 已自动为无主键表选择 NOT NULL 分片键列；若日志出现 `MySQL tables without primary key are excluded from CDC`，说明该表没有可用 NOT NULL 列（或已有 `uzs_id` 列），需为源表加 NOT NULL 列/主键，或从 `--source_db.include_tables` 中移除。

- 无主键表源端 DELETE 后目标表数据未减少：
  - 原因：无主键表采用追加式语义，没有稳定 key 可供删除，delete 事件被丢弃并限频 WARN。
  - 处理：下游按 `__sort_filed__` 取每行最新版本；需要删除语义请为源表加主键。

- 提交时报 `Change of primary key column of table ... is forbidden`：
  - 原因：目标 LakeSoul 表已存在且主键集合与本次不同（例如早期由官方链路为无主键表建的非 hash 表）。
  - 处理：删除目标表后重建，或改用新的 `--naming.target_namespace`。

- 启动时报 `NoClassDefFoundError`（如 `OracleSourceBuilder`）：
  - 原因：`JdbcCDC` 对各 CDC connector 有编译期引用；若 `$FLINK_HOME/lib` 缺少任一 connector jar，JVM 类加载可能失败。
  - 处理：将所需 CDC connector jar 放入 `$FLINK_HOME/lib` 并重启集群。

- 作业初始化失败，Checkpoint Storage 创建失败（S3 SAX Parser 相关）：
  - 报错示例：`SAXNotSupportedException` / `oracle.xml.parser.v2.SAXParser` / `Couldn't initialize a SAX driver`
  - 原因：类路径存在 Oracle XML 解析器（如 `xmlparserv2.jar`）覆盖 JDK 解析器，AWS SDK 解析 S3 XML 失败。
  - 处理：删除 `$FLINK_HOME/lib` 中的 Oracle XML 解析相关 jar；或在 `flink-conf.yaml` 指定 JDK SAX 工厂：
    - `env.java.opts: -Djavax.xml.parsers.SAXParserFactory=com.sun.org.apache.xerces.internal.jaxp.SAXParserFactoryImpl`
  - 重启 Flink 后重试。

- Session 模式环境变量未生效：
  - `flink run` 作为 Client 不读取 JM/TM 环境变量，需在提交端也 `export LAKESOUL_PG_*`。

## 参数速查
- 源端：`--source_db.*`（类型、地址、库/Schema、表、用户密码等）
- Flink：`--source.parallelism`、`--sink.parallelism`、`--job.checkpoint_interval`、`--flink.checkpoint`、`--flink.savepoint`
- LakeSoul：`--warehouse_path`、元数据库环境变量 `LAKESOUL_PG_*`
- 命名扩展（ODS）：`--naming.enable`、`--naming.target_namespace`、`--naming.table_format`、`--naming.case`

## 说明
- CDC 作业仅负责 ODS 层落湖；DWD/DWS/ADS 建议由下游作业按同一命名规范生成。
- 命名扩展在反序列化阶段生效，保持 Exactly Once 语义。


