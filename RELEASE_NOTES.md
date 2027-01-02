# Pebble Personal v1.5.0 · 月度收支与应用内更新

**正式版** · 2027-01-03 · Android 8.0 及以上 · 版本代码 29

## 本次变化

- 「账单 → 统计」新增月度收支趋势。默认显示近 6 个月，可选连续 1 至 6 个月。点选月份查看净收入、净支出、净结余和区间收支合计。保留当月分类占比和存款净变动。
- 转账不计入收支，同月退款通常冲减净支出，跨月退款按既有规则计入退款月。净结余不等于账户余额变化。
- 「我的 → 应用更新」可检查 GitHub 正式版、阅读版本说明、下载更新并在失败后重试。启动检查默认关闭，开启后每 24 小时最多检查一次，同一版本只主动提醒一次。

## 隐私与安装

仅检查更新和下载时使用网络状态及联网权限访问 GitHub。服务端可见 IP 地址和请求的资源，更新请求不包含账本、通知、短信或备份。记账与统计仍可离线使用。

用户选择下载后，应用核对包名、版本代码和签名。需要时由你在系统设置中允许安装未知应用，返回后仍须确认。安装由 Android 系统处理，可取消并随时撤销授权。

## 从上一版升级

v1.4.0 没有应用内更新入口，请手动下载本版并覆盖安装。版本代码从 28 升至 29，账本仍使用 Room v11。请分别备份主账本和存款基金，妥善保管口令。**不要卸载原应用**。原地升级无需恢复备份，恢复主账本会清除本机商家归并。升级不会重读历史短信或纠正旧账。

从 personal.3 之前升级时，旧明文自动备份会暂停。请在「我的 → 自动备份」设置口令、重新开启并保存。旧文件不会自动加密，CSV 仍为明文。

## 验收范围

本地测试覆盖历史账本重开、收支统计、更新响应回放、下载重试、签名拒绝与安装确认。未在用户设备上验证系统授权页和正式签名覆盖安装。

## 安装与核验

从[正式版发布页](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.5.0)下载 **Pebble-Personal-1.5.0.apk**，核对 [SHA256SUMS.txt](https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.5.0/SHA256SUMS.txt) 和[签名证书指纹](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.5.0/docs/构建与测试.md#核对成品-apk)。包名为 `com.quietledger.app.personal`。覆盖安装需签名一致，遇到冲突请保留原应用和数据。

[使用教程](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.5.0/使用教程.md) · [隐私与权限](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.5.0/隐私与权限.md) · [上一版 v1.4.0 · 通知监听与后台选项](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.4.0) · [历史版本](https://github.com/NielaoGanBu/Pebble-Personal/releases) · [非商用许可](https://polyformproject.org/licenses/noncommercial/1.0.0)
