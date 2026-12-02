// SPDX-FileCopyrightText: 2026 LakeSoul Contributors
//
// SPDX-License-Identifier: Apache-2.0

package org.apache.flink.lakesoul.types;

import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Schema;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.SchemaBuilder;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.data.Struct;
import com.ververica.cdc.connectors.shaded.org.apache.kafka.connect.source.SourceRecord;
import org.apache.flink.configuration.Configuration;
import org.junit.Before;
import org.junit.Test;

import static org.apache.flink.lakesoul.tool.LakeSoulDDLSinkOptions.SOURCE_DB_TYPE;
import static org.apache.flink.lakesoul.tool.LakeSoulSinkOptions.USE_CDC;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BinarySourceRecord#fromMysqlSourceRecord} 单测：无主键表（Debezium 不产生 key schema）走 uzs_id 兜底，
 * 有主键表行为不变。纯 JVM。
 */
public class BinarySourceRecordTest {

    private LakeSoulRecordConvert convert;

    @Before
    public void setUp() {
        Configuration conf = new Configuration();
        conf.setBoolean(USE_CDC, true);
        conf.setString(SOURCE_DB_TYPE, "mysql");
        convert = new LakeSoulRecordConvert(conf, "Asia/Shanghai");
    }

    private static Schema afterSchema() {
        return SchemaBuilder.struct().name("db.t1.After").optional()
                .field("id", Schema.OPTIONAL_INT32_SCHEMA)
                .field("Name", Schema.OPTIONAL_STRING_SCHEMA)
                .build();
    }

    private static Schema envelopeSchema() {
        Schema after = afterSchema();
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

    private static Struct envelopeValue(Schema envelope, String op) {
        Struct after = new Struct(envelope.field("after").schema()).put("id", 7).put("Name", "n");
        // Debezium 在 binlog_row_image=FULL 下 update/delete 携带 before 镜像；有主键表 update 需要 before
        Struct before = ("u".equals(op) || "d".equals(op))
                ? new Struct(envelope.field("before").schema()).put("id", 7).put("Name", "old")
                : null;
        Struct source = new Struct(envelope.field("source").schema())
                .put("file", "binlog.000001").put("pos", 100L).put("ts_ms", 1L);
        return new Struct(envelope).put("op", op).put("before", before).put("after", after)
                .put("source", source).put("ts_ms", 1L);
    }

    @Test
    public void recordWithoutKeySchemaUsesUzsIdFallback() throws Exception {
        Schema envelope = envelopeSchema();
        // 无主键表：Debezium 的 key schema 为 null
        SourceRecord record = new SourceRecord(null, null, "db.t1", null, null, envelope, envelopeValue(envelope, "c"));

        BinarySourceRecord rec = BinarySourceRecord.fromMysqlSourceRecord(record, convert, "/tmp/lakesoul-ut");

        assertThat(rec).isNotNull();
        assertThat(rec.isDDLRecord()).isFalse();
        assertThat(rec.getPrimaryKeys()).containsExactly(LakeSoulRecordConvert.UZS_ID_COLUMN);
        assertThat(rec.getData().getOp()).isEqualTo("insert");
        assertThat(rec.getData().getAfterType().getFieldNames())
                .containsExactly("uzs_id", "id", "name", "__sort_filed__", "rowKinds");
        assertThat(rec.getData().getAfterType().getTypeAt(0).isNullable()).isFalse();
        assertThat(rec.getTableLocation()).endsWith("/db/t1");
    }

    @Test
    public void noPkUpdateIsAppendInsertWithNewUzsId() throws Exception {
        Schema envelope = envelopeSchema();
        SourceRecord record = new SourceRecord(null, null, "db.t1", null, null, envelope, envelopeValue(envelope, "u"));
        BinarySourceRecord rec = BinarySourceRecord.fromMysqlSourceRecord(record, convert, "/tmp/lakesoul-ut");
        assertThat(rec.getData().getOp()).isEqualTo("insert");
        assertThat(rec.getData().getAfter().getRowKind())
                .isEqualTo(org.apache.flink.types.RowKind.INSERT);
    }

    @Test
    public void noPkDeleteIsDropped() throws Exception {
        Schema envelope = envelopeSchema();
        SourceRecord record = new SourceRecord(null, null, "db.t1", null, null, envelope, envelopeValue(envelope, "d"));
        assertThat(BinarySourceRecord.fromMysqlSourceRecord(record, convert, "/tmp/lakesoul-ut")).isNull();
    }

    @Test
    public void keyedRecordKeepsSourcePrimaryKeyWithoutUzsId() throws Exception {
        Schema envelope = envelopeSchema();
        Schema keySchema = SchemaBuilder.struct().name("db.t1.KeyValue").field("ID", Schema.INT32_SCHEMA).build();
        SourceRecord record = new SourceRecord(null, null, "db.t1", keySchema, new Struct(keySchema).put("ID", 1),
                envelope, envelopeValue(envelope, "u"));

        BinarySourceRecord rec = BinarySourceRecord.fromMysqlSourceRecord(record, convert, "/tmp/lakesoul-ut");

        // mysql 主键列名小写化保持原有行为
        assertThat(rec.getPrimaryKeys()).containsExactly("id");
        assertThat(rec.getData().getOp()).isEqualTo("update");
        assertThat(rec.getData().getAfterType().getFieldNames())
                .containsExactly("id", "name", "__sort_filed__", "rowKinds");
    }
}
