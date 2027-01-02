# Pebble Personal v1.4.0 · 通知监听与后台选项

**正式版** · 2027-01-02 · Android 8.0 及以上 · 版本代码 28

## 本次变化

- 修复部分工行「手机银行收入（网转）」新短信漏记。按收入字段取金额，避免将余额或对方账号当成本次收入或本人卡尾。请自行核对升级前的旧账。
- 在「我的 → 采集与权限」分别查看通知授权和实际连接。可手动请求重连一次。开机恢复和断线自动重连均默认关闭，后者最多尝试三次。
- 可选常驻状态通知只显示上次检查结果，能返回应用或停止恢复和提示。隐藏最近任务卡片可随时撤销，保留桌面图标和系统提示。原有 Shizuku 电池优化保护仍可按需使用和撤销。
- **移除微信、支付宝、招商银行的无障碍读屏和自动翻页**。不再旁听微信付款页面，也不自动打开账单或核对详情。首页的同步和深度核对按钮已移除。仍支持通知、银行新短信、手记及 CSV 导入。漏记请先核对收件箱和银行卡流水，再手动补录。

## 从上一版升级

从 v1.2.3 的版本代码 27 升至 28，包名仍为 `com.quietledger.app.personal`，保留 Room v11 账本和历史核对记录。请核对签名后覆盖安装，**不要卸载原应用**。

## 升级前请留意

- 分别备份主账本和存款基金，妥善保管各自的口令。原地升级无需恢复。**成功恢复主账本会替换当前主账本，并清除本机全部商家归并**，存款基金不受影响。归并设置不在备份里，需要时请事先记下分组，恢复后重新建立。
- **从 personal.3 之前的版本升级**，原有明文自动备份会暂停。在「我的 → 自动备份」核对目录，设置至少 8 个字符的口令，重新开启并保存。已配置加密自动备份的用户可点「立即备份」检查写入。自动备份只含主账本。
- 旧文件和云端副本不会自动加密或删除。请验证新备份能恢复，再处理旧副本。CSV 仍为明文，不能替代备份。

## 验收范围

工行样本截图尾部截断，测试仅在脱敏补全对方账号后复现，未验证原手机。另有本地测试覆盖通知监听回调、权限撤销、开关、重启广播、重复投递、旧账保留和核对。未在用户设备上验证厂商自启动策略、真实重启、运营商投递或安装器升级。强行停止后需自行打开应用。恢复不会回放漏掉的通知，也不能保证长期常驻。

## 安装与核验

从[正式版发布页](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.4.0)下载 **Pebble-Personal-1.4.0.apk**，核对 [SHA256SUMS.txt](https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.4.0/SHA256SUMS.txt) 和[签名证书指纹](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.4.0/docs/构建与测试.md#核对成品-apk)。包名为 `com.quietledger.app.personal`。覆盖安装需签名一致，遇到冲突请保留原应用和数据。

[使用教程](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.4.0/使用教程.md) · [隐私与权限](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.4.0/隐私与权限.md) · [上一版 v1.2.3 · 底栏跟随滑动](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.3) · [历史版本](https://github.com/NielaoGanBu/Pebble-Personal/releases) · [非商用许可](https://polyformproject.org/licenses/noncommercial/1.0.0)
