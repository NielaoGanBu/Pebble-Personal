# Pebble Personal v1.2.3 · 底栏高亮跟随页面滑动

**正式稳定版** · 2027-01-02 · Android 8.0 及以上 · 版本代码 27

## 本次变化

- 在首页、账单、收件箱和「我的」之间左右滑动，底栏高亮会跟着页面移动。慢拖、反向或松手回弹时，图标和文字也会预览最近的页面。
- 翻页停稳后，底栏不再向目标位置补滑一次。滑回原页不会触发切页。点按底栏仍有弹性动画，也可以直接拖动高亮切页。

## 从上一版升级

从 v1.2.2 升级时，版本代码从 26 升至 27，包名、签名、权限和账本格式保持不变。请核对签名后覆盖安装，**不要卸载原应用**。

## 升级前请留意

- 分别备份主账本和存款基金，妥善保管各自的口令。原地升级无需恢复。**成功恢复主账本会替换当前主账本，并清除本机全部商家归并**，存款基金不受影响。归并设置不在备份里，需要时请事先记下分组，恢复后重新建立。
- **从 personal.3 之前的版本升级**，原有明文自动备份会暂停。在「我的 → 自动备份」核对目录，设置至少 8 个字符的口令，重新开启并保存。已配置加密自动备份的用户可点「立即备份」检查写入。自动备份只含主账本。
- 旧文件和云端副本不会自动加密或删除。请验证新备份能恢复，再处理旧副本。CSV 仍为明文，不能替代备份。

## 验收范围

使用 Compose 和 Robolectric 模拟触摸，检查拖动、反向、回弹和停稳过程中的底栏位置与切页次数。未在真机上测量帧率或验证系统安装器覆盖升级。

## 安装与核验

从[正式版发布页](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.3)下载 **Pebble-Personal-1.2.3.apk**，核对 [SHA256SUMS.txt](https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.2.3/SHA256SUMS.txt) 和[签名证书指纹](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.3/docs/构建与测试.md#核对成品-apk)。包名为 `com.quietledger.app.personal`。覆盖安装需签名一致，遇到冲突请保留原应用和数据。

[使用教程](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.3/使用教程.md) · [隐私与权限](https://github.com/NielaoGanBu/Pebble-Personal/blob/v1.2.3/隐私与权限.md) · [上一版 v1.2.2 · 支付宝免密扣款提醒](https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.2.2) · [历史版本](https://github.com/NielaoGanBu/Pebble-Personal/releases) · [非商用许可](https://polyformproject.org/licenses/noncommercial/1.0.0)
