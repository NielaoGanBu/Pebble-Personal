# Pebble Personal · 首个公开预发行版

基于 [pdx418/Pebble 1.2.1](https://github.com/pdx418/Pebble) 的非商用个人改版，适用于 Android 8.0 及以上。

## 本次变化

- 白底分组列表、可拖动的底栏，以及适配小屏和大字号的深色布局。
- 可选银行短信记账。按服务号识别新短信，结合银行卡尾号、商户、时间和支付渠道核对通知。
- 改进微信与招行跨分钟去重、退款关联和校准后的余额处理。修复不同账户及收支方向的手记冲突。
- 手记草稿支持跨页和系统重建恢复。收入与支出请以银行实际流水为准。

## 安装与验证

下载附件 **Pebble-Personal-1.2.1-personal.1.apk**。此包使用独立签名和包名 `com.quietledger.app.personal`，与上游正式版和之前的调试版并存，不自动迁移数据。切换之前请分别备份普通账本与存款基金，保留旧版直到账目核对完成。

**预发行限制**：未完成真实银行短信、全部机型授权和长时间后台验证。短信采集默认关闭，部分系统可能禁止授权。遇到缺失或重复，请核对收件箱。请勿在公开反馈中粘贴真实个人数据。

附件校验值见 SHA256SUMS.txt。Windows 可运行 `Get-FileHash .\Pebble-Personal-1.2.1-personal.1.apk` 核对 SHA-256。

[隐私与权限](https://github.com/NielaoGanBu/Pebble-Personal/blob/main/隐私与权限.md) · [非商用许可](https://polyformproject.org/licenses/noncommercial/1.0.0) · [第三方声明](https://github.com/NielaoGanBu/Pebble-Personal/blob/main/THIRD_PARTY_NOTICES.md)
