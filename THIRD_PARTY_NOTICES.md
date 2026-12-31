# 第三方软件声明

Pebble 自有代码的许可见 [LICENSE](LICENSE)。以下组件归各自权利人所有，继续按其原有许可提供。项目没有把非商用条件附加到第三方组件上。

## 运行时与构建工具

- [RikkaApps Shizuku-API](https://github.com/RikkaApps/Shizuku-API) 13.1.5（`api`、`provider`、`shared`、`aidl`）。Copyright (c) 2021 RikkaW。随附 [MIT 许可](licenses/Shizuku-MIT.txt)。仅用于可选的本机权限和电池优化豁免协助，安装包不含 Shizuku 管理器或服务端。

- Gradle Wrapper 8.14.3。Copyright Gradle, Inc. 及贡献者。随附 [Apache License 2.0](licenses/Apache-2.0.txt) 和 [Gradle NOTICE](licenses/Gradle-NOTICE.txt)。Wrapper 用于构建，Gradle 发行包不在源码中。
- [AndroidX 与 Jetpack Compose](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/LICENSE.txt)、[Kotlin](https://github.com/JetBrains/kotlin/blob/master/license/LICENSE.txt) 等依赖由构建系统获取。完整版本以 [应用构建文件](app/build.gradle.kts) 及其解析出的依赖为准。组件内附的许可和版权声明继续适用。

APK 内的 `assets/LICENSE`、`assets/THIRD_PARTY_NOTICES.md` 和 `assets/licenses/` 保留相应文本。上述链接便于追溯来源，使用记账功能无需访问这些链接。

## 名称与商标

微信、支付宝、各银行、Google 和 Android 等名称仅用来说明兼容性。Pebble 由独立开发者维护，与这些机构没有隶属、授权或背书关系。
