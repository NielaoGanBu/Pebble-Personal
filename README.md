<div align="center">

# Pebble Personal

**一笔消费，可能有三条提醒。把它们放在一起核对。**

Android 8.0+ · Kotlin · Jetpack Compose · 本地账本 · 简体中文

[**下载正式版 APK**](https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.2.1/Pebble-Personal-1.2.1.apk) · [版本说明与校验](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.1) · [使用教程](使用教程.md) · [隐私与权限](隐私与权限.md)

</div>

> **升级前请分别备份主账本和存款基金。** 升级不会自动纠正旧账。恢复主账本成功后，本机商家归并会全部清除，备份中不含这些设置。原地升级无需恢复账本。
>
> 从 **personal.3 之前**的版本升级时，旧的明文自动备份会暂停。请在「我的 → 自动备份」核对目录，设置口令，重新开启并保存。旧文件不会自动加密，CSV 仍为明文。

<table>
<tr><th width="25%">首页</th><th width="25%">账单</th><th width="25%">收件箱</th><th width="25%">我的</th></tr>
<tr>
<td><img src="docs/screens/home.png" alt="净资产、预算与钱包列表" width="260"></td>
<td><img src="docs/screens/ledger.png" alt="月度净支出和逐笔明细" width="260"></td>
<td><img src="docs/screens/inbox.png" alt="待核对交易与分类操作" width="260"></td>
<td><img src="docs/screens/settings.png" alt="记账权限、提醒和备份" width="260"></td>
</tr>
</table>

> 这是基于 [pdx418/Pebble](https://github.com/pdx418/Pebble/tree/0a9b073) 的个人非商用改版。截图中的商户和金额是模拟数据。当前稳定版为 **v1.2.1**。

## 正式版更新

**v1.2.1** 换用了蓝底双层账本和双色水滴图标。Android 13 及以上的主题图标保留单层账本和镂空水滴。版本名去掉了 `-personal.5` 后缀，包名、签名和版本代码 25 保持不变。从上一版覆盖安装时，请保留原应用和数据。

### 延续自上一版的功能

- **后台运行保护**　在「我的 → 采集与权限」中，可用 Shizuku 协助申请电池优化豁免，也可手动设置。默认不申请，不会开启短信记账。豁免可能增加耗电，不能保证永久常驻。
- **银行短信**　改进跨行汇款、转账、他行来账、贷记入账和货款等识别，区分本次动账、余额和同笔金额复述。
- **消费冲正**　例如「消费 20 元，本笔已全额冲正」只说明本次消费状态。缺少独立退款到账或原单凭据时，不会拿这 20 元冲销过去的同额支出。明确的退款仍可核对，旧账不会自动修正。
- **导入和手记**　支持回导本应用 CSV 中已确认的普通收支，余额同步默认关闭。手记提示会区分收入、支出及账户是否已校准。

查看[本版更新与升级说明](RELEASE_NOTES.md)、[上一版的短信和后台保护改进](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.1-personal.5)或[全部版本](https://github.com/NielaoGanBu/Pebble-Personal/releases)。

## 从一笔 38.50 元的消费说起

你用支付宝绑卡在书店付款。支付宝先推送付款成功，随后银行 App 发来扣款通知，最后又收到银行短信。Pebble Personal 会尝试识别这三条消息是否属于同一笔消费。

| 收到的线索 | 账本如何处理 |
| --- | --- |
| 支付平台先到，银行随后提供可靠的付款凭据 | 尝试把原流水归到对应银行卡，撤回钱包暂扣 |
| 银行先到，支付平台补充商户 | 匹配原流水，避免再次扣减钱包余额 |
| 同额交易有多个候选，或商户信息不足 | 把疑似重复项留在收件箱，由你确认合并或新增 |
| 退款正在处理，或招行短信中的退款商户与原单不符 | 避免仅凭金额自动冲销另一笔支出 |

常见跨渠道提醒会在两分钟内核对。时间和金额只是线索。遇到通知延迟、模板变化或系统限制，仍可能漏记、重复或归错账户，请以实际流水为准。

## 四个页面，一条滑动底栏

- **首页**先看净资产和今日预算。点右上角「记一笔」手动录入，也能单独同步某个钱包。
- **账单**按月查看净支出、收入和明细，切换到存款、统计或商家。长商户名允许换行。
- **收件箱**集中处理待分类、疑似重复和退款关联。删除前需要确认。
- **我的**管理采集权限、核对提醒和备份。恢复账本单独列出，减少误触。

在页面内容区左滑前往下一页，右滑返回上一页。首页和「我的」之间不循环。横向筛选列表优先响应自己的滚动，也可以继续点按或拖动底栏切页。下图展示 **320dp 宽度、130% 字号** 下的深色布局。

<table>
<tr><th width="25%">首页</th><th width="25%">账单</th><th width="25%">收件箱</th><th width="25%">我的</th></tr>
<tr>
<td><img src="docs/screens/dark-home.png" alt="净资产、预算与钱包列表" width="260"></td>
<td><img src="docs/screens/dark-ledger.png" alt="月度净支出和逐笔明细" width="260"></td>
<td><img src="docs/screens/dark-inbox.png" alt="待核对交易与分类操作" width="260"></td>
<td><img src="docs/screens/dark-settings.png" alt="记账权限、提醒和备份" width="260"></td>
</tr>
</table>

## 第一次使用

1. 从 [正式版发布页](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.1) 安装 APK。包名为 `com.quietledger.app.personal`，可与上游正式版、旧调试版并存，数据彼此独立。
2. 先试着手记一笔。需要自动记录时，在「首页 → 管理账户」启用对应钱包。银行卡请填写正确的银行和尾号。
3. 打开「我的 → 采集与权限」，只开启需要的入口。转移旧数据前，分别备份普通账本和存款基金。先核对新账本，再决定是否移除旧应用。

| 可选入口 | 用途与边界 |
| --- | --- |
| 通知使用权 | 识别支持的支付平台及银行 App 通知。隐藏正文可能影响识别 |
| 银行短信记账 | 默认关闭。授权后系统可投递新短信，应用按服务号和卡尾过滤，不读取历史收件箱。部分安装器可能不允许授权 |
| 账单读取与自动翻页 | 使用无障碍服务读取支持的交易页面，主动同步时可能切换到支付应用 |
| [后台运行保护](使用教程.md#可选的后台运行保护) | 默认不申请。可选用 Shizuku 协助本应用申请电池优化豁免，也可手动设置。可能增加耗电，不保证常驻 |
| [Shizuku 一键授权](使用教程.md#可选的-shizuku-一键授权) | 只协助本次勾选并确认的权限。可继续手动授权，无障碍始终由本人在系统中开启 |

应用不申请联网权限。账本、导出的 CSV 和备份均可能包含敏感信息。反馈问题请使用[虚构示例](.github/ISSUE_TEMPLATE/bug_report.md)，不要公开真实短信、卡号、备份或验证码。

## 隐私保护

- **备份与换机**　主账本和存款基金分别用口令加密备份。恢复需要创建该文件时的口令，遗忘后无法找回。升级不会加密或删除旧文件。先验证新备份，再自行处理旧明文、云端副本和回收站。CSV 仍是明文。
- **CSV 增量导入**　支持[中文模板和本应用导出的英文八列 CSV](使用教程.md#从其他账本增量导入)。导出金额单位为元，时间为北京时间。回导仅支持已确认的普通收支，预览会提示跳过的转账、退款等记录，余额同步默认关闭。旧文件可能缺少关联标记，请先核对。
- **自动备份**　自动备份仅包含主账本。已配置加密自动备份的用户，可点「立即备份」检查写入。只关闭定时任务会保留目录权限和本机加密保存的口令。如需一并移除，点「解除目录绑定」并保存。
- **历史隐私清理**　在「我的」中先预览再确认。会处理命中的敏感字段、商户样本、归并名称和成员及部分采集记录，保留流水、余额和必要的去重信息。清理无法撤销，不会处理存款基金和外部文件。
- **屏幕隐私**　默认开启屏幕保护，桌面小组件默认隐藏金额和待核对笔数。可另外开启应用锁。保护范围限于应用窗口，无法遮挡其他应用或替代本机数据加密。

升级步骤见[使用教程](使用教程.md#备份换机和恢复)，数据范围和限制见[隐私与权限](隐私与权限.md)。

## 从源码构建

使用 JDK 17 或 21、Android SDK 36 和仓库内的 Gradle Wrapper。Windows 建议使用纯英文目录，把下面的 `./gradlew` 换成 `.\gradlew.bat`。

```sh
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest :app:lintDebug :app:lintRelease
./gradlew :app:assembleRelease
```

调试包在 `app/build/outputs/apk/debug/`，发布包在 `app/build/outputs/apk/release/`。未配置个人签名时发布包为 unsigned。自行构建的 APK 不能用不同签名覆盖本仓库发布的安装包。

## 版本验证

下载后请对照 [SHA-256 摘要](https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.2.1/SHA256SUMS.txt) 与[签名证书指纹](docs/构建与测试.md#核对成品-apk)。[图标核验方法](docs/构建与测试.md#核对自适应启动图标)涵盖浅色和深色桌面、主题图标与冷启动。此前的[短信验收](docs/构建与测试.md#短信端到端验收)使用隔离模拟器，未测试真机基带、运营商投递或各厂商长期后台表现。

请通过 [Pull Request](docs/贡献流程.md) 提交更新。

## 来源与许可

感谢 [pdx418/Pebble](https://github.com/pdx418/Pebble) 提供原始记账引擎与应用。本仓库独立维护，沿用 [PolyForm Noncommercial 1.0.0](LICENSE)，仅供许可范围内的非商业使用。再分发时请遵守许可条款并保留声明。参见[第三方许可](THIRD_PARTY_NOTICES.md)和[上游原始说明](https://github.com/pdx418/Pebble/blob/0a9b073/README.md)。
