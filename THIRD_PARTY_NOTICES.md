# 第三方软件和模型声明

Pebble 自有代码的许可见 [LICENSE](LICENSE)。以下组件归各自权利人所有，继续按其原有许可提供。项目没有把非商用条件附加到第三方组件上。

## 随源码分发的模型

校园卡登录续期在设备上运行两个小型图像识别模型。模型来自 PaddlePaddle / PaddleOCR 项目，由 RapidOCR 转换为 ONNX 格式。Pebble 使用转换后的原文件，未对权重做进一步修改。版权归相应上游权利人所有，适用 [Apache License 2.0](licenses/Apache-2.0.txt)。

| 文件 | 原始模型 | SHA-256 |
| --- | --- | --- |
| PP-OCRv6_det_small.onnx | [PaddlePaddle 检测模型](https://huggingface.co/PaddlePaddle/PP-OCRv6_small_det) | `090f04abcd9d9a7498bc4ebf677e4cb9bdce1fe4197ddb7e529f1ef44e1ff94f` |
| PP-OCRv6_rec_small.onnx | [PaddlePaddle 识别模型](https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec) | `6f327246b50388f3c176ae304bd95767ea6dc0c9ae92153ef8cbe210b3c14884` |

许可依据与文件来源见 [PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR/blob/main/LICENSE)、[RapidOCR 模型许可说明](https://github.com/RapidAI/RapidOCR/blob/main/python/MODEL_LICENSES.md)和[模型清单](https://github.com/RapidAI/RapidOCR/blob/v3.9.2/python/rapidocr/default_models.yaml)。

## 运行时与构建工具

- Microsoft ONNX Runtime Android 1.24.3。Copyright (c) Microsoft Corporation。随附 [MIT 许可](licenses/ONNX-Runtime.txt)。另见[上游第三方声明](https://github.com/microsoft/onnxruntime/blob/v1.24.3/ThirdPartyNotices.txt)。
- Gradle Wrapper 8.14.3。Copyright Gradle, Inc. 及贡献者。随附 [Apache License 2.0](licenses/Apache-2.0.txt) 和 [Gradle NOTICE](licenses/Gradle-NOTICE.txt)。Wrapper 用于构建，Gradle 发行包不在源码中。
- [AndroidX 与 Jetpack Compose](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/LICENSE.txt)、[Kotlin](https://github.com/JetBrains/kotlin/blob/master/license/LICENSE.txt) 等依赖由构建系统获取。完整版本以 [应用构建文件](app/build.gradle.kts) 及其解析出的依赖为准。组件内附的许可和版权声明继续适用。

APK 内的 `assets/LICENSE`、`assets/THIRD_PARTY_NOTICES.md` 和 `assets/licenses/` 保留相应文本。上述链接便于追溯来源，使用记账功能无需访问这些链接。

## 名称与商标

微信、支付宝、各银行、校园服务、Google 和 Android 等名称仅用来说明兼容性。Pebble 由独立开发者维护，与这些机构没有隶属、授权或背书关系。
