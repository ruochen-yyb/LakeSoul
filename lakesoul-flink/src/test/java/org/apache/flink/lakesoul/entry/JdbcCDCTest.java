// SPDX-FileCopyrightText: 2026 LakeSoul Contributors
//
// SPDX-License-Identifier: Apache-2.0

package org.apache.flink.lakesoul.entry;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JdbcCDC#selectChunkKeyColumn} 单测：无主键表快照分片键（scan.incremental.snapshot.chunk.key-column）的选择规则。
 * 分片按 MIN/MAX 范围切分会跳过 NULL，因此必须 NOT NULL；优先数值/时间/定长字符串类型。
 */
public class JdbcCDCTest {

    private static JdbcCDC.MySqlColumnMeta col(String name, String dataType, boolean nullable) {
        return new JdbcCDC.MySqlColumnMeta("t1", name, dataType, nullable, 0);
    }

    @Test
    public void notNullPreferredTypeBeatsNullableVarchar() {
        assertThat(JdbcCDC.selectChunkKeyColumn(Arrays.asList(
                col("name", "varchar", true),
                col("id", "int", false)))).isEqualTo("id");
    }

    @Test
    public void firstNotNullPreferredTypeInOrdinalOrderWins() {
        assertThat(JdbcCDC.selectChunkKeyColumn(Arrays.asList(
                col("created", "datetime", false),
                col("seq", "bigint", false)))).isEqualTo("created");
    }

    @Test
    public void allNullableColumnsYieldsNull() {
        assertThat(JdbcCDC.selectChunkKeyColumn(Arrays.asList(
                col("a", "int", true),
                col("b", "varchar", true)))).isNull();
    }

    @Test
    public void onlyForbiddenNotNullColumnsYieldsNull() {
        assertThat(JdbcCDC.selectChunkKeyColumn(Arrays.asList(
                col("doc", "json", false),
                col("shape", "geometry", false),
                col("payload", "blob", false)))).isNull();
        assertThat(JdbcCDC.selectChunkKeyColumn(Collections.emptyList())).isNull();
    }

    @Test
    public void fallsBackToNotNullColumnOutsideForbiddenList() {
        assertThat(JdbcCDC.selectChunkKeyColumn(Arrays.asList(
                col("doc", "json", false),
                col("memo", "text", false)))).isEqualTo("memo");
    }

    @Test
    public void caseInsensitiveDataTypeMatching() {
        assertThat(JdbcCDC.selectChunkKeyColumn(Collections.singletonList(
                col("ts", "DateTime", false)))).isEqualTo("ts");
    }
}
