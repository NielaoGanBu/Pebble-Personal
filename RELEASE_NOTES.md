# Pebble Personal v1.2.1 · 双层账本图标

**正式稳定版** · 2027-01-01 · Android 8.0 及以上 · 版本代码 25

## 本次变化

- 桌面图标换成蓝底双层账本。白色封面右下露出浅蓝后页，水滴采用深浅两种蓝色。在支持主题图标的 Android 13 及以上启动器中，单色图标保留单层账本和镂空水滴。
- 版本名由 `1.2.1-personal.5` 简化为 `1.2.1`。应用包名与签名保持不变，记账逻辑、数据格式和权限均未改变。

## 从上一版升级

本版和上一版的版本代码均为 25。安装器可能显示「重新安装」。请核对签名后覆盖安装，**不要卸载原应用**。如果没有弹出更新说明，可在「我的 → 关于 → 更新说明」查看。

## 升级前请留意

- 分别备份主账本和存款基金，妥善保管各自的口令。原地升级无需恢复。**成功恢复主账本会替换当前主账本，并清除本机全部商家归并**，存款基金不受影响。归并设置不在备份里，需要时请事先记下分组，恢复后重新建立。
- **从 personal.3 之前的版本升级**，原有明文自动备份会暂停。在「我的 → 自动备份」核对目录，设置至少 8 个字符的口令，重新开启并保存。已配置加密自动备份的用户可点「立即备份」检查写入。自动备份只含主账本。
- 旧文件和云端副本不会自动加密或删除。请验证新备份能恢复，再处理旧副本。CSV 仍为明文，不能替代备份。

## 验收范围

在 Android 15（API 35）隔离模拟器上核对了浅色和深色应用列表、冷启动画面及小尺寸图标。单色图层使用测试配色验证，未覆盖真机和各厂商启动器的自动取色。详见[图标核验方法](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.1/docs/构建与测试.md#核对自适应启动图标)。

## 安装与核验

从[正式版发布页](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.1)下载 **Pebble-Personal-1.2.1.apk**，核对 [SHA256SUMS.txt](https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.2.1/SHA256SUMS.txt) 和[签名证书指纹](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.1/docs/构建与测试.md#核对成品-apk)。包名为 `com.quietledger.app.personal`。覆盖安装需签名一致，遇到冲突请保留原应用和数据。

[使用教程](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.1/使用教程.md) · [隐私与权限](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.1/隐私与权限.md) · [上一版 personal.5 · 银行短信与后台运行保护](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.1-personal.5) · [历史版本](https://github.com/NielaoGanBu/Pebble-Personal/releases) · [非商用许可](https://polyformproject.org/licenses/noncommercial/1.0.0)
