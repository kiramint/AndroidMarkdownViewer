# 折页 Markdown

Android Markdown 查看器，支持 Android 11 及更新版本。本地 Markdown、ZIP 和公式可离线阅读，远程图片通过网络加载。

## 打开文档

- **打开文件**适用于单篇 Markdown 和 ZIP。ZIP 可以包含子目录和多篇文档。选择文档后，图片和文档链接按当前 Markdown 所在目录解析。
- **打开文件夹**适用于手机上的 Markdown 与配套图片。请选择同时包含 Markdown 和图片的上级目录。通过其他应用打开单篇 Markdown 后，也可以在阅读页点 **图片目录** 授权查看所在目录。
- Android 文件管理器可通过系统的**打开方式**把 Markdown 或 ZIP 交给折页。应用支持常见 Markdown 和 ZIP MIME 类型，也识别 URI 上的常见扩展名。
- 在文件管理器、聊天软件或其他应用里，也可以选中 Markdown 或 ZIP 文件，点 **分享**或**发送**，然后选择 **折页 Markdown**。一次分享多个文件时，可在折页中选择要阅读的一份。
- 阅读页会生成可展开的文章目录。长表格、代码块和公式可以横向滚动。

支持 GitHub 常用的表格、任务列表、删除线、自动链接、脚注、提示块、标题锚点和部分内嵌 HTML。公式支持 `$…$`、`$$…$$`、反引号包裹的 GitHub 行内公式、`math` 围栏，以及 LaTeX 的圆括号和方括号定界符 `\(…\)`、`\[…\]`。KaTeX 和字体随应用打包。图片支持本地和 ZIP 内的相对路径，兼容 Markdown 图片语法和 HTML `img`。

写在正文或列表中的 `$$…$$` 会随文字排版，单独成段的 `$$` 公式会居中显示。Markdown 图片和 HTML `img` 也可引用 HTTP 或 HTTPS 图片地址。

ZIP 支持普通未加密压缩包。读取上限为 ZIP 256 MiB、单篇 Markdown 8 MiB、单张图片 64 MiB 和每个 ZIP 或文件夹 20,000 个条目。

## 构建

准备 JDK 17 或 21、Node.js 20.19+ 和 Android SDK 35（含 Build Tools 35.0.0）。用 `ANDROID_HOME` 或 `local.properties` 指定 SDK 路径。然后在项目根目录运行：

```sh
./gradlew assembleDebug
```

Windows 使用 `gradlew.bat assembleDebug`。APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。首次构建时 Gradle 会通过 npm 下载锁定的渲染依赖。
