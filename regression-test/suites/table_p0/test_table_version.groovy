// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

import org.junit.Assert;

suite("test_table_version") {
    def tableNameNum = "t_test_version_user_num"
    if (isCloudMode()) {
        sql "SET cloud_table_version_cache_ttl_ms=0"
    }
    sql """drop table if exists `${tableNameNum}`"""

    sql """
        CREATE TABLE `${tableNameNum}` (
          `user_id` LARGEINT NOT NULL COMMENT '\"用户id\"',
          `date` DATE NOT NULL COMMENT '\"数据灌入日期时间\"',
          `num` SMALLINT NOT NULL COMMENT '\"数量\"'
        ) ENGINE=OLAP
        DUPLICATE KEY(`user_id`, `date`, `num`)
        COMMENT 'OLAP'
        PARTITION BY RANGE(`date`)
        (PARTITION p201701_1000 VALUES [('0000-01-01'), ('2017-02-01')),
        PARTITION p201702_2000 VALUES [('2017-02-01'), ('2017-03-01')),
        PARTITION p201703_3000 VALUES [('2017-03-01'), ('2017-04-01')),
        PARTITION p201704_all VALUES [('2017-04-01'), ('2017-05-01')))
        DISTRIBUTED BY HASH(`user_id`) BUCKETS 2
        PROPERTIES ('replication_num' = '1') ;
        """

    def dbId = getDbId();
    def oldVersion = 0;
    def visibleVersion = getTableVersion(dbId,tableNameNum);
    assert(oldVersion < visibleVersion);
    oldVersion = visibleVersion;

    sql """
        insert into ${tableNameNum} values(1,"2017-01-15",1);
        """
    visibleVersion = getTableVersion(dbId,tableNameNum);
    assert(oldVersion < visibleVersion);
    oldVersion = visibleVersion;

    sql """
        insert into ${tableNameNum} values(1,"2017-03-15",1);
        """
    visibleVersion = getTableVersion(dbId,tableNameNum);
    assert(oldVersion < visibleVersion);
    oldVersion = visibleVersion;

    // drop an empty partition will not add table version
    sql """
        alter table ${tableNameNum} drop partition p201704_all force;
        """
    visibleVersion = getTableVersion(dbId,tableNameNum);
    assertEquals(oldVersion, visibleVersion);
    oldVersion = visibleVersion;

    // drop an non-empty partition will add table version
    sql """
        alter table ${tableNameNum} drop partition p201703_3000 force;
        """
    visibleVersion = getTableVersion(dbId,tableNameNum);
    assert(oldVersion < visibleVersion);
    oldVersion = visibleVersion;

    def checkVersion = { String statement, boolean grows ->
        def before = getTableVersion(dbId, tableNameNum)
        sql statement
        def after = getTableVersion(dbId, tableNameNum)
        assert (grows ? after > before : after == before) : "$statement ($before -> $after)"
    }
    def alter = "ALTER TABLE $tableNameNum"
    checkVersion("$alter ADD PARTITION p4 VALUES [('2017-04-01'), ('2017-05-01'))", false)
    checkVersion("$alter DROP PARTITION p4", isCloudMode())
    checkVersion("$alter DROP PARTITION p201701_1000", true)
    checkVersion("RECOVER PARTITION p201701_1000 FROM $tableNameNum", true)

    def addTemp = "$alter ADD TEMPORARY PARTITION tp VALUES [('2017-02-01'), ('2017-03-01'))"
    def replace = "$alter REPLACE PARTITION (p201702_2000) WITH TEMPORARY PARTITION (tp)"
    def loadTemp = "INSERT INTO $tableNameNum TEMPORARY PARTITION (tp) VALUES (1, '2017-02-15', 1)"
    checkVersion(addTemp, false)
    checkVersion(replace, isCloudMode()) // empty -> empty
    checkVersion(addTemp, false)
    sql loadTemp
    checkVersion(replace, true)  // empty -> non-empty
    checkVersion(addTemp, false)
    checkVersion(replace, true)  // non-empty -> empty
    checkVersion(addTemp, false)
    sql loadTemp
    checkVersion("$alter DROP TEMPORARY PARTITION tp", true)

    def addMarch = "$alter ADD TEMPORARY PARTITION tp3 VALUES [('2017-03-01'), ('2017-04-01'))"
    def replaceBoth = "$alter REPLACE PARTITION (p201702_2000, p3) WITH TEMPORARY PARTITION (tp, tp3)"
    checkVersion("$alter ADD PARTITION p3 VALUES [('2017-03-01'), ('2017-04-01'))", false)
    checkVersion(addTemp, false)
    checkVersion(addMarch, false)
    checkVersion(replaceBoth, isCloudMode())
    checkVersion(addTemp, false)
    checkVersion(addMarch, false)
    sql "INSERT INTO $tableNameNum TEMPORARY PARTITION (tp3) VALUES (1, '2017-03-15', 1)"
    checkVersion(replaceBoth, true)
    assertEquals(1L, sql("SELECT COUNT(*) FROM $tableNameNum PARTITION (p3)")[0][0])
    checkVersion("$alter DROP PARTITION IF EXISTS absent", false)

    if (!isCloudMode()) {
        def p = (sql_return_maparray "SHOW PARTITIONS FROM $tableNameNum").find { it.PartitionName == "p201701_1000" }
        def admin = "ADMIN SET TABLE $tableNameNum PARTITION VERSION PROPERTIES"
        checkVersion("$admin ('partition_id'='$p.PartitionId', 'visible_version'='$p.VisibleVersion')", false)
        checkVersion("$admin ('partition_id'='$p.PartitionId', 'visible_version'='1')", true)
        checkVersion("$admin ('partition_id'='$p.PartitionId', 'visible_version'='$p.VisibleVersion')", true)
    }
    checkVersion("TRUNCATE TABLE $tableNameNum", true)

    // Compare each table ID with its own version before the name change.
    def other = tableNameNum + "_other"
    sql "DROP TABLE IF EXISTS $other"
    sql "CREATE TABLE $other LIKE $tableNameNum"
    def original = getTableVersion(dbId, tableNameNum)
    def replacement = getTableVersion(dbId, other)
    sql "$alter REPLACE WITH TABLE $other PROPERTIES('swap'='true')"
    assert getTableVersion(dbId, tableNameNum) > replacement
    assert getTableVersion(dbId, other) > original
    replacement = getTableVersion(dbId, other)
    sql "$alter REPLACE WITH TABLE $other PROPERTIES('swap'='false')"
    assert getTableVersion(dbId, tableNameNum) > replacement
    sql "DROP TABLE $tableNameNum"
}
