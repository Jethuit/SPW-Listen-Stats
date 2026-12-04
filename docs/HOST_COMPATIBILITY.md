# 宿主兼容性

SPW 1.19 和 1.20 测试版共用一个安装包。构建时将随包 Salt UI 的默认惯性滚动改接到 Salt UI 自己的 1 倍时长倍率。1.19 和 1.20 使用相同默认值，宿主 Compose 的内部方法位置可以不同。GitHub 更新检查使用最新正式版的插件版本。

构建以本机 SPW 1.19 的 Compose 和 Workshop 接口为基线。优先使用本地缓存的 `build/tools/spw-host-1.19.0.jar`，也可用 `tools/build_plugin.py --spw-dir "<SPW 1.19 安装目录>"`。这样编译器会选用旧版公开的 Compose 方法签名。

启动时验证关键 UI 类的来源和方法签名，再注册统计界面 Hook。检查失败时可以在插件配置查看诊断，公开的播放记录回调继续运行。

SPW 1.20.0 的不同构建可能使用不同的 Salt UI 毛玻璃接口。开发包 `1.0.1-dev.1` 根据宿主的样式工厂签名选择 `PopupMenuMaterial.Glass` 或 `GlassEffect.Regular`。写入诊断日志可查看实际匹配的 `glassStyle`。

## 发包检查

准备本机 SPW 和构建依赖后，用 JDK 25 运行 Gradle Wrapper。Kotlin JVM 与 Compose 编译器使用同一版本，Gradle 与 Python 构建共用版本号和打包代码。 [Kotlin Compose 编译器说明](https://kotlinlang.org/docs/compose-compiler-migration-guide.html)

```powershell
py -3.12 tools/prepare_toolchain.py --spw-dir "<SPW 安装目录>"
.\gradlew.bat test spmod "-PspwDir=<SPW 安装目录>"
.\gradlew.bat hostArchiveContracts "-PspwDir=<SPW 安装目录>"
```

`test` 通过 JUnit 运行合成存储、指纹和宿主发现回归。`spmod` 生成独立开发包，包名和清单版本一致。Windows 若在初始化 Gradle 的 `native-platform.dll` 时失败，可在命令中加 `-Dorg.gradle.native=false`，并把 `GRADLE_USER_HOME` 设为可写目录。如果 Kotlin 编译器无法写入系统临时目录，可将当前终端的 `TEMP`、`TMP` 指向可写目录，再用 `--no-daemon` 启动。

`hostArchiveContracts` 使用现有开发包，在每个宿主的隔离 PF4J 类加载器中检查结构发现、反射签名、可选能力及概览与排行首帧。可用 `-PspmodPackage` 指定其他包。单独执行 `py -3.12 tests/check-packaged-page.py <包> --matrix --host <版本> <归档>` 可添加本机归档。

`0.5.5-dev.24` 的归档检查结果如下。安装包 SHA-256 为 `5c9418da5674134960f365863df87d586b41d62543c3af3d0c367add169e7a9d`。

| 宿主 | 来源 | 页面签名、首帧和滚轮 | 播放及队列通知反射准备 | 毛玻璃 |
| --- | --- | --- | --- | --- |
| 1.19.0 | 本机归档 | 通过 | 通过 | 回退普通背景 |
| 1.19.3 | 本机归档 | 通过 | 通过 | 回退普通背景 |
| 1.20.0 | Steam 安装 | 通过 | 通过 | 桥接可用 |

正式发包仍可执行 `py -3.12 tools/prepare_release.py --spw-dir "<SPW 1.19 安装目录>" --spw-dir "<SPW 1.20 安装目录>"`。记录验收使用的宿主版本、安装渠道与包的 SHA-256。

实机在同一宿主上导入该包。分别从侧栏、顶部与配置进入统计，检查概览滚动、排行切换、返回和重开。每次打开后，「写入诊断日志」中的 `statisticsFirstDrawAt` 应记录本次 Compose 首次绘制。主题、窗口材质、AOT 和常用插件共存仍需实际窗口确认。
