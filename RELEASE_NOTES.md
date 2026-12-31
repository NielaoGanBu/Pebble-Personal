# Pebble Personal v1.2.1-personal.5 · 银行短信与后台运行保护

**正式稳定版** · 2027-01-01 · Android 8.0 及以上 · 版本代码 25

**升级不会自动纠正旧账。** 如曾漏记来账或出现错误退款，请对照银行流水，逐笔核对原支出净额、退款关联和余额。确认后再补记或调整，避免重复入账。

## 银行短信与冲正

- 改进跨行汇款、转账、他行来账、贷记入账、货款及部分支出短信的识别。结合卡尾、方向、时间、付款人和金额判断，区分同笔金额复述与余额，过滤未完成交易与汇总提醒。
- 例如「消费 20 元，本笔已全额冲正」只说明本次消费的状态。缺少独立退款到账或原单凭据时，不再用这 20 元自动冲销过去同商户、同金额的支出，也不产生无意义的退款核对。
- 独立冲正和明确到账的退款仍可关联原单。原单引用无法直接核验、部分冲正有独立退回金额时，交由本人核对。金额有歧义或部分冲正缺少退回金额时可能跳过。
- 银行短信记账默认关闭。请先启用对应银行卡，核对银行与卡尾，再到「我的 → 采集与权限」按需开启。只接收授权后的新短信，不读取历史收件箱。

## 可选的 Shizuku 协助

- 一键授权只处理本次勾选并确认的项目。无障碍仍需本人在系统中开启。没有 Shizuku 也可手动设置。
- 后台运行保护默认不申请。Android 12 及以上满足单用户等条件时，可用 Shizuku 协助 Pebble 申请电池优化豁免。此操作不会自动打开短信记账。豁免可能增加耗电，**不保证永久常驻或短信必达，也不能绕过强行停止**。
- 本页刚添加并核实的豁免可在页面连续可见时撤销。原有豁免或离开页面后请到系统设置恢复优化。撤销 Shizuku 许可不会一并撤销已授予的权限或豁免。

## CSV 和手记

保留中文模板，新增回导本应用导出的英文八列 CSV。金额按元、时间按北京时间解析。仅支持已确认的普通收支，余额同步默认关闭。转账、可识别的退款和待核对记录等会跳过。手记会按收支方向和账户校准状态提示余额变化。

## 升级前请留意

- 分别备份主账本和存款基金，妥善保管各自的口令。原地升级无需恢复。**成功恢复主账本会替换当前主账本，并清除本机全部商家归并**，存款基金不受影响。归并设置不在备份里，需要时请事先记下分组，恢复后重新建立。
- **从 personal.3 之前的版本升级**，原有明文自动备份会暂停。在「我的 → 自动备份」核对目录，设置至少 8 个字符的口令，重新开启并保存。已配置加密自动备份的用户可点「立即备份」检查写入。自动备份只含主账本。
- 旧文件和云端副本不会自动加密或删除。请验证新备份能恢复，再处理旧副本。CSV 仍为明文，不能替代备份。

## 验收范围

在 Android 15（API 35）隔离模拟器上，通过 Android 电话服务注入合成短信，核对系统收件箱、广播、账本和余额。开发期间的调试包分两轮通过了 24 条短信流程复测和 11 条冲正回归。覆盖前台、后台、熄屏、普通进程回收后冷启动、重发与退款核对。

未覆盖真机基带、运营商投递、长时间待机、各厂商后台策略或正式签名包升级。两轮使用不同的调试包，详见[测试记录与边界](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.1-personal.5/docs/构建与测试.md#短信端到端验收)。

## 安装与核验

从[正式版发布页](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.1-personal.5)下载 **Pebble-Personal-1.2.1-personal.5.apk**，核对 [SHA256SUMS.txt](https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.2.1-personal.5/SHA256SUMS.txt) 和[签名证书指纹](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.1-personal.5/docs/构建与测试.md#核对成品-apk)。包名为 `com.quietledger.app.personal`。覆盖安装需签名一致，遇到冲突请保留原应用和数据。

[使用教程](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.1-personal.5/使用教程.md) · [隐私与权限](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.1-personal.5/隐私与权限.md) · [上一版 personal.4 · 账本核对与恢复](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.1-personal.4) · [历史版本](https://github.com/NielaoGanBu/Pebble-Personal/releases) · [非商用许可](https://polyformproject.org/licenses/noncommercial/1.0.0)
