// SPDX-FileCopyrightText: 2023 LakeSoul Contributors
//
// SPDX-License-Identifier: Apache-2.0

package org.apache.flink.lakesoul.types;

import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Field;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Schema;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.SchemaAndValue;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Struct;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.source.SourceRecord;
import io.debezium.data.Envelope;
import org.apache.commons.lang3.StringUtils;
import org.apache.flink.core.fs.Path;
import org.apache.flink.lakesoul.tool.FlinkUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

public class BinarySourceRecord {

    private static final Logger LOG = LoggerFactory.getLogger(BinarySourceRecord.class);

    /** 无主键表 delete 事件丢弃的限频 WARN：上次告警时间戳与累计丢弃数。 */
    private static final AtomicLong NO_PK_DELETE_WARN_TS = new AtomicLong(0L);
    private static final AtomicLong NO_PK_DELETE_DROPPED = new AtomicLong(0L);

    private final String topic;

    private final List<String> primaryKeys;

    private final TableId tableId;

    private String tableLocation;

    private final List<String> partitionKeys;

    private final boolean isDDLRecord;

    private final LakeSoulRowDataWrapper data;

    private final String sourceRecordValue;

    public BinarySourceRecord(String topic, List<String> primaryKeys, TableId tableId, String tableLocation,
                              List<String> partitionKeys, boolean isDDLRecord, LakeSoulRowDataWrapper data,
                              String sourceRecordValue) {
        this.topic = topic;
        this.primaryKeys = primaryKeys;
        this.tableId = tableId;
        this.tableLocation = tableLocation;
        this.partitionKeys = partitionKeys;
        this.isDDLRecord = isDDLRecord;
        this.data = data;
        this.sourceRecordValue = sourceRecordValue;
    }

    public BinarySourceRecord(String topic, List<String> primaryKeys,
                              List<String> partitionKeys,
                              LakeSoulRowDataWrapper data,
                              String sourceRecordValue,
                              TableId tableId,
                              boolean isDDL) {
        this.topic = topic;
        this.primaryKeys = primaryKeys;
        this.partitionKeys = partitionKeys;
        this.data = data;
        this.sourceRecordValue = sourceRecordValue;
        this.tableId = tableId;
        this.isDDLRecord = isDDL;
    }

    public static BinarySourceRecord fromMysqlSourceRecord(SourceRecord sourceRecord,
                                                           LakeSoulRecordConvert convert,
                                                           String basePath) throws Exception {
                return fromMysqlSourceRecord(sourceRecord, convert, basePath, false, null, null, "preserve", "mysql");
    }

    public static BinarySourceRecord fromMysqlSourceRecord(SourceRecord sourceRecord,
                                                           LakeSoulRecordConvert convert,
                                                           String basePath,
                                                           boolean namingEnabled,
                                                           String targetNamespace,
                                                           String tableFormat,
                                                           String namingCase,
                                                           String sourceDbType) throws Exception {
        Schema keySchema = sourceRecord.keySchema();
        TableId tableId = new TableId(io.debezium.relational.TableId.parse(sourceRecord.topic()).toLowercase());
        // 无主键表：Debezium 不产生 key schema（为 null），不能直接取 name()
        boolean isDDL = keySchema != null
                && "io.debezium.connector.mysql.SchemaChangeKey".equalsIgnoreCase(keySchema.name());
        if (isDDL) {
            return null;
        } else {
            // 无主键表兜底：目标端以随机 uzs_id 作 hash 主键（追加式语义，列注入见 LakeSoulRecordConvert）
            boolean uzsIdFallback = keySchema == null || keySchema.fields().isEmpty();
            List<String> primaryKeys = new ArrayList<>();
            if (uzsIdFallback) {
                primaryKeys.add(LakeSoulRecordConvert.UZS_ID_COLUMN);
            } else {
                keySchema.fields().forEach(f -> primaryKeys.add(normalizePrimaryKeyName(f.name(), sourceDbType)));
            }
            Schema valueSchema = sourceRecord.valueSchema();
            Struct value = (Struct) sourceRecord.value();

            // 无主键表无稳定 key 可供删除，delete 事件丢弃（弱历史语义），限频 WARN 以免刷屏
            if (uzsIdFallback && convert.getOperation(valueSchema, value) == Envelope.Operation.DELETE) {
                warnNoPkDeleteDropped(tableId);
                return null;
            }

            // retrieve source event time if exist and non-zero
            Field sourceField = valueSchema.field(Envelope.FieldName.SOURCE);
            long binlogFileIndex = 0;
            long binlogPosition = 0;
            long tsMs = 0;
            Struct source = value.getStruct(Envelope.FieldName.SOURCE);
            if (sourceField != null && source != null) {
                if (sourceField.schema().field("file") != null) {
                    String fileName = (String) source.getWithoutDefault("file");
                    if (StringUtils.isNotBlank(fileName)) {
                        binlogFileIndex = Long.parseLong(fileName.substring(fileName.lastIndexOf(".") + 1));
                    }
                }
                if (sourceField.schema().field("pos") != null) {
                    binlogPosition = (Long) source.getWithoutDefault("pos");
                }
                if (sourceField.schema().field("ts_ms") != null) {
                    tsMs = (Long) source.getWithoutDefault("ts_ms");
                    if (tsMs == 0) {
                        tsMs = System.currentTimeMillis();
                    }
                }
            }
            long sortField = (binlogFileIndex << 32) + binlogPosition;
            LakeSoulRowDataWrapper data =
                    convert.toLakeSoulDataType(valueSchema, value, tableId, tsMs, sortField, uzsIdFallback);
            if (data == null) {
                // 兜底表 delete 等被转换层丢弃的事件
                return null;
            }
            
            // Resolve namespace(db) and table name with optional naming rules
            String sourceDb = tableId.schema() == null ? tableId.catalog() : tableId.schema();
            String effectiveNamespace = (namingEnabled && targetNamespace != null && !targetNamespace.isEmpty())
                    ? targetNamespace
                    : sourceDb;
            String effectiveTable = tableId.table();
            if (namingEnabled && tableFormat != null && !tableFormat.isEmpty()) {
                effectiveTable = tableFormat.replace("{db}", sourceDb == null ? "" : sourceDb)
                        .replace("{table}", tableId.table());
                if ("lower".equalsIgnoreCase(namingCase)) {
                    effectiveTable = effectiveTable.toLowerCase();
                } else if ("upper".equalsIgnoreCase(namingCase)) {
                    effectiveTable = effectiveTable.toUpperCase();
                }
            }

            // Build table path
            String tablePath = new Path(new Path(basePath, effectiveNamespace), effectiveTable).toString();

            // Adjust TableId for downstream identity consistency
            TableId adjustedId;
            if (tableId.schema() == null) {
                adjustedId = new TableId(effectiveNamespace, null, effectiveTable);
            } else {
                adjustedId = new TableId(tableId.catalog(), effectiveNamespace, effectiveTable);
            }

            return new BinarySourceRecord(sourceRecord.topic(), primaryKeys, adjustedId,
                    FlinkUtil.makeQualifiedPath(tablePath).toString(),
                    Collections.emptyList(), false, data, null);
   
        }
    }

    /** 无主键表 delete 丢弃告警：首条立即告警，之后每 60s 汇总一次累计数。 */
    private static void warnNoPkDeleteDropped(TableId tableId) {
        long dropped = NO_PK_DELETE_DROPPED.incrementAndGet();
        long now = System.currentTimeMillis();
        long last = NO_PK_DELETE_WARN_TS.get();
        if (dropped == 1 || now - last >= 60_000L) {
            if (NO_PK_DELETE_WARN_TS.compareAndSet(last, now)) {
                LOG.warn("MySQL table without primary key: delete event dropped (append-only uzs_id fallback "
                        + "semantics, no stable key to delete by). table={}, droppedTotal={}", tableId, dropped);
            }
        }
    }

    private static String normalizePrimaryKeyName(String primaryKey, String sourceDbType) {
        if (primaryKey == null) {
            return null;
        }
        if ("mysql".equalsIgnoreCase(sourceDbType)) {
            return primaryKey.toLowerCase(Locale.ROOT);
        }
        return primaryKey;
    }

    public String getTopic() {
        return topic;
    }

    public List<String> getPrimaryKeys() {
        return primaryKeys;
    }

    public TableId getTableId() {
        return tableId;
    }

    public void setTableLocation(String tableLocation) {
        this.tableLocation = tableLocation;
    }

    public String getTableLocation() {
        return tableLocation;
    }

    public List<String> getPartitionKeys() {
        return partitionKeys;
    }

    public boolean isDDLRecord() {
        return isDDLRecord;
    }

    public LakeSoulRowDataWrapper getData() {
        return data;
    }

    public SchemaAndValue getDDLStructValue() {
        SourceRecordJsonSerde serde = SourceRecordJsonSerde.getInstance();
        return serde.deserializeValue(topic, sourceRecordValue);
    }

    @Override
    public String toString() {
        return "BinarySourceRecord{" +
                "topic='" + topic + '\'' +
                ", primaryKeys=" + primaryKeys +
                ", tableId=" + tableId +
                ", tableLocation='" + tableLocation + '\'' +
                ", partitionKeys=" + partitionKeys +
                ", isDDLRecord=" + isDDLRecord +
                ", data=" + data +
                ", sourceRecordValue='" + sourceRecordValue + '\'' +
                '}';
    }
}
