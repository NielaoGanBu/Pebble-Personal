# Pebble Personal v1.2.2 · 支付宝免密扣款提醒

**正式稳定版** · 2027-01-02 · Android 8.0 及以上 · 版本代码 26

## 本次变化

- 修复部分支付宝免密或自动扣款交易提醒漏记。请开启通知使用权和支付宝余额账户，并允许支付宝显示交易提醒正文。系统钱包转发的账单不会触发这项识别。
- 同一笔消费的支付宝提醒和银行短信能唯一匹配时，无论哪条先到，都只保留一笔银行卡支出。支付宝提醒可补全商户信息。有多笔同额候选时，请在收件箱核对。

## 从上一版升级

从 v1.2.1 升级时，版本代码从 25 升至 26，包名、签名、权限和账本格式保持不变。请核对签名后覆盖安装，**不要卸载原应用**。升级不会自动补记过去的扣款，补录前请先查看已有银行卡流水和收件箱。

## 升级前请留意

- 分别备份主账本和存款基金，妥善保管各自的口令。原地升级无需恢复。**成功恢复主账本会替换当前主账本，并清除本机全部商家归并**，存款基金不受影响。归并设置不在备份里，需要时请事先记下分组，恢复后重新建立。
- **从 personal.3 之前的版本升级**，原有明文自动备份会暂停。在「我的 → 自动备份」核对目录，设置至少 8 个字符的口令，重新开启并保存。已配置加密自动备份的用户可点「立即备份」检查写入。自动备份只含主账本。
- 旧文件和云端副本不会自动加密或删除。请验证新备份能恢复，再处理旧副本。CSV 仍为明文，不能替代备份。

## 验收范围

已用模拟通知和银行短信验证两种到达顺序、重复投递、商户补全和多笔同额候选。用上一版写入的测试数据库和主题设置验证了流水、账户、余额、主题和待核对记录的保留。未实测手机系统安装器覆盖升级或特定机型的通知投递。

## 安装与核验

从[正式版发布页](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.2)下载 **Pebble-Personal-1.2.2.apk**，核对 [SHA256SUMS.txt](https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.2.2/SHA256SUMS.txt) 和[签名证书指纹](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.2/docs/构建与测试.md#核对成品-apk)。包名为 `com.quietledger.app.personal`。覆盖安装需签名一致，遇到冲突请保留原应用和数据。

[使用教程](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.2/使用教程.md) · [隐私与权限](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.2/隐私与权限.md) · [上一版 v1.2.1 · 双层账本图标](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.1) · [历史版本](https://github.com/NielaoGanBu/Pebble-Personal/releases) · [非商用许可](https://polyformproject.org/licenses/noncommercial/1.0.0)
