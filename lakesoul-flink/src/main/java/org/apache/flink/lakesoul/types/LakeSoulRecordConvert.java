// SPDX-FileCopyrightText: 2023 LakeSoul Contributors
//
// SPDX-License-Identifier: Apache-2.0

package org.apache.flink.lakesoul.types;

import com.ververica.cdc.connectors.mongodb.internal.MongoDBEnvelope;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Decimal;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Field;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Schema;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Struct;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.errors.DataException;
import com.ververica.cdc.debezium.utils.TemporalConversions;
import io.debezium.data.Enum;
import io.debezium.data.EnumSet;
import io.debezium.data.Envelope;
import io.debezium.data.Json;
import io.debezium.time.MicroDuration;
import io.debezium.data.geometry.Geometry;
import io.debezium.data.geometry.Point;
import io.debezium.data.SpecialValueDecimal;
import io.debezium.data.VariableScaleDecimal;
import io.debezium.time.Date;
import io.debezium.time.MicroTime;
import io.debezium.time.MicroTimestamp;
import io.debezium.time.NanoTime;
import io.debezium.time.NanoTimestamp;
import io.debezium.time.Time;
import io.debezium.time.Timestamp;
import io.debezium.time.Year;
import io.debezium.time.ZonedTime;
import io.debezium.time.ZonedTimestamp;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.lakesoul.tool.LakeSoulKeyGen;
import org.apache.flink.table.data.*;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.data.writer.BinaryRowWriter;
import org.apache.flink.table.runtime.typeutils.ArrayDataSerializer;
import org.apache.flink.table.runtime.typeutils.RowDataSerializer;
import org.apache.flink.table.types.logical.*;
import org.apache.flink.types.RowKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serializable;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

import static org.apache.flink.lakesoul.tool.LakeSoulDDLSinkOptions.SOURCE_DB_TYPE;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.CDC_CHANGE_COLUMN;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.CDC_CHANGE_COLUMN_DEFAULT;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.SORT_FIELD;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.USE_CDC;
import static org.apache.flink.lakesoul.types.ParseDocument.convertBSONToStruct;

public class LakeSoulRecordConvert implements Serializable {

    private static final Logger LOG = LoggerFactory.getLogger(LakeSoulRecordConvert.class);

    /** 无主键表兜底主键列名（目标端 hash 主键，每行随机 UUID）。 */
    public static final String UZS_ID_COLUMN = "uzs_id";

    private static final long serialVersionUID = -3907477067300265746L;
    private final ZoneId serverTimeZone;

    private final String cdcColumn;

    final boolean useCDC;

    private final String sourceDbType;

    List<String> partitionFields;


    public LakeSoulRecordConvert(Configuration conf, String serverTimeZone) {
        this(conf, serverTimeZone, Collections.emptyList());
    }

    public LakeSoulRecordConvert(Configuration conf, String serverTimeZone, List<String> partitionFields) {
        this.useCDC = conf.getBoolean(USE_CDC);
        this.cdcColumn = conf.getString(CDC_CHANGE_COLUMN, CDC_CHANGE_COLUMN_DEFAULT);
        this.sourceDbType = conf.get(SOURCE_DB_TYPE);
        this.serverTimeZone = ZoneId.of(serverTimeZone);
        this.partitionFields = partitionFields;
    }

    private boolean partitionFieldsChanged(RowType beforeType, RowData beforeData, RowType afterType, RowData afterData) {
        if (this.partitionFields.isEmpty()) {
            return false;
        }
        for (String partitionField : this.partitionFields) {
            int beforeTypeIndex = beforeType.getFieldIndex(partitionField);
            int afterTypeIndex = afterType.getFieldIndex(partitionField);

            // 1. field changed if type mismatched
            if (!beforeType.getTypeAt(beforeTypeIndex).equals(afterType.getTypeAt(afterTypeIndex))) {
                return true;
            }
            RowData.FieldGetter beforeFieldGetter =
                    RowData.createFieldGetter(beforeType.getTypeAt(beforeTypeIndex), beforeTypeIndex);
            Object beforeField = beforeFieldGetter.getFieldOrNull(beforeData);
            RowData.FieldGetter afterFieldGetter =
                    RowData.createFieldGetter(afterType.getTypeAt(afterTypeIndex), afterTypeIndex);
            Object afterField = afterFieldGetter.getFieldOrNull(afterData);
            if (beforeField == null && afterField == null) {
                continue;
            }

            // if this field implements Comparable, use compareTo
            if (beforeField instanceof Comparable && afterField instanceof Comparable) {
                // compareTo returns nonzero, indicates this field has changed
                if (((Comparable) beforeField).compareTo(afterField) != 0) {
                    return true;
                } else {
                    continue;
                }
            }
            // finally, use Object.equals
            if (!beforeField.equals(afterField)) {
                return true;
            }
        }
        return false;
    }

    public LakeSoulRowDataWrapper toLakeSoulDataType(Schema sch, Struct value, TableId tableId, long tsMs, long sortField) throws Exception {
        return toLakeSoulDataType(sch, value, tableId, tsMs, sortField, false);
    }

    /**
     * Debezium Envelope → LakeSoul 行包装。
     *
     * @param uzsIdFallback 无主键表兜底：字段 0 注入随机 uzs_id 作 hash 主键；update 只取 after 作 insert 追加；
     *                     delete 返回 null（调用方丢弃）。false 时行为与原来完全一致。
     */
    public LakeSoulRowDataWrapper toLakeSoulDataType(Schema sch, Struct value, TableId tableId, long tsMs, long sortField,
                                                     boolean uzsIdFallback) throws Exception {
        LakeSoulRowDataWrapper.Builder builder = LakeSoulRowDataWrapper.newBuilder().setTableId(tableId)
                .setUseCDC(useCDC).setCDCColumn(cdcColumn);
        boolean isMongoDDL = true;
        try {
            value.getWithoutDefault(MongoDBEnvelope.FULL_DOCUMENT_FIELD);
        } catch (DataException e) {
            isMongoDDL = false;
        }
        if (isMongoDDL) {
            String op = value.getString(MongoDBEnvelope.OPERATION_TYPE_FIELD);
            if (op.equals("insert")) {
                String fullDocument = value.getString(MongoDBEnvelope.FULL_DOCUMENT_FIELD);
                Struct bsonStruct = convertBSONToStruct(fullDocument);
                Schema documentSchema = bsonStruct.schema();
                RowData insert = convert(bsonStruct, documentSchema, RowKind.INSERT, sortField);
                RowType mongoRt = toFlinkRowType(documentSchema,true);
                insert.setRowKind(RowKind.INSERT);
                builder.setOperation("insert").setAfterRowData(insert).setAfterType(mongoRt);
            } else if (op.equals("delete")) {
                String fullDocumentValue = value.getString("fullDocumentBeforeChange");
                Struct before = convertBSONToStruct(fullDocumentValue);
                Schema beforSchema = before.schema();
                RowData delete = convert(before,beforSchema,RowKind.DELETE,sortField);
                RowType rt = toFlinkRowType(beforSchema, true);
                builder.setOperation("delete").setBeforeRowData(delete).setBeforeRowType(rt);
                delete.setRowKind(RowKind.DELETE);
            } else {
                String fullDocumentBeforChange = value.getString("fullDocumentBeforeChange");
                Struct before = convertBSONToStruct(fullDocumentBeforChange);
                Schema beforeSchema = before.schema();
                RowData beforeData = convert(before, beforeSchema, RowKind.UPDATE_BEFORE, sortField);
                beforeData.setRowKind(RowKind.UPDATE_BEFORE);
                RowType beforeRT = toFlinkRowType(beforeSchema, true);
                String fullDocument = value.getString(MongoDBEnvelope.FULL_DOCUMENT_FIELD);
                Struct after = convertBSONToStruct(fullDocument);
                Schema afterSchema = after.schema();
                RowData afterData = convert(after, afterSchema, RowKind.UPDATE_AFTER, sortField);
                afterData.setRowKind(RowKind.UPDATE_AFTER);
                RowType afterRT = toFlinkRowType(afterSchema, true);
                if (partitionFieldsChanged(beforeRT, beforeData, afterRT, afterData)) {
                    // partition fields changed. we need to emit both before and after RowData
                    builder.setOperation("update").setBeforeRowData(beforeData).setBeforeRowType(beforeRT)
                            .setAfterRowData(afterData).setAfterType(afterRT);
                } else {
                    // otherwise we only need to keep the after RowData
                    builder.setOperation("update")
                            .setAfterRowData(afterData).setAfterType(afterRT);
                }
            }
        } else {
            Envelope.Operation op = getOperation(sch, value);
            Schema valueSchema = value.schema();
            if (uzsIdFallback && op == Envelope.Operation.DELETE) {
                // 无主键表无稳定 key 可删除：delete 不入湖（BinarySourceRecord 已先行拦截，此处兜底）
                return null;
            }
            if (op == Envelope.Operation.CREATE || op == Envelope.Operation.READ
                    || (uzsIdFallback && op == Envelope.Operation.UPDATE)) {
                // 无主键表的 update 只取 after 作新行追加（新 uzs_id），旧版本保留，下游按 __sort_filed__ 取最新
                Schema afterSchema = valueSchema.field(Envelope.FieldName.AFTER).schema();
                Struct after = value.getStruct(Envelope.FieldName.AFTER);
                RowData insert = convert(after, afterSchema, RowKind.INSERT, sortField, uzsIdFallback);
                RowType rt = toFlinkRowType(afterSchema,false, uzsIdFallback);
                insert.setRowKind(RowKind.INSERT);
                builder.setOperation("insert").setAfterRowData(insert).setAfterType(rt);
            } else if (op == Envelope.Operation.DELETE) {
                Schema beforeSchema = valueSchema.field(Envelope.FieldName.BEFORE).schema();
                Struct before = value.getStruct(Envelope.FieldName.BEFORE);
                RowData delete = convert(before, beforeSchema, RowKind.DELETE, sortField);
                RowType rt = toFlinkRowType(beforeSchema,false);
                delete.setRowKind(RowKind.DELETE);
                builder.setOperation("delete").setBeforeRowData(delete).setBeforeRowType(rt);

            } else {
                Schema beforeSchema = valueSchema.field(Envelope.FieldName.BEFORE).schema();
                Struct before = value.getStruct(Envelope.FieldName.BEFORE);
                RowData beforeData = convert(before, beforeSchema, RowKind.UPDATE_BEFORE, sortField);
                //boolean beforNullable = beforeSchema.isOptional();
                RowType beforeRT = toFlinkRowType(beforeSchema,false);
                beforeData.setRowKind(RowKind.UPDATE_BEFORE);
                Schema afterSchema = valueSchema.field(Envelope.FieldName.AFTER).schema();
                Struct after = value.getStruct(Envelope.FieldName.AFTER);
                RowData afterData = convert(after, afterSchema, RowKind.UPDATE_AFTER, sortField);
                RowType afterRT = toFlinkRowType(afterSchema,false);
                afterData.setRowKind(RowKind.UPDATE_AFTER);
                if (partitionFieldsChanged(beforeRT, beforeData, afterRT, afterData)) {
                    // partition fields changed. we need to emit both before and after RowData
                    builder.setOperation("update").setBeforeRowData(beforeData).setBeforeRowType(beforeRT)
                            .setAfterRowData(afterData).setAfterType(afterRT);
                } else {
                    // otherwise we only need to keep the after RowData
                    builder.setOperation("update")
                            .setAfterRowData(afterData).setAfterType(afterRT);
                }
            }
        }
        return builder.setTsMs(tsMs).build();
    }

    public RowType toFlinkRowTypeCDC(RowType rowType) {
        if (!useCDC || rowType.getFieldNames().contains(cdcColumn)) {
            return rowType;
        }
        LogicalType[] colTypes = new LogicalType[rowType.getFieldCount() + 1];
        String[] colNames = new String[rowType.getFieldCount() + 1];
        for (int i = 0; i < rowType.getFieldCount(); ++i) {
            colNames[i] = rowType.getFieldNames().get(i);
            colTypes[i] = rowType.getTypeAt(i);
        }
        colNames[rowType.getFieldCount()] = cdcColumn;
        colTypes[rowType.getFieldCount()] = new VarCharType(false, Integer.MAX_VALUE);
        return RowType.of(colTypes, colNames);
    }

    public RowType toFlinkRowType(Schema schema, boolean isMongoDDL) {
        return toFlinkRowType(schema, isMongoDDL, false);
    }

    /**
     * Debezium value schema → Flink RowType：源列（名字按 db_type 规范化）+ __sort_filed__ + rowKinds（useCDC 时）。
     *
     * @param uzsIdFallback 无主键表兜底：字段 0 注入 {@value #UZS_ID_COLUMN} VARCHAR NOT NULL 作 hash 主键，其余列整体后移；
     *                     {@link #convert(Struct, Schema, RowKind, long, boolean)} 必须用相同 flag 以保证列序一致
     */
    public RowType toFlinkRowType(Schema schema, boolean isMongoDDL, boolean uzsIdFallback) {
        int dataFields = schema.fields().size();
        int offset = uzsIdFallback ? 1 : 0;
        int arity = dataFields + 1 + offset;
        if (useCDC) ++arity;
        String[] colNames = new String[arity];
        LogicalType[] colTypes = new LogicalType[arity];
        if (uzsIdFallback) {
            colNames[0] = UZS_ID_COLUMN;
            colTypes[0] = new VarCharType(false, Integer.MAX_VALUE);
        }
        List<Field> fieldNames = schema.fields();
        for (int i = 0; i < dataFields; i++) {
            Field item = fieldNames.get(i);
            colNames[i + offset] = normalizeFieldName(item.name());
            if (isMongoDDL){
                colTypes[i + offset] = convertToLogical(item.schema(), !item.name().equals("_id"));
            }else {
                colTypes[i + offset] = convertToLogical(item.schema(), item.schema().isOptional());
            }
        }
        colNames[dataFields + offset] = SORT_FIELD;
        colTypes[dataFields + offset] = new BigIntType();
        if (useCDC) {
            colNames[arity - 1] = cdcColumn;
            colTypes[arity - 1] = new VarCharType(false, Integer.MAX_VALUE);
        }
        return RowType.of(colTypes, colNames);
    }

    public LogicalType convertToLogical(Schema fieldSchema, boolean nullable) {
        if (isPrimitiveType(fieldSchema)) {
            return primitiveLogicalType(fieldSchema, nullable);
        } else {
            return otherLogicalType(fieldSchema, nullable);
        }
    }

    public List<RowType.RowField> getRowFields(Schema schema) {
        List<RowType.RowField> rowFields = new ArrayList<>();

        for (Field field : schema.fields()) {
            String fieldName = normalizeFieldName(field.name());
            Schema fieldype = field.schema();
            LogicalType logicalType = convertToLogical(fieldype ,true);
            RowType.RowField rowField = new RowType.RowField(fieldName, logicalType);
            rowFields.add(rowField);
        }
        return rowFields;
    }

    private String normalizeFieldName(String fieldName) {
        if (fieldName == null) {
            return null;
        }
        if (shouldLowercaseMysqlFieldNames()) {
            return fieldName.toLowerCase(Locale.ROOT);
        }
        return fieldName;
    }

    private boolean shouldLowercaseMysqlFieldNames() {
        return "mysql".equalsIgnoreCase(sourceDbType);
    }

    private LogicalType primitiveLogicalType(Schema fieldSchema,boolean nullable) {
        switch (fieldSchema.type()) {
            case BOOLEAN:
                return new BooleanType(nullable);
            case INT8:
            case INT16:
            case INT32:
                return new IntType(nullable);
            case INT64:
                return new BigIntType(nullable);
            case FLOAT32:
                return new FloatType(nullable);
            case FLOAT64:
                return new DoubleType(nullable);
            case STRING:
                return new VarCharType(nullable, Integer.MAX_VALUE);
            case STRUCT:
                List<RowType.RowField> rowFields = getRowFields(fieldSchema);
                return new RowType(nullable, rowFields);
            case ARRAY:
                return new ArrayType(nullable, Objects.requireNonNull(primitiveLogicalType(fieldSchema.valueSchema(), nullable)));
            case BYTES:
                return new VarBinaryType(nullable, byteLengthFromSchema(fieldSchema));
            default:
                // 未知基础类型（MAP 等）兜底 STRING，不中断任务
                return new VarCharType(nullable, Integer.MAX_VALUE);
        }
    }

    /** BYTES/Bits 列长度（schema parameters.length，单位位），缺失或非法时取 Integer.MAX_VALUE。 */
    private static int byteLengthFromSchema(Schema fieldSchema) {
        Map<String, String> paras = fieldSchema == null ? null : fieldSchema.parameters();
        if (paras == null || paras.get("length") == null) {
            return Integer.MAX_VALUE;
        }
        try {
            int len = Integer.parseInt(paras.get("length"));
            return len <= 0 ? Integer.MAX_VALUE : len / 8 + (len % 8 == 0 ? 0 : 1);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    private LogicalType otherLogicalType(Schema fieldSchema, boolean nullable) {
        //boolean nullable = fieldSchema.isOptional();
        switch (fieldSchema.name()) {
            case Enum.LOGICAL_NAME:
            case Json.LOGICAL_NAME:
            case EnumSet.LOGICAL_NAME:
                return new VarCharType(nullable, Integer.MAX_VALUE);
            case Time.SCHEMA_NAME:
            case MicroTime.SCHEMA_NAME:
            case MicroDuration.SCHEMA_NAME:
                return new BigIntType(nullable);
            case NanoTime.SCHEMA_NAME:
                return new BigIntType(nullable);
            case Timestamp.SCHEMA_NAME:
            case MicroTimestamp.SCHEMA_NAME:
                return new LocalZonedTimestampType(nullable, 6);
            case NanoTimestamp.SCHEMA_NAME:
                return new LocalZonedTimestampType(nullable, 9);
            case Decimal.LOGICAL_NAME:
            case VariableScaleDecimal.LOGICAL_NAME:
                // 用户决策：DECIMAL/NUMERIC（含 bigint unsigned 在 precise 模式下的 Decimal(20,0)）一律落 STRING，
                // 写入侧 toPlainString 文本化（见 toFallbackText），规避 p>38 / 精度溢出
                return new VarCharType(nullable, Integer.MAX_VALUE);
            case Date.SCHEMA_NAME:
                return new DateType(nullable);
            case Year.SCHEMA_NAME:
                return new IntType(nullable);
            case ZonedTime.SCHEMA_NAME:
            case ZonedTimestamp.SCHEMA_NAME:
            case com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Timestamp.LOGICAL_NAME:
                return new LocalZonedTimestampType(nullable, LocalZonedTimestampType.DEFAULT_PRECISION);
            case Geometry.LOGICAL_NAME:
            case Point.LOGICAL_NAME:
                // 空间类型无 LakeSoul 对应类型：兜底 STRING（WKB 的 Base64，见 toFallbackText）
                return new VarCharType(nullable, Integer.MAX_VALUE);
            default:
                // 未知逻辑类型兜底 STRING，不中断任务
                return new VarCharType(nullable, Integer.MAX_VALUE);
        }
    }

    public Envelope.Operation getOperation(Schema sch, Struct value) {
        Field opField = sch.field("op");
        return opField != null ? Envelope.Operation.forCode(value.getString(opField.name())) : null;
    }

    public long computeBinarySourceRecordPrimaryKeyHash(BinarySourceRecord sourceRecord) {
        LakeSoulRowDataWrapper data = sourceRecord.getData();
        RowType rowType = Objects.equals(data.getOp(), "delete") ? data.getBeforeType() : data.getAfterType();
        RowData rowData = Objects.equals(data.getOp(), "delete") ? data.getBefore() : data.getAfter();
        List<String> pks = sourceRecord.getPrimaryKeys();
        long hash = 42;
        for (String pk : pks) {
            int typeIndex = rowType.getFieldIndex(pk);
            LogicalType type = rowType.getTypeAt(typeIndex);
            Object fieldOrNull = RowData.createFieldGetter(type, typeIndex).getFieldOrNull(rowData);
            hash = LakeSoulKeyGen.getHash(type, fieldOrNull, hash);
        }
        return hash;
    }

    public RowData addCDCKindField(RowData rowData, RowData.FieldGetter[] fieldGetters) {
        int newArity = rowData.getArity() + 1;
        GenericRowData rowDataCDC = new GenericRowData(newArity);
        for (int i = 0; i < newArity - 1; ++i) {
            rowDataCDC.setField(i, fieldGetters[i].getFieldOrNull(rowData));
        }
        rowDataCDC.setRowKind(rowData.getRowKind());

        setCDCRowKindField(rowDataCDC);

        return rowDataCDC;
    }

    private String getRowKindStr(RowKind rowKind) {
        String rowKindStr;
        switch (rowKind) {
            case INSERT:
                rowKindStr = "insert";
                break;
            case DELETE:
            case UPDATE_BEFORE:
                rowKindStr = "delete";
                break;
            default:
                rowKindStr = "update";
        }
        return rowKindStr;
    }

    public void setCDCRowKindField(GenericRowData rowData) {
        String rowKindStr = getRowKindStr(rowData.getRowKind());
        rowData.setField(rowData.getArity() - 1, StringData.fromString(rowKindStr));
    }

    public void setCDCRowKindField(BinaryRowWriter writer, RowKind rowKind, int fieldIndex) {
        String rowKindStr = getRowKindStr(rowKind);
        writer.writeString(fieldIndex, StringData.fromString(rowKindStr));
    }

    public RowData convert(Struct struct, Schema schema, RowKind rowKind, long sortField) throws Exception {
        return convert(struct, schema, rowKind, sortField, false);
    }

    /**
     * Debezium Struct → BinaryRowData，列序与 {@link #toFlinkRowType(Schema, boolean, boolean)} 严格一致。
     *
     * @param uzsIdFallback 字段 0 写入随机 UUID（无主键表兜底主键），其余列整体后移
     */
    public RowData convert(Struct struct, Schema schema, RowKind rowKind, long sortField, boolean uzsIdFallback)
            throws Exception {
        if (struct == null) {
            return null;
        }
        int dataFields = schema.fields().size();
        int offset = uzsIdFallback ? 1 : 0;
        int arity = dataFields + 1 + offset; // for extra event sortField
        if (useCDC) ++arity; // for extra cdc op (RowKind) field
        List<Field> fieldNames = schema.fields();
        BinaryRowData row = new BinaryRowData(arity);
        BinaryRowWriter writer = new BinaryRowWriter(row);
        if (uzsIdFallback) {
            writer.writeString(0, StringData.fromString(UUID.randomUUID().toString()));
        }
        for (int i = 0; i < dataFields; i++) {
            Field field = fieldNames.get(i);
            String fieldName = field.name();
            Object fieldValue = struct.getWithoutDefault(fieldName);
            if (fieldValue == null) {
                writer.setNullAt(i + offset);
                continue;
            }
            Schema fieldSchema = schema.field(fieldName).schema();
            // 写入按映射后的目标类型决策：映射层 STRING 兜底的列，写入层同步文本化
            sqlSchemaAndFieldWrite(writer, i + offset, fieldValue, fieldSchema, serverTimeZone,
                    convertToLogical(fieldSchema, fieldSchema.isOptional()));
        }
        writer.writeLong(dataFields + offset, sortField);
        writer.writeRowKind(rowKind);
        if (useCDC) {
            setCDCRowKindField(writer, rowKind, arity - 1);
        }
        writer.complete();
        return row;
    }

    public RowData convertDocumentStruct(Struct struct) {
        Schema schema = struct.schema();
        int arity = schema.fields().size();
        List<Field> fieldNames = schema.fields();
        BinaryRowData row = new BinaryRowData(arity);
        BinaryRowWriter writer = new BinaryRowWriter(row);

        for (int i = 0; i < schema.fields().size(); i++) {
            Field field = fieldNames.get(i);
            String fieldName = field.name();
            Schema fieldSchema = schema.field(fieldName).schema();
            Object fieldValue = struct.getWithoutDefault(fieldName);
            sqlSchemaAndFieldWrite(writer, i,fieldValue, fieldSchema, serverTimeZone);
        }
        writer.complete();
        return row;
    }


    private void convertNestedStruct(BinaryRowWriter writer, int index, Struct nestedStruct, Schema nestedSchema) {
        int nestedArity = nestedSchema.fields().size();
        List<Field> nestedFields = nestedSchema.fields();
        BinaryRowData nestedRow = new BinaryRowData(nestedArity);
        BinaryRowWriter nestedWriter = new BinaryRowWriter(nestedRow);
        for (int i = 0; i < nestedArity; i++) {
            Field field = nestedFields.get(i);
            String nestedFieldName = field.name();
            Schema nestedFieldType = nestedSchema.field(nestedFieldName).schema();
            Object nestedFieldValue = nestedStruct.getWithoutDefault(nestedFieldName);
            sqlSchemaAndFieldWrite(nestedWriter, i, nestedFieldValue,nestedFieldType, serverTimeZone,
                    convertToLogical(nestedFieldType, nestedFieldType.isOptional()));
        }
        nestedWriter.complete();
        RowDataSerializer rowDataSerializer = new RowDataSerializer();
        writer.writeRow(index, nestedRow, rowDataSerializer);
    }

    private boolean isPrimitiveType(Schema fieldSchema) {
        return fieldSchema.name() == null;
    }

    public void sqlSchemaAndFieldWrite(BinaryRowWriter writer, int index, Object fieldValue, Schema fieldSchema, ZoneId serverTimeZone) {
        sqlSchemaAndFieldWrite(writer, index, fieldValue, fieldSchema, serverTimeZone,
                convertToLogical(fieldSchema, fieldSchema.isOptional()));
    }

    /**
     * 按列写入。{@code mapped} 为该列经 {@link #convertToLogical} 映射后的目标 LogicalType：
     * 目标为 VARCHAR 而 Debezium 类型并非原生字符串类（DECIMAL / 空间类型 / 未知类型兜底）时统一文本化写入，
     * 保证写入层与映射层的 STRING 兜底一致；其余走原有按 Debezium 类型的写入分支。
     */
    public void sqlSchemaAndFieldWrite(BinaryRowWriter writer, int index, Object fieldValue, Schema fieldSchema,
                                       ZoneId serverTimeZone, LogicalType mapped) {
        if (fieldValue == null) {
            writer.setNullAt(index);
            return;
        }
        if (mapped != null && mapped.getTypeRoot() == LogicalTypeRoot.VARCHAR && !isNativeStringDebeziumType(fieldSchema)) {
            writeString(writer, index, toFallbackText(fieldValue, fieldSchema));
            return;
        }
        if (isPrimitiveType(fieldSchema)) {
            primitiveTypeWrite(writer, index, fieldValue, fieldSchema);
        } else {
            otherTypeWrite(writer, index, fieldValue, fieldSchema, serverTimeZone);
        }
    }

    /** Debezium 值本身就是字符串的类型（基础 STRING 与 Enum/EnumSet/Json 逻辑类型），不需要文本化。 */
    private boolean isNativeStringDebeziumType(Schema fieldSchema) {
        if (isPrimitiveType(fieldSchema)) {
            return fieldSchema.type() == Schema.Type.STRING;
        }
        String name = fieldSchema.name();
        return Enum.LOGICAL_NAME.equals(name) || EnumSet.LOGICAL_NAME.equals(name) || Json.LOGICAL_NAME.equals(name);
    }

    /**
     * STRING 兜底列的文本化口径：DECIMAL 走 {@code toPlainString}（不出现科学计数法），
     * 二进制与空间类型（Geometry/Point 取 wkb）走 Base64，其余 {@code String.valueOf}。永不抛异常。
     */
    static String toFallbackText(Object value, Schema fieldSchema) {
        try {
            String logicalName = fieldSchema == null ? null : fieldSchema.name();
            if (Decimal.LOGICAL_NAME.equals(logicalName) || VariableScaleDecimal.LOGICAL_NAME.equals(logicalName)) {
                if (value instanceof byte[]) {
                    return Decimal.toLogical(fieldSchema, (byte[]) value).toPlainString();
                }
                if (value instanceof Struct) {
                    return VariableScaleDecimal.toLogical((Struct) value)
                            .getDecimalValue().orElse(BigDecimal.ZERO).toPlainString();
                }
                if (value instanceof BigDecimal) {
                    return ((BigDecimal) value).toPlainString();
                }
                return String.valueOf(value);
            }
            if (value instanceof Struct) {
                Struct struct = (Struct) value;
                if (struct.schema().field("wkb") != null) {
                    Object wkb = struct.getWithoutDefault("wkb");
                    if (wkb instanceof byte[]) {
                        return Base64.getEncoder().encodeToString((byte[]) wkb);
                    }
                    if (wkb instanceof ByteBuffer) {
                        ByteBuffer byteBuffer = (ByteBuffer) wkb;
                        byte[] bytes = new byte[byteBuffer.remaining()];
                        byteBuffer.get(bytes);
                        return Base64.getEncoder().encodeToString(bytes);
                    }
                }
                return String.valueOf(value);
            }
            if (value instanceof byte[]) {
                return Base64.getEncoder().encodeToString((byte[]) value);
            }
            if (value instanceof ByteBuffer) {
                ByteBuffer byteBuffer = (ByteBuffer) value;
                byte[] bytes = new byte[byteBuffer.remaining()];
                byteBuffer.get(bytes);
                return Base64.getEncoder().encodeToString(bytes);
            }
            return String.valueOf(value);
        } catch (RuntimeException e) {
            return String.valueOf(value);
        }
    }

    private void primitiveTypeWrite(BinaryRowWriter writer, int index, Object fieldValue, Schema fieldSchema) {
        if (fieldValue == null){
            writer.setNullAt(index);
        }else if (fieldSchema.type().getName().equals("struct")){
            convertNestedStruct(writer, index, (Struct) fieldValue,fieldSchema);
        }else {
            switch (fieldSchema.type()) {
                case BOOLEAN:
                    writeBoolean(writer, index, fieldValue);
                    break;
                case INT8:
                case INT16:
                case INT32:
                    writeInt(writer, index, fieldValue);
                    break;
                case INT64:
                    writeLong(writer, index, fieldValue);
                    break;
                case FLOAT32:
                    writeFloat(writer, index, fieldValue);
                    break;
                case FLOAT64:
                    writeDouble(writer, index, fieldValue);
                    break;
                case STRING:
                    writeString(writer, index, fieldValue);
                    break;
                case BYTES:
                    writeBinary(writer, index, fieldValue);
                    break;
                case ARRAY:
                    writeArray(writer,index,fieldValue, fieldSchema);
                    break;
//                case STRUCT:
//                    writeRow(writer, index, fieldValue);
//                    break;
                default:
                    // 未知基础类型兜底 STRING 文本化，不中断任务
                    writeString(writer, index, toFallbackText(fieldValue, fieldSchema));
            }
        }
    }

    private void otherTypeWrite(BinaryRowWriter writer, int index,
                                Object fieldValue, Schema fieldSchema, ZoneId serverTimeZone) {
        switch (fieldSchema.name()) {
            case Enum.LOGICAL_NAME:
            case Json.LOGICAL_NAME:
            case EnumSet.LOGICAL_NAME:
                writeString(writer, index, fieldValue);
                break;
            case Time.SCHEMA_NAME:
            case MicroTime.SCHEMA_NAME:
            case NanoTime.SCHEMA_NAME:
                writeTime(writer, index, fieldValue, fieldSchema);
                break;
            case Timestamp.SCHEMA_NAME:
            case MicroTimestamp.SCHEMA_NAME:
            case NanoTimestamp.SCHEMA_NAME:
            case com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Timestamp.LOGICAL_NAME:
                writeTimeStamp(writer, index, fieldValue, fieldSchema,serverTimeZone);
                break;
            case Decimal.LOGICAL_NAME:
                writeDecimal(writer, index, fieldValue, fieldSchema);
                break;
            case Date.SCHEMA_NAME:
                writeDate(writer, index, fieldValue);
                break;
            case Year.SCHEMA_NAME:
                writeInt(writer, index, fieldValue);
                break;
            case ZonedTime.SCHEMA_NAME:
            case ZonedTimestamp.SCHEMA_NAME:
                writeUTCTimeStamp(writer, index, fieldValue, fieldSchema);
                break;
            case VariableScaleDecimal.LOGICAL_NAME:
                writeDecimal(writer, index, fieldValue, fieldSchema);
                break;
            case MicroDuration.SCHEMA_NAME:
                writeLong(writer, index, fieldValue);
                break;

            // Geometry and Point are mapped to STRING (Base64 of wkb) by convertToLogical and written via toFallbackText
            default:
                // 未知逻辑类型兜底 STRING 文本化，不中断任务
                writeString(writer, index, toFallbackText(fieldValue, fieldSchema));
        }
    }

    public long convertToTime(Object dbzObj, Schema schema) {
        if (dbzObj instanceof Long) {
            return (long) dbzObj;
        } else if (dbzObj instanceof Integer) {
            return (Integer) dbzObj;
        }
        // get number of milliseconds of the day
        return TemporalConversions.toLocalTime(dbzObj).toSecondOfDay() * 1000L;
    }

    public void writeTime(BinaryRowWriter writer, int index, Object dbzObj, Schema schema) {
        long data = convertToTime(dbzObj, schema);
        writer.writeLong(index, data);
    }

    public Object convertToDecimal(Object dbzObj, Schema schema) {
        BigDecimal bigDecimal;
        if (dbzObj instanceof byte[]) {
            // decimal.handling.mode=precise
            bigDecimal = Decimal.toLogical(schema, (byte[]) dbzObj);
        } else if (dbzObj instanceof String) {
            // decimal.handling.mode=string
            bigDecimal = new BigDecimal((String) dbzObj);
        } else if (dbzObj instanceof Double) {
            // decimal.handling.mode=double
            bigDecimal = BigDecimal.valueOf((Double) dbzObj);
        } else {
            if (VariableScaleDecimal.LOGICAL_NAME.equals(schema.name())) {
                SpecialValueDecimal decimal =
                        VariableScaleDecimal.toLogical((Struct) dbzObj);
                bigDecimal = decimal.getDecimalValue().orElse(BigDecimal.ZERO);
            } else {
                // fallback to string
                bigDecimal = new BigDecimal(dbzObj.toString());
            }
        }
        Map<String, String> paras = schema.parameters();
        if ( paras==null || paras.get("connect.decimal.precision") == null) {
            return DecimalData.fromBigDecimal(bigDecimal, 38, 30);
        } else {
            return DecimalData.fromBigDecimal(bigDecimal, Integer.parseInt(paras.get("connect.decimal.precision")), Integer.parseInt(paras.get("scale")));
        }
    }

    public void writeDecimal(BinaryRowWriter writer, int index, Object dbzObj, Schema schema) {
        try {
            DecimalData data = (DecimalData) convertToDecimal(dbzObj, schema);
            writer.writeDecimal(index, data, data.precision());
        } catch (ArithmeticException | NumberFormatException e) {
            // DECIMAL 已在映射层兜底为 STRING，此处仅防御：溢出/非法数字置 null + WARN，不中断任务
            LOG.warn("LakeSoul CDC decimal value overflow, written as null. schema={}, value type={}, error={}",
                    schema.name(), dbzObj.getClass().getSimpleName(), e.getMessage());
            writer.setNullAt(index);
        }
    }

    public Object convertToDate(Object dbzObj, Schema schema) {
        return (int) TemporalConversions.toLocalDate(dbzObj).toEpochDay();
    }

    public void writeDate(BinaryRowWriter writer, int index, Object dbzObj) {
        Integer data = (Integer) convertToDate(dbzObj, null);
        writer.writeInt(index, data);
    }

    public Object convertToUTCTimeStamp(Object dbzObj) {
        if (dbzObj instanceof String) {
            String str = (String) dbzObj;
            // TIMESTAMP_LTZ type is encoded in string type
            Instant instant = Instant.parse(str);
            return TimestampData.fromInstant(instant);
        }
        throw new IllegalArgumentException(
                "Unable to convert to TimestampData from unexpected value '"
                        + dbzObj
                        + "' of type "
                        + dbzObj.getClass().getName());
    }

    private int getPrecision(Schema schema) {
        switch (schema.name()) {
            case Time.SCHEMA_NAME:
                return 3;
            case Timestamp.SCHEMA_NAME:
            case MicroTimestamp.SCHEMA_NAME:
            case MicroTime.SCHEMA_NAME:
                return 6;
            default:
                return 9;
        }
    }

    public void writeUTCTimeStamp(BinaryRowWriter writer, int index, Object dbzObj, Schema schema) {
        TimestampData data = (TimestampData) convertToUTCTimeStamp(dbzObj);
        writer.writeTimestamp(index, data, getPrecision(schema));
    }

    public Object convertToTimeStamp(Object dbzObj, Schema schema, ZoneId serverTimeZone) {
        if (dbzObj instanceof Long) {
            Instant instant = null;
            switch (schema.name()) {
                case Timestamp.SCHEMA_NAME:
                    instant = TimestampData.fromEpochMillis((Long) dbzObj).toInstant();
                    break;
                case MicroTimestamp.SCHEMA_NAME:
                    long micro = (long) dbzObj;
                    instant = TimestampData.fromEpochMillis(
                            micro / 1000, (int) (micro % 1000 * 1000)).toInstant();
                    break;
                case NanoTimestamp.SCHEMA_NAME:
                    long nano = (long) dbzObj;
                    instant = TimestampData.fromEpochMillis(
                            nano / 1000_000, (int) (nano % 1000_000)).toInstant();
            }
            if (instant != null) {
                ZonedDateTime zonedDateTime = instant.atZone(ZoneId.of("UTC")).withZoneSameLocal(serverTimeZone);
                return TimestampData.fromInstant(zonedDateTime.toInstant());
            }
            return null;
        } else if (dbzObj instanceof java.util.Date) {
            java.util.Date date = (java.util.Date)dbzObj;
            long timestamp = date.toInstant().toEpochMilli();
            Instant instant = TimestampData.fromEpochMillis( timestamp).toInstant();
            return TimestampData.fromInstant(instant);
        }
        // fallback to zoned timestamp

        LocalDateTime localDateTime =
                TemporalConversions.toLocalDateTime(dbzObj, ZoneId.of("UTC"));
        return TimestampData.fromLocalDateTime(localDateTime);
    }

    public Object convertToGeometry(Object dbzObj, Schema schema) {
        if (dbzObj instanceof Struct) {
            return ((Struct) dbzObj).getBytes("wkb");
        } else {
            throw new UnsupportedOperationException(
                    "Unsupported Struct value type: " + dbzObj.getClass().getSimpleName());
        }
    }

    private Object convertToPoint(Object dbzObj, Schema schema) {
        if (dbzObj instanceof Struct) {
            return ((Struct) dbzObj).getBytes("wkb");
        } else {
            throw new UnsupportedOperationException(
                    "Unsupported Struct value type: " + dbzObj.getClass().getSimpleName());
        }
    }
    public void writeArray(BinaryRowWriter writer, int index, Object dbzObj, Schema schema) {
        if (dbzObj instanceof ArrayList) {
            ArrayList<Object> arrayList = (ArrayList<Object>) dbzObj;
            ArrayData arrayData = null;
            ArrayDataSerializer arrayDataSerializer = null;
            switch (schema.valueSchema().type()){
                case STRING:
                    StringData[] stringDataArray = new StringData[arrayList.size()];
                    for (int i = 0;i < arrayList.size(); i++){
                        Object element = arrayList.get(i);
                        stringDataArray[i] = StringData.fromString(element.toString());
                    }
                    arrayData = new GenericArrayData(stringDataArray);
                    arrayDataSerializer = new ArrayDataSerializer(new VarCharType(Integer.MAX_VALUE));
                    break;
                case INT8:
                case INT16:
                case INT32:
                    Object[] array = arrayList.toArray();
                    arrayData = new GenericArrayData(array);
                    arrayDataSerializer =
                            new ArrayDataSerializer(new IntType());
                    break;
                case FLOAT32:
                case FLOAT64:
                    array = arrayList.toArray();
                    arrayDataSerializer =
                            new ArrayDataSerializer(new DoubleType());
                    arrayData = new GenericArrayData(array);
                    break;
            }
            writer.writeArray(index, arrayData, arrayDataSerializer);
        }
    }

    public void writeTimeStamp(BinaryRowWriter writer, int index, Object dbzObj, Schema schema, ZoneId serverTimeZone) {
        TimestampData data = (TimestampData) convertToTimeStamp(dbzObj, schema, serverTimeZone);
        writer.writeTimestamp(index, data, getPrecision(schema));
    }

    public void writeBoolean(BinaryRowWriter writer, int index, Object dbzObj) {
        if (dbzObj instanceof Integer) {
            writer.writeBoolean(index, (Integer) dbzObj != 0);
        } else if (dbzObj instanceof Long) {
            writer.writeBoolean(index, (Long) dbzObj != 0);
        } else if (Character.isDigit(dbzObj.toString().indexOf(0))) {
            writer.writeBoolean(index, Integer.parseInt(dbzObj.toString()) != 0);
        } else {
            writer.writeBoolean(index, Boolean.parseBoolean(dbzObj.toString()));
        }
    }

    public void writeInt(BinaryRowWriter writer, int index, Object dbzObj) {
        if (dbzObj instanceof Integer) {
            writer.writeInt(index, (Integer) dbzObj);
        } else if (dbzObj instanceof Long) {
            writer.writeInt(index, ((Long) dbzObj).intValue());
        } else {
            writer.writeInt(index, Integer.parseInt(dbzObj.toString()));
        }
    }

    public void writeFloat(BinaryRowWriter writer, int index, Object dbzObj) {
        if (dbzObj instanceof Float) {
            writer.writeFloat(index, (Float) dbzObj);
        } else if (dbzObj instanceof Double) {
            writer.writeFloat(index, ((Double) dbzObj).floatValue());
        } else {
            writer.writeFloat(index, Float.parseFloat(dbzObj.toString()));
        }
    }

    public void writeDouble(BinaryRowWriter writer, int index, Object dbzObj) {
        if (dbzObj instanceof Float) {
            writer.writeDouble(index, ((Float) dbzObj).doubleValue());
        } else if (dbzObj instanceof Double) {
            writer.writeDouble(index, (Double) dbzObj);
        } else {
            writer.writeDouble(index, Double.parseDouble(dbzObj.toString()));
        }
    }

    public void writeLong(BinaryRowWriter writer, int index, Object dbzObj) {
        if (dbzObj instanceof Integer) {
            writer.writeLong(index, ((Integer) dbzObj).longValue());
        } else if (dbzObj instanceof Long) {
            writer.writeLong(index, (Long) dbzObj);
        } else {
            writer.writeLong(index, Long.parseLong(dbzObj.toString()));
        }
    }

    public void writeString(BinaryRowWriter writer, int index, Object dbzObj) {
        writer.writeString(index, StringData.fromString(dbzObj.toString()));
    }

    public void writeRow(BinaryRowWriter writer, int index, Object dbzObj) {
        RowData rowData = null;
        if (dbzObj instanceof Struct) {
            Struct struct = (Struct) dbzObj;
            rowData = convertDocumentStruct(struct);
        }
        RowDataSerializer rowDataSerializer = new RowDataSerializer();
        writer.writeRow(index, rowData, rowDataSerializer);
    }

    public void writeBinary(BinaryRowWriter writer, int index, Object dbzObj) {
        if (dbzObj instanceof byte[]) {
            writer.writeBinary(index, (byte[]) dbzObj);
        } else if (dbzObj instanceof ByteBuffer) {
            ByteBuffer byteBuffer = (ByteBuffer) dbzObj;
            byte[] bytes = new byte[byteBuffer.remaining()];
            byteBuffer.get(bytes);
            writer.writeBinary(index, bytes);
        } else {
            throw new UnsupportedOperationException(
                    "Unsupported BYTES value type: " + dbzObj.getClass().getSimpleName());
        }
    }
}
