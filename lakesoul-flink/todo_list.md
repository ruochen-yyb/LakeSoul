- [x] 1. 确认参数与行为：白名单/黑名单的参数名、分隔符、优先级（白名单优先，且支持“白名单-黑名单”差集）
- [x] 2. 新增配置项：增加 `source_db.include_tables`（逗号分隔、非正则、表名或 db.table）
- [x] 3. 修改 `MysqlCdc` 同步逻辑：
  - 读取 include/exclude 参数
  - 白名单：仅同步指定表（可再排除黑名单）
  - 仅黑名单：通过 JDBC 枚举库内所有表后做差集，生成显式 tableList（不使用 `db.*`）
- [x] 4. 更新根目录 `README.md`：补充新增参数的使用方式与示例（千表同步场景）

- [x] 5. 确认新参数与行为：入湖命名规范（沿用现有 `naming.*`，保持统一）
  - 目标入湖库名：`--naming.target_namespace`
  - 表名前缀：`--naming.table_format "prefix_{table}"`
  - `--naming.enable`：可选；若仅配置了 `naming.target_namespace` / `naming.table_format`，则自动启用

- [x] 6. 修改 `MysqlCdc`：接入并生效 `naming.*`
  - 读取并写入 `conf`：`naming.enable / naming.target_namespace / naming.table_format / naming.case`
  - `BinaryDebeziumDeserializationSchema` 使用带 `conf` 的构造方法，确保命名规则生效
  - `importOrSyncLakeSoulNamespace` 使用最终的 target namespace（否则会创建到 source namespace）

- [x] 7. 更新根目录 `README.md`：补充 `naming.*` 的使用方式与示例（目标库名 + 表前缀）

---

## 8. 合并 MysqlCdc 逻辑进入 JdbcCDC（后续仅使用 JdbcCDC）

- [x] 8.1 对比差异（MysqlCdc vs JdbcCDC#mysqlCdc）
  - 捕获表范围：MysqlCdc 使用显式 `tableList(db.table...)` 且支持 `include/exclude`；JdbcCDC 目前为 `dbName + ".*"` 且不支持过滤
  - 千表同步：MysqlCdc 启动时 JDBC 枚举 base tables（仅表名），JdbcCDC 当前不枚举
  - 内部表过滤：MysqlCdc 默认排除 `sys_config`
  - 命名规则：MysqlCdc 支持 `naming.*` 自动启用；JdbcCDC 仅显式设置 `naming.enable` 才生效
  - namespace 同步：需要确保以最终 target namespace 同步（而非源库名）

- [x] 8.2 合并落地（JdbcCDC mysql 分支）
  - [x] 解析 mysql 的 `source_db.include_tables / source_db.exclude_tables` 写入 `conf`
  - [x] 构造显式捕获表清单（优先白名单；否则枚举全库 base tables；应用黑名单；默认排除 `sys_config`）
  - [x] `MySqlSourceBuilder.tableList(...)` 使用显式数组（不再用 `db.*`）
  - [x] `naming.*` 自动启用逻辑合并进 `JdbcCDC.main`
  - [x] namespace 同步使用最终 target namespace

- [x] 8.3 兼容与收敛
  - [x] 保留 `MysqlCdc` 入口类：加 `@Deprecated`，README 不再引用

- [x] 8.4 文档更新
  - [x] `README.md`：示例入口统一为 `org.apache.flink.lakesoul.entry.JdbcCDC --source_db.db_type mysql`

## 9. 确认

- [x] 9. 已确认：落地合并；保留 `MysqlCdc`，标注弃用

---

## 10. 行为确认：mysql 默认排除 sys_config

- [x] 10.1 确认：保持当前行为：`sys_config` 永远从捕获表集合中排除（即使显式写进 include_tables 也不生效）
- [ ] 10.2 备选：允许 include_tables 显式覆盖（仅当 include_tables 包含 sys_config 时才捕获）【不采用】
- [ ] 10.3 备选：新增开关（例如 `source_db.exclude_internal_tables`，默认 true）【不采用】

---

## 11. 补充文档：JdbcCDC MongoDB CDC 运行示例

- [x] 11.1 基于 `JdbcCDC#mongoCdc` 确认必须参数与默认行为（`db_type/db_name/host/schema_tables/batchSize` 等）
- [x] 11.2 产出一条可直接运行的 `flink run -c org.apache.flink.lakesoul.entry.JdbcCDC ...` 示例命令（含 checkpoint、并行度、warehouse_path）
- [x] 11.3 更新根目录 `README.md`：新增 “MongoDB CDC 多表同步” 小节与示例

---

## 12. MySQL CDC 目标表字段名强制小写

- [x] 12.1 分析：字段名实际由 `BinarySourceRecord` / `LakeSoulRecordConvert` 生成，`JdbcCDC` 仅负责透传配置与建链路
- [x] 12.2 确认方案：不新增参数；仅针对 MySQL CDC，将目标表字段名与主键名统一转小写
- [x] 12.3 修改代码：`LakeSoulRecordConvert` 下沉字段名小写逻辑，覆盖顶层与嵌套字段 schema
- [x] 12.4 修改代码：`BinarySourceRecord` 中 MySQL CDC 主键字段名同步转小写，保证与 `RowType` 一致
- [x] 12.5 执行快速静态检查：仅检查本次改动文件的诊断

---

## 13. JdbcCDC（mysql）无主键表 uzs_id 兜底 + 异常类型 STRING 兜底

- [x] 13.1 无主键表快照分片键：启动时查询 `information_schema`（`key_column_usage` 判主键、`columns` 取候选），为每张无主键表选 NOT NULL 列作 `scan.incremental.snapshot.chunk.key-column`（`MySqlSourceBuilder.chunkKeyColumn`）；选不到或源表已有 `uzs_id` 的表排除并 WARN
- [x] 13.2 `BinarySourceRecord`：`keySchema == null`（无主键表）不再 NPE，`primaryKeys = [uzs_id]`；delete 事件丢弃并限频 WARN
- [x] 13.3 `LakeSoulRecordConvert`：`toFlinkRowType / convert / toLakeSoulDataType` 新增 `uzsIdFallback` 重载，字段 0 注入 `uzs_id VARCHAR NOT NULL`（随机 UUID）；无主键表 update 只取 after 作 insert 追加
- [x] 13.4 类型兜底（映射层）：`DECIMAL/NUMERIC`（含 bigint unsigned）、`geometry/point`、`VariableScaleDecimal`、未知基础/逻辑类型一律 `VARCHAR`；BYTES/Point length 参数缺失保护；`convertToLogical` 永不返回 null / 抛异常
- [x] 13.5 类型兜底（写入层）：按映射后的目标类型决策，VARCHAR 兜底列统一文本化（DECIMAL `toPlainString`、二进制/空间 WKB Base64）；`writeDecimal` 溢出置 null + WARN
- [x] 13.6 单测：`LakeSoulRecordConvertTest`（类型兜底 + uzs_id）、`BinarySourceRecordTest`（无 key schema）、`JdbcCDCTest`（分片键选择），纯 JVM 不依赖集群/原生库
- [x] 13.7 文档：`README.md` 新增小节；根目录 `Flink-CDC-整库千表同步.md` 新增行为说明与 FAQ
