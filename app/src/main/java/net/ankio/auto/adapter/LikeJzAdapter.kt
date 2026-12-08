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

    // Like记账 本地识别规则（关键词→分类，isIncome）+ 电商补充
    private val CATEGORY_RULES = arrayOf(
        Triple("通勤", 0, "交通"),
        Triple("乘车码", 0, "交通/公交车"),
        Triple("公交", 0, "交通/公交车"),
        Triple("琴岛通", 0, "交通/公交车"),
        Triple("地铁", 0, "交通/地铁"),
        Triple("4s", 0, "交通/汽车"),
        Triple("etc", 0, "交通/汽车"),
        Triple("中石化", 0, "交通/汽车"),
        Triple("中石油", 0, "交通/汽车"),
        Triple("保养", 0, "交通/汽车"),
        Triple("停车", 0, "交通/汽车"),
        Triple("出租车", 0, "交通/汽车"),
        Triple("加油", 0, "交通/汽车"),
        Triple("快车", 0, "交通/汽车"),
        Triple("打车", 0, "交通/汽车"),
        Triple("洗车", 0, "交通/汽车"),
        Triple("滴滴", 0, "交通/汽车"),
        Triple("网约", 0, "交通/汽车"),
        Triple("车辆", 0, "交通/汽车"),
        Triple("车险", 0, "交通/汽车"),
        Triple("轮胎", 0, "交通/汽车"),
        Triple("过路费", 0, "交通/汽车"),
        Triple("高德打车", 0, "交通/汽车"),
        Triple("高速", 0, "交通/汽车"),
        Triple("12306", 0, "交通/火车"),
        Triple("火车", 0, "交通/火车"),
        Triple("铁路", 0, "交通/火车"),
        Triple("高铁", 0, "交通/火车"),
        Triple("机票", 0, "交通/飞机"),
        Triple("民航", 0, "交通/飞机"),
        Triple("航旅", 0, "交通/飞机"),
        Triple("飞机", 0, "交通/飞机"),
        Triple("信用卡还款", 0, "其他"),
        Triple("借予", 0, "其他"),
        Triple("借出", 0, "其他"),
        Triple("借呗", 0, "其他"),
        Triple("借款", 0, "其他"),
        Triple("借给", 0, "其他"),
        Triple("借钱", 0, "其他"),
        Triple("偿还", 0, "其他"),
        Triple("微粒贷", 0, "其他"),
        Triple("暂借", 0, "其他"),
        Triple("欠条", 0, "其他"),
        Triple("结清", 0, "其他"),
        Triple("花呗", 0, "其他"),
        Triple("贷款", 0, "其他"),
        Triple("还信用卡", 0, "其他"),
        Triple("还借款", 0, "其他"),
        Triple("还欠", 0, "其他"),
        Triple("还款", 0, "其他"),
        Triple("还清", 0, "其他"),
        Triple("还账", 0, "其他"),
        Triple("还贷", 0, "其他"),
        Triple("还钱", 0, "其他"),
        Triple("医疗", 0, "医疗"),
        Triple("买药", 0, "医疗/药品"),
        Triple("药店", 0, "医疗/药品"),
        Triple("中医", 0, "医疗/门诊"),
        Triple("体检", 0, "医疗/门诊"),
        Triple("医院", 0, "医疗/门诊"),
        Triple("挂号", 0, "医疗/门诊"),
        Triple("牙科", 0, "医疗/门诊"),
        Triple("诊所", 0, "医疗/门诊"),
        Triple("bilibili", 0, "娱乐"),
        Triple("优酷", 0, "娱乐"),
        Triple("哔哩", 0, "娱乐"),
        Triple("演出", 0, "娱乐"),
        Triple("演唱会", 0, "娱乐"),
        Triple("爱奇艺", 0, "娱乐"),
        Triple("网易云", 0, "娱乐"),
        Triple("腾讯视频", 0, "娱乐"),
        Triple("芒果", 0, "娱乐"),
        Triple("话剧", 0, "娱乐"),
        Triple("音乐", 0, "娱乐"),
        Triple("ktv", 0, "娱乐/KTV"),
        Triple("steam", 0, "娱乐/游戏"),
        Triple("原神", 0, "娱乐/游戏"),
        Triple("和平精英", 0, "娱乐/游戏"),
        Triple("游戏", 0, "娱乐/游戏"),
        Triple("点卡", 0, "娱乐/游戏"),
        Triple("王者", 0, "娱乐/游戏"),
        Triple("网易游戏", 0, "娱乐/游戏"),
        Triple("淘票票", 0, "娱乐/电影"),
        Triple("猫眼", 0, "娱乐/电影"),
        Triple("电影", 0, "娱乐/电影"),
        Triple("健身", 0, "娱乐/运动"),
        Triple("健身房", 0, "娱乐/运动"),
        Triple("游泳", 0, "娱乐/运动"),
        Triple("瑜伽", 0, "娱乐/运动"),
        Triple("羽毛球", 0, "娱乐/运动"),
        Triple("运动", 0, "娱乐/运动"),
        Triple("学习", 0, "学习"),
        Triple("樊登", 0, "学习"),
        Triple("知乎", 0, "学习"),
        Triple("书店", 0, "学习/书籍"),
        Triple("图书", 0, "学习/书籍"),
        Triple("当当", 0, "学习/书籍"),
        Triple("培训", 0, "学习/培训"),
        Triple("课程", 0, "学习/培训"),
        Triple("驾校", 0, "学习/培训"),
        Triple("学费", 0, "学习/学费"),
        Triple("考试", 0, "学习/考试"),
        Triple("兼职", 1, "收入进账/兼职外快"),
        Triple("劳务", 1, "收入进账/兼职外快"),
        Triple("咨询", 1, "收入进账/兼职外快"),
        Triple("外快", 1, "收入进账/兼职外快"),
        Triple("稿费", 1, "收入进账/兼职外快"),
        Triple("稿酬", 1, "收入进账/兼职外快"),
        Triple("讲课", 1, "收入进账/兼职外快"),
        Triple("跑腿", 1, "收入进账/兼职外快"),
        Triple("零工", 1, "收入进账/兼职外快"),
        Triple("顾问", 1, "收入进账/兼职外快"),
        Triple("余额宝", 1, "收入进账/利息"),
        Triple("利息", 1, "收入进账/利息"),
        Triple("分红", 1, "收入进账/基金"),
        Triple("基金", 1, "收入进账/基金"),
        Triple("收益到账", 1, "收入进账/基金"),
        Triple("理财", 1, "收入进账/基金"),
        Triple("奖金", 1, "收入进账/奖金"),
        Triple("季度奖", 1, "收入进账/奖金"),
        Triple("年终", 1, "收入进账/奖金"),
        Triple("绩效", 1, "收入进账/奖金"),
        Triple("代发", 1, "收入进账/工资薪水"),
        Triple("发薪", 1, "收入进账/工资薪水"),
        Triple("工资", 1, "收入进账/工资薪水"),
        Triple("月薪", 1, "收入进账/工资薪水"),
        Triple("薪水", 1, "收入进账/工资薪水"),
        Triple("薪资", 1, "收入进账/工资薪水"),
        Triple("借入", 1, "收入进账/应收款"),
        Triple("借款", 1, "收入进账/应收款"),
        Triple("归还", 1, "收入进账/应收款"),
        Triple("收到借款", 1, "收入进账/应收款"),
        Triple("收回借款", 1, "收入进账/应收款"),
        Triple("收回欠款", 1, "收入进账/应收款"),
        Triple("还我", 1, "收入进账/应收款"),
        Triple("还款", 1, "收入进账/应收款"),
        Triple("还钱", 1, "收入进账/应收款"),
        Triple("垫付返还", 1, "收入进账/报销款"),
        Triple("报销", 1, "收入进账/报销款"),
        Triple("人情", 1, "收入进账/礼金"),
        Triple("份子", 1, "收入进账/礼金"),
        Triple("收礼", 1, "收入进账/礼金"),
        Triple("礼金", 1, "收入进账/礼金"),
        Triple("随礼", 1, "收入进账/礼金"),
        Triple("出租", 1, "收入进账/租金"),
        Triple("房租收入", 1, "收入进账/租金"),
        Triple("租金", 1, "收入进账/租金"),
        Triple("压岁", 1, "收入进账/红包"),
        Triple("收到红包", 1, "收入进账/红包"),
        Triple("收红包", 1, "收入进账/红包"),
        Triple("红包", 1, "收入进账/红包"),
        Triple("股票", 1, "收入进账/股票"),
        Triple("证券", 1, "收入进账/股票"),
        Triple("退回", 1, "收入进账/退款返款"),
        Triple("退款", 1, "收入进账/退款返款"),
        Triple("退货退款", 1, "收入进账/退款返款"),
        Triple("度假", 0, "旅游"),
        Triple("携程", 0, "旅游"),
        Triple("旅游", 0, "旅游"),
        Triple("旅行", 0, "旅游"),
        Triple("客栈", 0, "旅游/酒店住宿"),
        Triple("民宿", 0, "旅游/酒店住宿"),
        Triple("酒店", 0, "旅游/酒店住宿"),
        Triple("景区", 0, "旅游/门票"),
        Triple("门票", 0, "旅游/门票"),
        Triple("供暖", 0, "日常"),
        Triple("兽医", 0, "日常"),
        Triple("取暖", 0, "日常"),
        Triple("宠物", 0, "日常"),
        Triple("房东", 0, "日常"),
        Triple("房租", 0, "日常"),
        Triple("房贷", 0, "日常"),
        Triple("按揭", 0, "日常"),
        Triple("暖气", 0, "日常"),
        Triple("月供", 0, "日常"),
        Triple("气费", 0, "日常"),
        Triple("燃气", 0, "日常"),
        Triple("物业", 0, "日常"),
        Triple("狗粮", 0, "日常"),
        Triple("猫砂", 0, "日常"),
        Triple("猫粮", 0, "日常"),
        Triple("租金", 0, "日常"),
        Triple("宽带", 0, "日常/宽带"),
        Triple("日用品", 0, "日常/日用品"),
        Triple("纸巾", 0, "日常/日用品"),
        Triple("水费", 0, "日常/水费"),
        Triple("国网", 0, "日常/电费"),
        Triple("电费", 0, "日常/电费"),
        Triple("中国电信", 0, "日常/通讯"),
        Triple("中国移动", 0, "日常/通讯"),
        Triple("中国联通", 0, "日常/通讯"),
        Triple("充值中心", 0, "日常/通讯"),
        Triple("流量", 0, "日常/通讯"),
        Triple("话费", 0, "日常/通讯"),
        Triple("乔迁", 0, "社交"),
        Triple("份子", 0, "社交"),
        Triple("礼金", 0, "社交"),
        Triple("红包", 0, "社交"),
        Triple("请客", 0, "社交"),
        Triple("送礼", 0, "社交"),
        Triple("随礼", 0, "社交"),
        Triple("化妆品", 0, "美妆"),
        Triple("美妆", 0, "美妆"),
        Triple("香水", 0, "美妆"),
        Triple("口红", 0, "美妆/口红"),
        Triple("护肤", 0, "美妆/护肤品"),
        Triple("面膜", 0, "美妆/面膜"),
        Triple("家居", 0, "装修"),
        Triple("装修", 0, "装修"),
        Triple("家具", 0, "装修/家具"),
        Triple("五金", 0, "装修/装修材料"),
        Triple("京东", 0, "购物"),
        Triple("商场", 0, "购物"),
        Triple("奶粉", 0, "购物"),
        Triple("婴儿", 0, "购物"),
        Triple("宝宝", 0, "购物"),
        Triple("家电", 0, "购物"),
        Triple("尿不湿", 0, "购物"),
        Triple("屈臣氏", 0, "购物"),
        Triple("母婴", 0, "购物"),
        Triple("百货", 0, "购物"),
        Triple("华为商城", 0, "购物/数码"),
        Triple("小米商城", 0, "购物/数码"),
        Triple("手机", 0, "购物/数码"),
        Triple("数码", 0, "购物/数码"),
        Triple("电脑", 0, "购物/数码"),
        Triple("耳机", 0, "购物/数码"),
        Triple("uniqlo", 0, "购物/服饰"),
        Triple("zara", 0, "购物/服饰"),
        Triple("优衣库", 0, "购物/服饰"),
        Triple("包包", 0, "购物/服饰"),
        Triple("手提包", 0, "购物/服饰"),
        Triple("服饰", 0, "购物/服饰"),
        Triple("皮鞋", 0, "购物/服饰"),
        Triple("背包", 0, "购物/服饰"),
        Triple("衣服", 0, "购物/服饰"),
        Triple("运动鞋", 0, "购物/服饰"),
        Triple("鞋子", 0, "购物/服饰"),
        Triple("京东超市", 0, "购物/超市"),
        Triple("便利店", 0, "购物/超市"),
        Triple("多点", 0, "购物/超市"),
        Triple("山姆", 0, "购物/超市"),
        Triple("永辉", 0, "购物/超市"),
        Triple("沃尔玛", 0, "购物/超市"),
        Triple("盒马", 0, "购物/超市"),
        Triple("超市", 0, "购物/超市"),
        Triple("kfc", 0, "餐饮"),
        Triple("咖啡", 0, "餐饮"),
        Triple("外卖", 0, "餐饮"),
        Triple("小吃", 0, "餐饮"),
        Triple("干果", 0, "餐饮"),
        Triple("快餐", 0, "餐饮"),
        Triple("拉面", 0, "餐饮"),
        Triple("星巴克", 0, "餐饮"),
        Triple("水果", 0, "餐饮"),
        Triple("汉堡", 0, "餐饮"),
        Triple("烘焙", 0, "餐饮"),
        Triple("烧烤", 0, "餐饮"),
        Triple("熟食", 0, "餐饮"),
        Triple("瑞幸", 0, "餐饮"),
        Triple("美团", 0, "餐饮"),
        Triple("肯德基", 0, "餐饮"),
        Triple("薯片", 0, "餐饮"),
        Triple("蛋糕", 0, "餐饮"),
        Triple("零食", 0, "餐饮"),
        Triple("面包", 0, "餐饮"),
        Triple("面馆", 0, "餐饮"),
        Triple("食堂", 0, "餐饮"),
        Triple("餐厅", 0, "餐饮"),
        Triple("餐饮", 0, "餐饮"),
        Triple("饭馆", 0, "餐饮"),
        Triple("饼干", 0, "餐饮"),
        Triple("饿了么", 0, "餐饮"),
        Triple("馄饨", 0, "餐饮"),
        Triple("麦当劳", 0, "餐饮"),
        Triple("中餐", 0, "餐饮/午餐"),
        Triple("午餐", 0, "餐饮/午餐"),
        Triple("午饭", 0, "餐饮/午餐"),
        Triple("夜宵", 0, "餐饮/夜宵"),
        Triple("宵夜", 0, "餐饮/夜宵"),
        Triple("coco", 0, "餐饮/奶茶"),
        Triple("喜茶", 0, "餐饮/奶茶"),
        Triple("奶茶", 0, "餐饮/奶茶"),
        Triple("茶饮", 0, "餐饮/奶茶"),
        Triple("蜜雪", 0, "餐饮/奶茶"),
        Triple("早餐", 0, "餐饮/早餐"),
        Triple("晚餐", 0, "餐饮/晚餐"),
        Triple("晚饭", 0, "餐饮/晚餐"),
        Triple("拼多多", 0, "购物"),
        Triple("淘宝", 0, "购物"),
        Triple("天猫", 0, "购物"),
        Triple("京东", 0, "购物"),
        Triple("唯品会", 0, "购物"),
        Triple("抖音商城", 0, "购物"),
        Triple("美团", 0, "餐饮"),
        Triple("饿了么", 0, "餐饮"),
    )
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
                    if (isIncome == 1 && !sourceCategory.isNullOrBlank() &&
                        sourceCategory !in listOf("其他", "其它")) sourceCategory
                    else resolveCategory(bill.cateName, bill.shopName, isIncome == 1)
                ),
                amount = safeAmount(bill.money),
                isIncome = isIncome, atMs = atMs,
                note = sql(note),
                account = sql(accountFrom),
                counterparty = sql(bill.shopName.ifEmpty { bill.cateName }),
                tags = sql(tags), ledger = sql(ledger), clientId = sql(clientId),
                nowMs = nowMs, fingerprint = sql("txfp_v1_$fingerprint"),
                dedupeIncome = true,
                dedupeLong = (isIncome == 1 && (
                    bill.shopName.contains("拼多多") || bill.shopName.contains("淘宝") ||
                    bill.shopName.contains("天猫") || bill.shopName.contains("京东") ||
                    bill.shopName.contains("退款") || bill.remark.contains("退款") ||
                    bill.cateName.contains("退款")))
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
        syncRev: Int = 1, fieldVersions: String = "''", dedupeRefund: Boolean = false, dedupeIncome: Boolean = false, dedupeLong: Boolean = false
    ): String {
        val offsetMin = 480
        val columns = "(id,category,amount,is_income,at_ms,note,account_label,counterparty,pay_method," +
                "accounting_excluded,ledger_id,sync_rev,upd_ms,tag_label,payer_label,list_amount," +
                "deleted,client_id,at_offset_min,attachment_paths,source_fingerprint,field_versions)"
        val values = "($id,$category,$amount,$isIncome,$atMs,$note,$account,$counterparty,''," +
                "0,$ledger,$syncRev,$nowMs,$tags,'',NULL,0,$clientId,$offsetMin,'',$fingerprint,$fieldVersions)"
        // 退款去重：同一退款常被拼多多通知+微信通知+hook 多渠道重复捕获。
        // 写入前检查近 300 秒是否已有同金额同商户的收入记录，有则跳过整条 INSERT。
        return if (dedupeRefund || dedupeIncome || dedupeLong) {
            // 退款通知可能延迟半小时甚至更久才到，用长窗口（24小时）；普通收支用 300 秒短窗口。
            // 同金额、同收支方向视为重复；不比较商户名（多渠道商户名可能不同）。
            val window = if (dedupeRefund || dedupeLong) 24L * 60 * 60 * 1000 else 300_000L
            val guard = " WHERE NOT EXISTS (SELECT 1 FROM transactions t2 WHERE t2.deleted=0 " +
                    "AND t2.is_income=$isIncome AND t2.amount=$amount " +
                    "AND t2.at_ms >= ${atMs - window} AND t2.at_ms <= ${atMs + window})"
            "INSERT OR IGNORE INTO transactions $columns SELECT ${values.removePrefix("(").removeSuffix(")")}${guard};\n"
        } else {
            "INSERT OR IGNORE INTO transactions $columns VALUES $values;\n"
        }
    }

    /**
     * 分类兜底：AA 的 AI 常把消费识别成"其他"，这里按 Like记账 本地规则补分类。
     * 仅当 cateName 为空/其他/其它时才用，不覆盖 AI 给出的有效分类。
     */
    private fun resolveCategory(cateName: String, shopName: String, isIncome: Boolean): String {
        val c = cateName.trim()
        if (c.isNotBlank() && c != "其他" && c != "其它") return c
        val text = (shopName + " " + cateName).lowercase()
        val wantIncome = if (isIncome) 1 else 0
        val matched = CATEGORY_RULES
            .filter { it.second == wantIncome && text.contains(it.first.lowercase()) }
            .maxByOrNull { it.first.length }
        if (matched != null) return matched.third
        return if (isIncome) "收入进账/其他" else "日常/其他"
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
