// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.database

import me.regadpole.config.DatabaseSource
import me.regadpole.plumbot.api.platform.PlatformLogger
import org.spongepowered.configurate.ConfigurationNode
import taboolib.module.database.ColumnTypeSQL
import taboolib.module.database.HostSQL
import taboolib.module.database.SQL

class MySQL(node: ConfigurationNode, logger: PlatformLogger? = null) :
    AbstractBindingDatabase<HostSQL, SQL>(HostSQL(DatabaseSource(node)), BINDING_TABLE_NAME, logger) {

    override fun SQL.configureIdColumn() = id()
    override fun SQL.configureUserIdColumn() = type(ColumnTypeSQL.TEXT)
    override fun SQL.configurePlayerNameColumn() = type(ColumnTypeSQL.VARCHAR, 64)
    override fun SQL.configureTextColumn() = type(ColumnTypeSQL.TEXT)

    /** MySQL 走 `information_schema.columns`（与建索引的探测方式保持一致）。 */
    override fun sourceGroupColumnPresent(connection: java.sql.Connection): Boolean =
        connection.createStatement().use { st ->
            st.executeQuery(
                "SELECT COUNT(*) FROM information_schema.columns " +
                    "WHERE table_schema = DATABASE() AND table_name = '$BINDING_TABLE_NAME' " +
                    "AND column_name = 'source_group'"
            ).use { rs -> rs.next() && rs.getInt(1) > 0 }
        }

    /**
     * MySQL 8 的 `CREATE INDEX` 不支持 `IF NOT EXISTS`，因此先查 `information_schema`
     * 再建索引；整个方法可重复执行。
     */
    override fun createUniquePlayerNameIndex() {
        dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                val alreadyExists = st.executeQuery(
                    "SELECT COUNT(*) FROM information_schema.statistics " +
                        "WHERE table_schema = DATABASE() AND table_name = '$BINDING_TABLE_NAME' " +
                        "AND index_name = 'idx_binding_player_name'"
                ).use { rs -> rs.next() && rs.getInt(1) > 0 }
                if (!alreadyExists) {
                    st.executeUpdate(
                        "CREATE UNIQUE INDEX idx_binding_player_name ON $BINDING_TABLE_NAME (player_name)"
                    )
                }
            }
        }
    }

    /**
     * 历史库的 `user_id` 仍是 `VARCHAR(64)`，这里把它幂等地扩为 `TEXT`。
     *
     * MySQL 8 的 `VARCHAR -> TEXT` 走 COPY 重建并持写锁，首次启动可能慢几秒；
     * 回滚不可逆（一旦写入超过 64 字符的值就无法改回），所以 TEXT 是消除历史隐患
     * 而非当前必需（18-19 位雪花用 64 完全装得下）。迁移失败只告警、不阻断启动。
     */
    override fun ensureWideUserIdColumn() {
        runCatching {
            dataSource.connection.use { conn ->
                val column = readUserIdColumn(conn) ?: return@use
                val dataType = column.dataType
                val hasIndex = hasUserIdIndex(conn)
                if (!WideUserIdSql.shouldAlter(dataType, hasIndex)) {
                    if (!WideUserIdSql.isText(dataType)) {
                        logger?.warn(
                            "[PlumBot-DB] $BINDING_TABLE_NAME.user_id 当前类型=$dataType，最大长度=${column.maxLength ?: "不适用"}，" +
                                "且列上存在索引，跳过 TEXT 迁移以免撞 MySQL ERROR 1170；" +
                                "请确认该索引是否可删除后手工迁移。"
                        )
                    }
                    return@use
                }
                logger?.info(
                    "[PlumBot-DB] $BINDING_TABLE_NAME.user_id 当前类型=$dataType，最大长度=${column.maxLength ?: "不适用"}，开始迁移为 TEXT。"
                )
                conn.createStatement().use { st ->
                    st.executeUpdate(WideUserIdSql.alterStatement(BINDING_TABLE_NAME))
                }
            }
        }.onFailure { error ->
            val stillNotText = runCatching {
                dataSource.connection.use { conn -> readUserIdColumn(conn)?.let { !WideUserIdSql.isText(it.dataType) } ?: false }
            }.getOrDefault(false)
            if (stillNotText) {
                logger?.error(
                    "[PlumBot-DB] $BINDING_TABLE_NAME.user_id 扩大为 TEXT 失败，继续启动（" + error.message + "）"
                )
            }
        }
    }

    private data class UserIdColumn(val dataType: String, val maxLength: Long?)

    private fun readUserIdColumn(connection: java.sql.Connection): UserIdColumn? =
        connection.createStatement().use { st ->
            st.executeQuery(
                "SELECT DATA_TYPE, CHARACTER_MAXIMUM_LENGTH FROM information_schema.columns " +
                    "WHERE table_schema = DATABASE() AND table_name = '$BINDING_TABLE_NAME' " +
                    "AND column_name = 'user_id'"
            ).use { rs ->
                if (!rs.next()) return@use null
                val maxLength = rs.getLong(2).takeUnless { rs.wasNull() }
                UserIdColumn(rs.getString(1), maxLength)
            }
        }

    private fun hasUserIdIndex(connection: java.sql.Connection): Boolean =
        connection.createStatement().use { st ->
            st.executeQuery(
                "SELECT COUNT(*) FROM information_schema.statistics " +
                    "WHERE table_schema = DATABASE() AND table_name = '$BINDING_TABLE_NAME' " +
                    "AND column_name = 'user_id'"
            ).use { rs -> rs.next() && rs.getInt(1) > 0 }
        }
}

/**
 * `user_id` 列宽迁移的纯逻辑（不连库，便于单测分支）。
 */
internal object WideUserIdSql {

    /** 数据类型是否已经是 TEXT（大小写不敏感；`null` 视为未知、不迁移）。 */
    fun isText(dataType: String?): Boolean = dataType?.equals("TEXT", ignoreCase = true) == true

    /** 只有「列存在、尚未是 TEXT 且没有 user_id 索引」时才需要执行 ALTER。 */
    fun shouldAlter(dataType: String?, hasUserIdIndex: Boolean): Boolean =
        dataType != null && !isText(dataType) && !hasUserIdIndex

    /** 生成幂等的列宽迁移语句。 */
    fun alterStatement(tableName: String): String =
        "ALTER TABLE $tableName MODIFY COLUMN user_id TEXT NULL"
}
