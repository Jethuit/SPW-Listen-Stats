# 宿主兼容性

SPW 1.19 和 1.20 测试版共用一个安装包。构建时将随包 Salt UI 的默认惯性滚动改接到 Salt UI 自己的 1 倍时长倍率。1.19 和 1.20 使用相同默认值，宿主 Compose 的内部方法位置可以不同。GitHub 更新检查使用最新正式版的插件版本。

构建以本机 SPW 1.19 的 Compose 和 Workshop 接口为基线。优先使用本地缓存的 `build/tools/spw-host-1.19.0.jar`，也可用 `tools/build_plugin.py --spw-dir "<SPW 1.19 安装目录>"`。这样编译器会选用旧版公开的 Compose 方法签名。

启动时验证关键 UI 类的来源和方法签名，再注册统计界面 Hook。检查失败时可以在插件配置查看诊断，公开的播放记录回调继续运行。

## 发包检查

执行 `py -3.12 tools/prepare_release.py --spw-dir "<SPW 1.19 安装目录>" --spw-dir "<SPW 1.20 安装目录>"`。脚本检查同一个安装包的结构，并用各宿主的 PF4J 类加载器离屏渲染概览与排行。也可用 `tests/check-packaged-page.py` 的 `--host-jar` 和 `--host-version` 参数检查本地归档宿主。记录验收使用的宿主版本、安装渠道与包的 SHA-256。

实机在同一宿主上导入该包。分别从侧栏、顶部与配置进入统计，检查概览滚动、排行切换、返回和重开。每次打开后，「写入诊断日志」中的 `statisticsFirstDrawAt` 应记录本次 Compose 首次绘制。主题、窗口材质、AOT 和常用插件共存仍需实际窗口确认。
