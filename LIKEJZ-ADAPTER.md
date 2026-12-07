# Like记账 适配说明（likejz-adapter 分支）

本分支在 AutoAccounting 上游基础上新增了 **Like记账（com.zyydxs.likejz）** 适配，通过 Root 直写其本地数据库完成自动记账。

## 改动清单

| 文件 | 说明 |
|---|---|
| `app/src/main/java/net/ankio/auto/adapter/LikeJzAdapter.kt` | 新增适配器（核心） |
| `app/src/main/assets/aa_sqlite3_arm64` | 内置的 arm64 静态 sqlite3 二进制（首次同步时释放到 `/data/local/tmp/aa_sqlite3`） |
| `app/src/main/java/net/ankio/auto/adapter/AppAdapterManager.kt` | `adapterList()` 中注册 `LikeJzAdapter()` |

其余代码与上游完全一致，未改动任何 hook / 规则 / 权限。

## 为什么这样适配

Like记账是 Flutter 应用（`libapp.so` + `libflutter.so`），**不提供公开的 URL Scheme 写账单接口**，Manifest 中唯一的 exported 写入口是 `ACTION_SEND`（只收 image/csv），所以 AutoAccounting 原有的 4 个 adapter（钱迹/一羽/一木/小星走 URL Scheme）模式不适用。

它的数据存在未加密的 sqflite 库：`/data/data/com.zyydxs.likejz/databases/cost_ledger.db`，`transactions` 表。因此本适配器采用 **Root 直写数据库**：

1. 用 `pidof com.zyydxs.likejz` 找到进程 PID；
2. KSU/APatch 的 root shell 处于独立挂载命名空间，需 `nsenter -t <pid> -m` 进入目标 App 命名空间，才能访问其真实 data 目录与 WAL；
3. 把账单 INSERT 语句写成临时 SQL 文件，交给内置 sqlite3 执行（避免命令行长度/转义限制）；
4. `source_fingerprint` + 稳定 id 保证重复同步幂等，不会重复入库；
5. 转账按 Like记账 内部格式成对写入（`to_/ti_` + `__cost_tx_transfer_out__/__cost_tx_transfer_in__`）。

字段映射（取自 2.0.4 / versionCode 305 实机验证）：

- `category` ← `BillInfoModel.cateName`（父/子用 `/` 或 `-`，如 `餐饮/午餐`）
- `amount` ← `money`；`is_income` ← 收支类型
- `at_ms` ← `time`（毫秒）；`at_offset_min` = 480（UTC+8）
- `account_label` ← `accountNameFrom`（账户显示名，如「微信」，须在 `payment_accounts` 中存在）
- `counterparty` ← `shopName` / `cateName`
- `note` ← `remark` + `shopItem`

## 构建

用 Android Studio 打开工程，直接 Build → Build Bundle(s)/APK(s) → Build APK(s) 即可，无需 NDK、无需重新编译 sqlite3（二进制已作为 asset 打包）。

命令行：

```bash
./gradlew :app:assembleDebug
```

产物在 `app/build/outputs/apk/debug/`。

## 使用前提与验证

- 设备需 **已 Root**（KSU / Magisk / APatch 均可），且 `su` 可用；本适配器用 `Shell.runAsRoot()`，不走 Shizuku。
- 记账时 **Like记账 需处于运行状态**（进程存在才能 nsenter）。
- 在 AutoAccounting 设置 → 记账软件 中选择「Like记账」，正常自动记账/同步即可。

## 真机测试结果（已完成）

已在本机 KSU Root 环境完整走通链路并验证：

1. 通过 `POST http://127.0.0.1:52045/bill/put` 插入 `state=Edited` 的测试账单；
2. 在 AutoAccounting 首页点「同步」触发 `BillTool.syncBills()` → `LikeJzAdapter.syncBill()`；
3. 日志显示 `LikeJzAdapter 写入结果:` 无报错，AutoAccounting 账单状态变 `Synced`；
4. Like记账 数据库 `transactions` 表新增记录，首页正确显示「餐饮/午餐 ¥12.34、AA同步测试商户、AA适配器真机同步测试、微信、时间」（测试数据已全部清理）。

修复记录：初版把 SQL 临时文件直接写到 `/data/local/tmp`，普通 App 无该目录写权限导致同步失败（日志 `FileOutputStream → IoBridge.open`）。已改为先写本 App `filesDir`，再由 root shell `cp` 到 `/data/local/tmp` 供 nsenter 读取，2026-12-08 复测通过。
