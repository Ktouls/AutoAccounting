/*
 * Copyright (C) 2025 Ktouls
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.adapter

import kotlinx.coroutines.runBlocking
import net.ankio.auto.BuildConfig
import net.ankio.auto.autoApp
import net.ankio.auto.constant.BookFeatures
import net.ankio.auto.storage.Logger
import net.ankio.shell.Shell
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/**
 * Like记账（com.zyydxs.likejz）适配器。
 *
 * Like记账是 Flutter 应用，不提供公开的 URL Scheme 写账单接口，
 * 因此本适配器通过 Root 权限直接写入其 sqflite 数据库 cost_ledger.db 的 transactions 表。
 *
 * 关键点：
 * - KSU/APatch 环境下 root shell 处于独立挂载命名空间，需通过 nsenter -t <pid> -m 进入
 *   目标 App 的挂载命名空间才能访问 /data/data/<pkg>/databases/ 真实路径与 WAL。
 * - SQL 通过临时文件传给内置 sqlite3，避免命令行参数的长度与转义限制。
 * - 写入采用「只增不改」策略：使用稳定 source_fingerprint 去重，重复记账不会产生两笔。
 */
class LikeJzAdapter : IAppAdapter {

    companion object {
        private const val TAG = "LikeJzAdapter"
        private const val PKG = "com.zyydxs.likejz"
        private const val DB_PATH = "/data/data/$PKG/databases/cost_ledger.db"
        private const val SQLITE_ASSET = "aa_sqlite3_arm64"
        private const val SQLITE_DEST = "/data/local/tmp/aa_sqlite3"
        private const val SQL_DEST = "/data/local/tmp/aa_likejz_sync.sql"
        private const val ACC_SQL_DEST = "/data/local/tmp/aa_likejz_accounts.sql"
        private const val DEFAULT_CLIENT_ID = "1955dd5e-a18e-4cca-b9e9-425f9323095a"
        private const val DEFAULT_LEDGER = "default"
    }

    override val pkg: String get() = PKG
    override val link: String get() = "https://zyydxs.xyz/#top"
    override val icon: String get() = ""
    override val desc: String
        get() = "Like记账：简洁清爽的记账 App。本适配器通过 Root 直写其本地数据库实现自动记账（需 Root）。"
    override val name: String get() = "Like记账"

    override fun features(): List<BookFeatures> = listOf(
        BookFeatures.MULTI_BOOK,
        BookFeatures.ASSET_MANAGE,
        BookFeatures.TAG,
        BookFeatures.FEE,
    )

    override fun supportSyncAssets(): Boolean = false
    override fun syncAssets() {}
    override fun syncWaitBills(billAction: BillAction, bookName: String) {}
    override fun sleep(): Long = 0L

    override fun syncBill(billInfoModel: BillInfoModel) {
        runBlocking {
            try {
                writeBill(billInfoModel)
                AppAdapterManager.markSynced(billInfoModel)
            } catch (e: Exception) {
                Logger.e("$TAG 同步失败: ${billInfoModel.id}", e)
            }
        }
    }

    private suspend fun writeBill(bill: BillInfoModel) {
        // 1. 找到 Like记账 进程
        val pid = findPid()
        if (pid.isNullOrEmpty()) {
            throw IllegalStateException("Like记账 未运行，请先启动它再记账")
        }

        Shell(BuildConfig.APPLICATION_ID).use { shell ->
            // 1. 部署内置 sqlite3（仅首次或版本变化时）
            deploySqlite(shell)

            // 2. 读取 Like记账 的账户表（含识别别名），建立 别名→真实账户名 映射
            val accounts = readAccounts(shell, pid)

            // 3. 把账单里的账户名解析成 Like记账 里真实存在的账户名
            //    （例如 AA 捕获的「零钱」→ Like记账 的「微信」）
            val from = resolveAccount(bill.accountNameFrom, accounts)
            val to = resolveAccount(bill.accountNameTo, accounts)

            // 4. 若是退款，用 Root 反查 Like记账 里的原支出流水 id（用于生成关联退款）
            val refundSource = if (bill.type == BillType.IncomeRefund || bill.type == BillType.Income) {
                findRefundSource(shell, pid, bill, from)
            } else null
            val refundSourceId = refundSource?.first
            Logger.i("$TAG 退款反查原单: ${bill.type} -> $refundSourceId")

            // 5. 构造 SQL 并写入本 App 私有目录（App 自身有写权限）
            val sqlFile = writeSqlFile(buildSql(bill, from, to, refundSourceId, refundSource?.second))

            // 5. 以 root 把 SQL 拷到 /data/local/tmp（App 自身无权直接写该目录，且该路径跨命名空间可见）
            shell.runAsRoot("cp ${shellQuote(sqlFile)} $SQL_DEST && chmod 644 $SQL_DEST")

            // 6. 在目标 App 的挂载命名空间内执行
            val cmd = "nsenter -t $pid -m -- $SQLITE_DEST $DB_PATH < $SQL_DEST"
            val result = shell.runAsRoot(cmd)
            Logger.i("$TAG 写入结果: $result")
            if (result.contains("Error", ignoreCase = true) ||
                result.contains("Parse error", ignoreCase = true)
            ) {
                throw IllegalStateException("写入数据库失败: $result")
            }
        }
    }

    /** 查找 Like记账 主进程 PID。 */
    private suspend fun findPid(): String? = runCatching {
        Shell(BuildConfig.APPLICATION_ID).use { shell ->
            shell.runAsRoot("pidof $PKG | awk '{print \$1}'").trim().ifEmpty { null }
        }
    }.getOrNull()

    /**
     * 退款反查：在 Like记账 库里找对应的原支出流水 id。
     * 匹配条件：支出(is_income=0) + 商户(counterparty)相同 + 金额相同 + 时间在退款前90天内。
     * 优先选时间最近、金额完全一致的一笔。找不到返回 null（降级为普通收入）。
     */
    private suspend fun findRefundSource(
        shell: Shell, pid: String, bill: BillInfoModel, account: String
    ): Pair<String, String>? = runCatching {
        val shop = bill.shopName.ifBlank { bill.cateName }
            .replace("'", "''")
        val amount = safeAmount(bill.money)
        val refundAt = if (bill.time > 0) bill.time else System.currentTimeMillis()
        val windowStart = refundAt - 90L * 24 * 60 * 60 * 1000  // 90 天
        // SQL：按时间倒序，取最近的一笔同商户同金额支出
        val q = "SELECT id || '|' || category FROM transactions WHERE is_income=0 " +
                "AND deleted=0 AND amount=$amount " +
                "AND at_ms >= $windowStart " +
                "AND (counterparty='$shop' OR '$shop' LIKE '%'||counterparty||'%' " +
                "OR counterparty LIKE '%'||'$shop'||'%' OR note LIKE '%'||counterparty||'%') " +
                "ORDER BY at_ms DESC LIMIT 1;"
        val qFile = writeSqlFile(q)
        shell.runAsRoot("cp ${shellQuote(qFile)} $ACC_SQL_DEST && chmod 644 $ACC_SQL_DEST")
        val out = shell.runAsRoot("nsenter -t $pid -m -- $SQLITE_DEST $DB_PATH < $ACC_SQL_DEST").trim()
        val line = out.lines().firstOrNull()?.takeIf { it.isNotBlank() && !it.contains("Error", true) }
            ?: return@runCatching null
        val parts = line.split("|", limit = 2)
        if (parts[0].isBlank()) null else Pair(parts[0], parts.getOrElse(1) { "" })
    }.onFailure { Logger.e("$TAG 退款反查失败", it) }.getOrNull()

    /**
     * 将 APK assets 中的 sqlite3 释放到 /data/local/tmp 并赋可执行权限。
     * 通过校验产物大小避免重复拷贝。
     */
    private suspend fun deploySqlite(shell: Shell) {
        val expectedSize = assetSize()
        val check = shell.runAsRoot("test -x $SQLITE_DEST && stat -c %s $SQLITE_DEST 2>/dev/null || echo 0").trim()
        if (check == expectedSize.toString()) return

        val context = autoApp
        val tmp = File(context.cacheDir, SQLITE_ASSET)
        context.assets.open(SQLITE_ASSET).use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output) }
        }
        shell.runAsRoot("cp ${shellQuote(tmp.absolutePath)} $SQLITE_DEST && chmod 755 $SQLITE_DEST")
        Logger.i("$TAG sqlite3 已部署, size=$expectedSize")
    }

    private fun assetSize(): Int = try {
        autoApp.assets.open(SQLITE_ASSET).use { it.available() }
    } catch (e: Exception) {
        -1
    }

    /** 把 SQL 写到本 App 私有文件，返回路径供 root shell 读取（普通 App 无权写 /data/local/tmp）。 */
    private fun writeSqlFile(sql: String): String {
        val f = File(autoApp.filesDir, "aa_likejz_sync.sql")
        f.writeText(sql, Charsets.UTF_8)
        f.setReadable(true, false)
        return f.absolutePath
    }

    /**
     * 读取 Like记账 当前所有账户名（含 details_json 里的识别别名）。
     * 返回 Set<账户名>，用于把 AA 的账户名匹配到 Like记账 真实账户。
     */
    private suspend fun readAccounts(shell: Shell, pid: String): Map<String, String> {
        val result = runCatching {
            // 用 sqlite3 把账户名 + details_json 里的 recognitionAliases 全部导出（| 分隔）
            val q = "SELECT name || '|' || COALESCE(details_json,'') FROM payment_accounts WHERE deleted=0;"
            val accSqlFile = writeSqlFile(q)
            shell.runAsRoot("cp ${shellQuote(accSqlFile)} $ACC_SQL_DEST && chmod 644 $ACC_SQL_DEST")
            shell.runAsRoot("nsenter -t $pid -m -- $SQLITE_DEST $DB_PATH < $ACC_SQL_DEST")
        }.getOrDefault("")

        // key = 账户名或识别别名，value = 真实账户名
        val map = mutableMapOf<String, String>()
        result.lines().forEach { line ->
            val parts = line.split("|", limit = 2)
            if (parts.isEmpty() || parts[0].isBlank()) return@forEach
            val realName = parts[0].trim()
            map[realName] = realName
            // 解析 details_json 中的 recognitionAliases → 映射到真实账户名
            if (parts.size > 1) {
                Regex("\"recognitionAliases\"\\s*:\\s*\\[([^]]*)]").find(parts[1])?.let { m ->
                    Regex("\"([^\"]+)\"").findAll(m.groupValues[1]).forEach { a ->
                        val alias = a.groupValues[1].trim()
                        if (alias.isNotBlank()) map[alias] = realName
                    }
                }
            }
        }
        Logger.i("$TAG Like账户映射(${map.size}): ${map.entries.take(25)}")
        return map
    }

    /**
     * 把 AA 的账户名解析成 Like记账 里真实存在的账户名。
     * - 精确匹配（账户名或别名）直接返回 Like记账 的真实账户名
     * - 包含匹配（如「微信零钱」「零钱」命中「微信」）返回真实账户名
     * - 匹配不到回退「现金」
     */
    private fun resolveAccount(raw: String, accountMap: Map<String, String>): String {
        if (raw.isBlank()) return "现金"
        val cleaned = raw.trim()
        // 1. 精确命中（账户名或识别别名）→ 返回真实账户名
        accountMap[cleaned]?.let { return it }
        // 2. 包含匹配：映射键被 raw 包含，或 raw 被键包含 → 返回真实账户名
        accountMap.entries.firstOrNull { (key, _) ->
            key.isNotBlank() && (cleaned.contains(key) || key.contains(cleaned))
        }?.let { return it.value }
        // 3. 常见别名兜底归一
        val normalized = when {
            cleaned.contains("零钱") || cleaned.contains("微信") -> "微信"
            cleaned.contains("支付宝") || cleaned.contains("余额宝") -> "支付宝"
            else -> cleaned
        }
        accountMap[normalized]?.let { return it }
        // 4. 回退
        return "现金"
    }

    /** 构造完整 SQL 脚本（含去重判断）。 */
    private fun buildSql(
        bill: BillInfoModel, accountFrom: String, accountTo: String, refundSourceId: String? = null,
        sourceCategory: String? = null
    ): String {
        val nowMs = System.currentTimeMillis()
        val atMs = if (bill.time > 0) bill.time else nowMs
        val clientId = DEFAULT_CLIENT_ID
        val tags = bill.getTagList().joinToString("|")
        val note = buildNote(bill)
        val fingerprint = fingerprint(bill)
        val ledger = if (bill.bookName.isNotBlank() && bill.bookName != "默认账本") {
            DEFAULT_LEDGER // Like记账 目前仅单账本，统一写入 default
        } else DEFAULT_LEDGER

        val sb = StringBuilder()
        sb.append("BEGIN IMMEDIATE;\n")

        if (bill.type == BillType.Transfer) {
            // 转账：成对写入（转出 + 转入），沿用 Like记账 的内部分类标记
            val transferKey = fingerprint
            val amount = safeAmount(bill.money)
            val from = sql(accountFrom)
            val to = sql(accountTo)
            sb.append(insertRow(
                id = sql("aa_to_$transferKey"),
                category = sql("__cost_tx_transfer_out__"),
                amount = amount, isIncome = 0, atMs = atMs,
                note = sql(note), account = from, counterparty = to,
                tags = sql(tags), ledger = sql(ledger), clientId = sql(clientId),
                nowMs = nowMs, fingerprint = sql("txfp_v1_${fingerprint}_out")
            ))
            sb.append(insertRow(
                id = sql("aa_ti_$transferKey"),
                category = sql("__cost_tx_transfer_in__"),
                amount = amount, isIncome = 1, atMs = atMs,
                note = sql(note), account = to, counterparty = from,
                tags = sql(""), ledger = sql(ledger), clientId = sql(clientId),
                nowMs = nowMs, fingerprint = sql("txfp_v1_${fingerprint}_in")
            ))
        } else if (bill.type == BillType.IncomeRefund && !refundSourceId.isNullOrBlank()) {
            // 退款：与 Like记账 原生退款格式完全一致
            //   id = refund_<毫秒时间戳>，note = 〔退款原流水:<base64原单id>〕，sync_rev=1
            //   必须带完整 field_versions，否则 UI 无法解析标记，会把 base64 当文本露出
            val refundId = "refund_$nowMs"
            val sourceB64 = Base64.getEncoder().encodeToString(refundSourceId.toByteArray(Charsets.UTF_8))
            val refundNote = "〔退款原流水:$sourceB64〕"
            val shop = bill.shopName.ifEmpty { bill.cateName }
            val amountStr = safeAmount(bill.money)
            // 按 Like记账 原生退款构造 field_versions（note 各字段 v=1, srv_ms=nowMs）
            val fv = "{" +
                    "\"category\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":\"退款\"}," +
                    "\"amount\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":$amountStr}," +
                    "\"is_income\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":1}," +
                    "\"at_ms\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":$atMs}," +
                    "\"note\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":\"$refundNote\"}," +
                    "\"account_label\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":\"$accountFrom\"}," +
                    "\"counterparty\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":\"$shop\"}," +
                    "\"ledger_id\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":\"$ledger\"}," +
                    "\"at_offset_min\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":480}," +
                    "\"source_fingerprint\":{\"v\":1,\"srv_ms\":$nowMs,\"val\":\"txfp_v1_refund_$fingerprint\"}}"
            sb.append(insertRow(
                id = sql(refundId),
                category = sql("退款"),
                amount = amountStr,
                isIncome = 1, atMs = atMs,
                note = sql(refundNote),
                account = sql(accountFrom),
                counterparty = sql(shop),
                tags = sql(""), ledger = sql(ledger), clientId = sql(clientId),
                nowMs = nowMs, fingerprint = sql("txfp_v1_refund_$fingerprint"),
                syncRev = 1, fieldVersions = sql(fv), dedupeRefund = true
            ))
            // 给原支出打「退款已结束」标记（幂等：用 NOT LIKE 避免重复追加）
            sb.append("UPDATE transactions SET note = note || ' 〔退款已结束〕', sync_rev = 4 " +
                      "WHERE id = ${sql(refundSourceId)} AND note NOT LIKE '%退款已结束%';\n")
        } else {
            val isIncome = when (bill.type) {
                BillType.Income, BillType.IncomeReimbursement, BillType.IncomeRefund,
                BillType.IncomeLending, BillType.IncomeRepayment -> 1
                else -> 0
            }
            sb.append(insertRow(
                id = sql("aa_${fingerprint}"),
                category = sql(
                    if (isIncome == 1 && !sourceCategory.isNullOrBlank()) sourceCategory
                    else bill.cateName.ifEmpty { if (isIncome == 1) "收入进账/其他" else "日常/其他" }
                ),
                amount = safeAmount(bill.money),
                isIncome = isIncome, atMs = atMs,
                note = sql(note),
                account = sql(accountFrom),
                counterparty = sql(bill.shopName.ifEmpty { bill.cateName }),
                tags = sql(tags), ledger = sql(ledger), clientId = sql(clientId),
                nowMs = nowMs, fingerprint = sql("txfp_v1_$fingerprint"),
                dedupeIncome = (isIncome == 1)
            ))
        }
        sb.append("COMMIT;\n")
        return sb.toString()
    }

    /** 生成一行 INSERT（source_fingerprint 唯一索引负责去重）。 */
    private fun insertRow(
        id: String, category: String, amount: String, isIncome: Int, atMs: Long,
        note: String, account: String, counterparty: String, tags: String,
        ledger: String, clientId: String, nowMs: Long, fingerprint: String,
        syncRev: Int = 1, fieldVersions: String = "''", dedupeRefund: Boolean = false, dedupeIncome: Boolean = false
    ): String {
        val offsetMin = 480
        val columns = "(id,category,amount,is_income,at_ms,note,account_label,counterparty,pay_method," +
                "accounting_excluded,ledger_id,sync_rev,upd_ms,tag_label,payer_label,list_amount," +
                "deleted,client_id,at_offset_min,attachment_paths,source_fingerprint,field_versions)"
        val values = "($id,$category,$amount,$isIncome,$atMs,$note,$account,$counterparty,''," +
                "0,$ledger,$syncRev,$nowMs,$tags,'',NULL,0,$clientId,$offsetMin,'',$fingerprint,$fieldVersions)"
        // 退款去重：同一退款常被拼多多通知+微信通知+hook 多渠道重复捕获。
        // 写入前检查近 300 秒是否已有同金额同商户的收入记录，有则跳过整条 INSERT。
        return if (dedupeRefund || dedupeIncome) {
            val guard = " WHERE NOT EXISTS (SELECT 1 FROM transactions t2 WHERE t2.deleted=0 " +
                    "AND t2.is_income=1 AND t2.amount=$amount " +
                    "AND t2.at_ms >= ${atMs - 300_000} AND t2.at_ms <= ${atMs + 300_000} " +
                    "AND (t2.counterparty=$counterparty OR t2.note LIKE '%'||$counterparty||'%'))"
            "INSERT OR IGNORE INTO transactions $columns SELECT ${values.removePrefix("(").removeSuffix(")")}${guard};\n"
        } else {
            "INSERT OR IGNORE INTO transactions $columns VALUES $values;\n"
        }
    }

    /** 备注：保留原始备注 + 商户/商品信息，不追加「计入范围」等内部标记。 */
    private fun buildNote(bill: BillInfoModel): String {
        val parts = mutableListOf<String>()
        if (bill.remark.isNotBlank()) parts.add(bill.remark.trim())
        if (bill.shopItem.isNotBlank() && bill.shopItem != bill.shopName) parts.add(bill.shopItem.trim())
        if (parts.isEmpty() && bill.channel.isNotBlank()) parts.add(bill.channel.trim())
        return parts.joinToString(" ").take(200)
    }

    /** 稳定指纹：同一笔账单重复同步时不会重复入库。 */
    private fun fingerprint(bill: BillInfoModel): String {
        val raw = "${bill.id}|${bill.type}|${bill.money}|${bill.time}|${bill.cateName}|${bill.remark}|${bill.accountNameFrom}|${bill.accountNameTo}"
        val md5 = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return md5.joinToString("") { "%02x".format(it) }
    }

    private fun safeAmount(v: Double): String {
        val s = String.format(Locale.US, "%.2f", kotlin.math.abs(v))
        return if (s == "0.00" && v != 0.0) String.format(Locale.US, "%.4f", kotlin.math.abs(v)) else s
    }

    /** SQLite 字符串字面量转义。 */
    private fun sql(s: String): String = "'" + s.replace("'", "''") + "'"

    /** shell 单引号转义。 */
    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
