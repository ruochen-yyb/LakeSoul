// SPDX-FileCopyrightText: 2026 LakeSoul Contributors
//
// SPDX-License-Identifier: Apache-2.0

package org.apache.flink.lakesoul.types;

import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Decimal;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Schema;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.SchemaBuilder;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Struct;
import io.debezium.data.VariableScaleDecimal;
import io.debezium.data.geometry.Geometry;
import io.debezium.data.geometry.Point;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.StringData;
import org.apache.flink.table.types.logical.BigIntType;
import org.apache.flink.table.types.logical.IntType;
import org.apache.flink.table.types.logical.LogicalType;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.table.types.logical.VarBinaryType;
import org.apache.flink.table.types.logical.VarCharType;
import org.apache.flink.types.RowKind;
import org.junit.Before;
import org.junit.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.apache.flink.lakesoul.tool.LakeSoulDDLSinkOptions.SOURCE_DB_TYPE;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.CDC_CHANGE_COLUMN_DEFAULT;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.SORT_FIELD;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.USE_CDC;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LakeSoulRecordConvert} 单测：类型 STRING 兜底（映射层 + 写入层）与无主键表 uzs_id 注入。
 * 纯 JVM，不需要 Flink 集群 / 原生库。
 */
public class LakeSoulRecordConvertTest {

    private static final byte[] WKB = "POINT(1 2)".getBytes(StandardCharsets.UTF_8);
    private static final byte[] RAW = {1, 2, 3};
    private static final String BIG_DECIMAL_TEXT = "12345678901234567890123456789012345678901";

    private LakeSoulRecordConvert convert;

    @Before
    public void setUp() {
        Configuration conf = new Configuration();
        conf.setBoolean(USE_CDC, true);
        conf.setString(SOURCE_DB_TYPE, "mysql");
        convert = new LakeSoulRecordConvert(conf, "Asia/Shanghai");
    }

    // ------------------------------------------------------------------------
    //  schema / struct helpers
    // ------------------------------------------------------------------------

    /** Kafka Connect Decimal 编码：unscaled BigInteger 的二进制补码字节（与 Decimal.toLogical 互逆）。 */
    private static byte[] decimalBytes(String text, int scale) {
        return new BigDecimal(text).setScale(scale, RoundingMode.UNNECESSARY).unscaledValue().toByteArray();
    }

    private static Schema geometrySchema() {
        return SchemaBuilder.struct().name(Geometry.LOGICAL_NAME).optional()
                .field("wkb", Schema.BYTES_SCHEMA)
                .field("srid", Schema.INT32_SCHEMA)
                .build();
    }

    private static Schema pointSchema() {
        return SchemaBuilder.struct().name(Point.LOGICAL_NAME).optional()
                .field("wkb", Schema.BYTES_SCHEMA)
                .field("srid", Schema.INT32_SCHEMA)
                .build();
    }

    private static Schema decimalSchema(int precision, int scale) {
        return Decimal.builder(scale).parameter("connect.decimal.precision", Integer.toString(precision)).build();
    }

    /** 模拟 Debezium MySQL after schema：正常列 + 各类需兜底的列（DECIMAL / 超精度 DECIMAL / 空间 / 未知类型）。 */
    private static Schema afterSchema() {
        return SchemaBuilder.struct().name("db.t1.After").optional()
                .field("id", Schema.OPTIONAL_INT32_SCHEMA)
                .field("amount", decimalSchema(10, 2))
                .field("big_amount", decimalSchema(65, 0))
                .field("geom", geometrySchema())
                .field("pt", pointSchema())
                .field("unknown", SchemaBuilder.string().name("io.debezium.data.Unknown").optional().build())
                .field("raw", Schema.OPTIONAL_BYTES_SCHEMA)
                .field("Name", Schema.OPTIONAL_STRING_SCHEMA)
                .build();
    }

    private static Schema envelopeSchema(Schema after) {
        Schema source = SchemaBuilder.struct().name("io.debezium.connector.mysql.Source")
                .field("file", Schema.STRING_SCHEMA)
                .field("pos", Schema.INT64_SCHEMA)
                .field("ts_ms", Schema.OPTIONAL_INT64_SCHEMA)
                .build();
        return SchemaBuilder.struct().name("db.t1.Envelope").version(1)
                .field("before", after)
                .field("after", after)
                .field("source", source)
                .field("op", Schema.STRING_SCHEMA)
                .field("ts_ms", Schema.OPTIONAL_INT64_SCHEMA)
                .build();
    }

    private static Struct afterStruct(Schema after) {
        // 本版 shaded Kafka Connect：Decimal 逻辑类型的 Struct 值为 BigDecimal（与 Debezium 生产路径一致）
        return new Struct(after)
                .put("id", 7)
                .put("amount", new BigDecimal("12.34"))
                .put("big_amount", new BigDecimal(BIG_DECIMAL_TEXT))
                .put("geom", new Struct(geometrySchema()).put("wkb", WKB).put("srid", 0))
                .put("pt", new Struct(pointSchema()).put("wkb", WKB).put("srid", 0))
                .put("unknown", "strange")
                .put("raw", RAW)
                .put("Name", "n");
    }

    private static Struct envelope(Schema envelope, Struct after, Struct before, String op) {
        Struct source = new Struct(envelope.field("source").schema())
                .put("file", "binlog.000001")
                .put("pos", 100L)
                .put("ts_ms", 1L);
        return new Struct(envelope)
                .put("op", op)
                .put("before", before)
                .put("after", after)
                .put("source", source)
                .put("ts_ms", 1L);
    }

    private static LogicalType type(RowType rowType, String fieldName) {
        return rowType.getTypeAt(rowType.getFieldIndex(fieldName));
    }

    private static Object read(RowType rowType, RowData row, String fieldName) {
        Object value = RowData.createFieldGetter(type(rowType, fieldName), rowType.getFieldIndex(fieldName))
                .getFieldOrNull(row);
        return value instanceof StringData ? value.toString() : value;
    }

    // ------------------------------------------------------------------------
    //  类型兜底：映射层
    // ------------------------------------------------------------------------

    @Test
    public void unsupportedTypesMapToStringWithoutThrowing() {
        RowType rowType = convert.toFlinkRowType(afterSchema(), false);
        assertThat(rowType.getFieldNames()).containsExactly(
                "id", "amount", "big_amount", "geom", "pt", "unknown", "raw", "name",
                SORT_FIELD, CDC_CHANGE_COLUMN_DEFAULT);
        assertThat(type(rowType, "id")).isInstanceOf(IntType.class);
        // 用户决策：全部 DECIMAL → STRING（含 p>38）
        assertThat(type(rowType, "amount")).isInstanceOf(VarCharType.class);
        assertThat(type(rowType, "big_amount")).isInstanceOf(VarCharType.class);
        // 空间类型 / 未知逻辑类型 → STRING
        assertThat(type(rowType, "geom")).isInstanceOf(VarCharType.class);
        assertThat(type(rowType, "pt")).isInstanceOf(VarCharType.class);
        assertThat(type(rowType, "unknown")).isInstanceOf(VarCharType.class);
        // 正常类型不变：BYTES 无 length 参数时长度取 MAX，不抛 NPE
        assertThat(type(rowType, "raw")).isInstanceOf(VarBinaryType.class);
        assertThat(((VarBinaryType) type(rowType, "raw")).getLength()).isEqualTo(Integer.MAX_VALUE);
        // mysql 字段名小写化保持原有行为
        assertThat(type(rowType, "name")).isInstanceOf(VarCharType.class);
        assertThat(type(rowType, SORT_FIELD)).isInstanceOf(BigIntType.class);
    }

    @Test
    public void primitiveMapAndVariableScaleDecimalMapToString() {
        Schema map = SchemaBuilder.map(Schema.STRING_SCHEMA, Schema.STRING_SCHEMA).optional().build();
        assertThat(convert.convertToLogical(map, true)).isInstanceOf(VarCharType.class);

        Schema variableScaleDecimal = SchemaBuilder.struct().name(VariableScaleDecimal.LOGICAL_NAME).optional()
                .field("scale", Schema.INT32_SCHEMA)
                .field("value", decimalSchema(38, 0))
                .build();
        assertThat(convert.convertToLogical(variableScaleDecimal, true)).isInstanceOf(VarCharType.class);
    }

    // ------------------------------------------------------------------------
    //  类型兜底：写入层（与映射层联动）
    // ------------------------------------------------------------------------

    @Test
    public void fallbackColumnsAreWrittenAsText() throws Exception {
        Schema after = afterSchema();
        RowType rowType = convert.toFlinkRowType(after, false);
        RowData row = convert.convert(afterStruct(after), after, RowKind.INSERT, 99L);

        assertThat(row.getArity()).isEqualTo(after.fields().size() + 2);
        assertThat(read(rowType, row, "id")).isEqualTo(7);
        // DECIMAL → toPlainString 明文数字串（不是 Base64、不是科学计数法）
        assertThat(read(rowType, row, "amount")).isEqualTo("12.34");
        assertThat(read(rowType, row, "big_amount")).isEqualTo(BIG_DECIMAL_TEXT);
        // Geometry / Point → wkb 的 Base64
        String wkbBase64 = Base64.getEncoder().encodeToString(WKB);
        assertThat(read(rowType, row, "geom")).isEqualTo(wkbBase64);
        assertThat(read(rowType, row, "pt")).isEqualTo(wkbBase64);
        assertThat(read(rowType, row, "unknown")).isEqualTo("strange");
        // 正常 BYTES 仍按二进制写入
        assertThat(read(rowType, row, "raw")).isEqualTo(RAW);
        assertThat(read(rowType, row, "name")).isEqualTo("n");
        assertThat(read(rowType, row, SORT_FIELD)).isEqualTo(99L);
        assertThat(read(rowType, row, CDC_CHANGE_COLUMN_DEFAULT)).isEqualTo("insert");
    }

    @Test
    public void fallbackTextHandlesDecimalBytesBinaryAndPlainValues() {
        // 生产路径：BigDecimal → toPlainString（不走科学计数法）
        assertThat(decimalText(new BigDecimal("0.0000001"), decimalSchema(10, 7)))
                .isEqualTo("0.0000001");
        // 兼容路径：Kafka Connect Decimal 编码字节 → toLogical → toPlainString
        assertThat(decimalText(decimalBytes("12.34", 2), decimalSchema(10, 2)))
                .isEqualTo("12.34");
        assertThat(LakeSoulRecordConvert.toFallbackText(RAW, Schema.OPTIONAL_BYTES_SCHEMA))
                .isEqualTo(Base64.getEncoder().encodeToString(RAW));
        assertThat(LakeSoulRecordConvert.toFallbackText(ByteBuffer.wrap(RAW), Schema.OPTIONAL_BYTES_SCHEMA))
                .isEqualTo(Base64.getEncoder().encodeToString(RAW));
        assertThat(LakeSoulRecordConvert.toFallbackText(42, Schema.OPTIONAL_INT32_SCHEMA)).isEqualTo("42");
    }

    private static String decimalText(Object value, Schema schema) {
        return LakeSoulRecordConvert.toFallbackText(value, schema);
    }

    // ------------------------------------------------------------------------
    //  无主键表：uzs_id 注入
    // ------------------------------------------------------------------------

    @Test
    public void uzsIdFallbackPrependsNotNullStringKeyColumn() throws Exception {
        Schema after = afterSchema();
        RowType rowType = convert.toFlinkRowType(after, false, true);
        assertThat(rowType.getFieldNames().get(0)).isEqualTo(LakeSoulRecordConvert.UZS_ID_COLUMN);
        assertThat(rowType.getTypeAt(0)).isEqualTo(new VarCharType(false, Integer.MAX_VALUE));
        assertThat(rowType.getFieldNames()).containsExactly(
                "uzs_id", "id", "amount", "big_amount", "geom", "pt", "unknown", "raw", "name",
                SORT_FIELD, CDC_CHANGE_COLUMN_DEFAULT);

        RowData row = convert.convert(afterStruct(after), after, RowKind.INSERT, 5L, true);
        assertThat(row.getArity()).isEqualTo(after.fields().size() + 3);
        String uuid = (String) read(rowType, row, "uzs_id");
        assertThat(uuid).hasSize(36);
        assertThat(read(rowType, row, "id")).isEqualTo(7);
        assertThat(read(rowType, row, "amount")).isEqualTo("12.34");
        assertThat(read(rowType, row, SORT_FIELD)).isEqualTo(5L);
        assertThat(read(rowType, row, CDC_CHANGE_COLUMN_DEFAULT)).isEqualTo("insert");
    }

    @Test
    public void noPkTableUpdateBecomesInsertAndDeleteIsDropped() throws Exception {
        Schema after = afterSchema();
        Schema envelope = envelopeSchema(after);
        TableId tableId = new TableId("lakesoul", "db", "t1");

        LakeSoulRowDataWrapper update = convert.toLakeSoulDataType(
                envelope, envelope(envelope, afterStruct(after), afterStruct(after), "u"), tableId, 1L, 10L, true);
        assertThat(update.getOp()).isEqualTo("insert");
        assertThat(update.getAfter().getRowKind()).isEqualTo(RowKind.INSERT);
        assertThat(update.getAfterType().getFieldNames().get(0)).isEqualTo(LakeSoulRecordConvert.UZS_ID_COLUMN);
        assertThat(read(update.getAfterType(), update.getAfter(), CDC_CHANGE_COLUMN_DEFAULT)).isEqualTo("insert");

        assertThat(convert.toLakeSoulDataType(
                envelope, envelope(envelope, afterStruct(after), null, "d"), tableId, 1L, 10L, true)).isNull();

        // 非兜底表（有主键）行为不变：update 仍为 update，delete 仍为 delete，不注入 uzs_id
        LakeSoulRowDataWrapper normalUpdate = convert.toLakeSoulDataType(
                envelope, envelope(envelope, afterStruct(after), afterStruct(after), "u"), tableId, 1L, 10L);
        assertThat(normalUpdate.getOp()).isEqualTo("update");
        assertThat(normalUpdate.getAfterType().getFieldNames()).doesNotContain(LakeSoulRecordConvert.UZS_ID_COLUMN);
        LakeSoulRowDataWrapper normalDelete = convert.toLakeSoulDataType(
                envelope, envelope(envelope, afterStruct(after), afterStruct(after), "d"), tableId, 1L, 10L);
        assertThat(normalDelete.getOp()).isEqualTo("delete");
        assertThat(normalDelete.getBefore().getRowKind()).isEqualTo(RowKind.DELETE);
    }
}
