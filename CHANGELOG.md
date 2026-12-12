# 当前版本变更

## 1.6.1 / 161

- 新增评论区实况图保存：把静态照片与对应视频封装为 Android Motion Photo（Google Motion Photo 1.0 XMP），兼容相册可播放动态效果；动轨不可用或封装校验失败时降级为只保存静态主图。封装前后逐字节回验动轨数据，成品发布到 `Pictures/Freedom/comment/`。
- 新增评论区 GIF 动图保存：评论场景表情支持把已验证的 HEIF 多帧序列转为多帧 GIF，保留帧顺序、播放速度、透明背景与循环次数；原生 GIF 校验后原样发布。GIF 表情改存相册 `Pictures/Freedom/emoji/`（API 29+ 走 MediaStore `IS_PENDING`，低版本走公共 Pictures + MediaScanner）。
- 修复评论区大图保存读取图片状态异常：保存按钮改为读取构造器传入的评论浏览器实例状态，不再用临时 View 键或跨实例借用；多图且含实况时要求页码唯一确认，避免存错张。保存入口与形参来源收窄为宿主 `CommentFeedFragment`。
- 评论图片识别新增 41.3.0 实况结构解析（`live_video` / `vid` / 原图地址）；`ImageUrlStruct` 图文附属视频的保存逻辑保持不变。
- 非评论表情、静态 HEIC 与 WebP 动图仍按原路径 `Download/Freedom/emoji` 保存；不改变包名、既有配置与下载目录，不新增依赖与权限。
- 三项评论媒体改动仅在小米澎湃 OS 4 环境完成真机测试，本维护线合入后尚未进行真机验收；其他品牌、机型与系统版本请自行测试。核心 JVM 回归 221 项通过。

## 1.6.0 / 160

- 适配抖音 41.3.0 语音播放链路：真机验证该版本语音播放完全不回调 `TTVideoEngine` / `VideoModel` / `MediaPlayer`（纯 native 管线）；绑定阶段解析 `CommentAudioStruct` 自带的 VOD 换流 JSON（`video_list[0].main_url`）获得直链，并捕获 `AudioPlayer` 引擎实例与宿主媒体缓存（cachev2 `.mdl` 即完整音频容器）作为无 JSON 时的兜底。
- 修复「模块设置」入口：从模块 App 点模块设置时可能落到抖音「关于」页或没反应。三处补齐——(1) stub 实例化增加框架级 `Instrumentation.newActivity` 兜底与 `pending` 记录，代理被宿主重写时不再露出 stub；(2) 跳转同时处理 `onNewIntent`，已在运行的 MainActivity 也能进设置；(3) 核心初始化阶段提前挂跳转 Hook，抖音被冷启动时同样生效。`ModuleSettingHelper.handleLaunchExtra` 统一入口，靠消费 `startModuleSetting` 标记保证只跳一次。
- 迁移到 libxposed 现代 API 102（`io.github.libxposed:api:102.0.0`，`compileOnly`）：入口改为 `XposedModule` + `META-INF/xposed/{java_init.list,module.prop,scope.list}`，移除 `assets/xposed_init` 与旧 xposed 元数据；新增内部适配层 `io.github.xpler.xapi`，按旧 `XC_MethodHook` / `XposedHelpers` 语义实现，业务 Hook 代码零改写。要求支持 API 101+ 的框架（LSPosed 1.9+ 现代 API / Vector 2.x）。真机 225 个 Hook 安装 0 失败；R8 需要 `-keep class io.github.xpler.xapi.**`，否则 `Hooker.intercept` 被改名导致 Hook 静默失效。详见 [迁移说明](<docs/迁移-libxposed-102.md>)。
- 新增评论区语音消息下载：语音气泡右缘新增下载图标点击保存，或长按语音气泡直接保存；41.3.0 起评论数据自带 VOD 换流 JSON，绑定即解析出直链，**无需先播放**；直链缺失时按「播放器路径记录 → 宿主缓存直取」三级兜底，均未命中才提示先播放；保存位置与背景音乐一致（`Download/Freedom/audio`），扩展名跟随直链（m4a/mp4 等），重复点击有进行中保护，成功/失败均 Toast 并刷新媒体库；地址缓存容量上限 64 条。语音数据定位兼容未混淆类名与 DexKit 特征（`setTag("CommentAudioView")` + `CommentAudioStruct` 字段）双路，定位失败时功能整体跳过。
- 对齐 COUI 设计规范，重构主题与组件样式：颜色、圆角、卡片/对话框/按钮等按设计令牌统一，深浅色两套完整适配。
- 升级构建与依赖（AGP 8.5.1、MMKV 1.3.17、DexKit 2.0.7），修复 16KB 内存页兼容问题。
- 多设备兼容与稳定性修复，适配 Android 17 等新旧系统；新增 x86/x86_64 ABI 支持模拟器环境。
- 修复分享链接下载失效及评论区图标崩溃问题。
- 修复分享链接下载在推荐页对图文作品无效：剪贴板监听改为进程内全局注册（仅抖音前台生效），不再依赖各页面 `onResume`/`onPause`——分享面板压住宿主页面、或页面本身没挂 Hook（搜索等）时同样触发；当前作品按「页面持有 → 信息流选中项 → pager 当前项 → ViewHolder 缓存」逐级解析，解析失败给出提示而不是静默无反应。
- 修复图文作品下载的图片带水印：图片地址优先取 `urlList`（展示原图），`downloadUrlList`（官方「保存本地」的带水印版本）仅在 `urlList` 为空时兜底。
- 修复「需要重启应用生效」弹窗：改为「应用」只保存修改（取消则放弃，不再出现取消后仍生效），重启统一收敛到设置页右上角的「重启」按钮。重启改由模块在宿主主进程执行：设置页只发一条同应用广播，主进程收到后排好拉起闹钟、结束宿主包内全部进程（主进程 + 各子进程）再由系统重新拉起——设置页自己结束进程杀不掉主进程，会出现「重启了但设置不生效、必须从最近任务划掉」的现象。只处理宿主包，模块 App 在独立进程不受影响；不再依赖 DexKit 匹配的 `restartUtils`。
- 新增 41.3.0 / 41.4.0 适配：包内适配列表加入 41.3.0、41.4.0；DexKit 缓存版本升到 34（新增 commentCellAudioView / videoModel 两条定位，宿主版本变更自动重扫）。
- 新增 41.5.0 适配声明：包内适配列表加入 41.5.0；宿主版本变更时 DexKit 缓存按 versionName / versionCode / lastUpdateTime 自动失效重扫，无需额外改 matcher。
- 修复 41.x（Vector 引擎）下模块可能不启动：宿主 Application 已创建时 `onCreate` hook 永不触发，新增「主线程异步消息」兑底入口（不受抖音启动期同步屏障阻塞），与原 Application hook、`attachBaseContext` 锚点三路触发，由 `DouYinMain.ensureInit` 幂等保护。
- 新增全屏沉浸与底部导航控制：隐藏指定 tab、底部导航透明度（只压 tab 自身）、全局沉浸（清底栏背景/蒙层，进出二级页自动还原）、不透明地点标签、底 bar 跟随视频控件透明度、直播页底部信息块与压暗层处理。
- 新增手势误触复确认：底部「首页」/ 顶部「推荐」再点一次才确认刷新，头像「关注」点击前确认；长按 ≥400ms 交还宿主，主界面不在前台时一律放行。
- 底部首页判定改用宿主 `MainTab.getSelectedTab()`：`HomeBottomTabServiceImpl` 在 40.x 已不存在，旧 hook 失效后把「未知」当首页，导致在「消息」「我」上点首页也弹确认；现在只有读到 `HOME` 才确认，读不到就放行。
- 新增视频左右两侧控制栏关键字过滤与标签行包含匹配；命中控件每帧复查，宿主重新设为可见时压回。
- 评论列表：缓存配置读取、延迟评论树扫描，减少滚动时的重复遍历。

---

## 1.4.0 / 150

- 根据抖音 40.6.0 真机复现修复首条评论长按误开模块设置。
- 只在真实视频 ViewHolder 父链建立模块手势，评论原生复制放行。
- 生命周期 Hook 按继承链中的实际方法声明类挂接，并隔离非评论实例。
- 跟踪真实 CommentNestedLayout 的可见性，评论关闭后视频设置入口正常恢复。
- 保留已有媒体、过滤、界面、WebDAV、高刷及兼容逻辑；不增加依赖、配置或权限。
- 公开版本名为 1.4.0，版本代码维持 150，正式签名不变。
- 199 项 JVM、8 项 Python 回归通过；修订逻辑已有 15 次首条评论真机复制与设置入口对照。重命名包的 DEX 与该验证包完全一致，本轮未再次部署手机。
- 工作区只保留当前修订所需源码、工具、配置、交付物和精简证据；历史版本及一次性诊断材料清理。

本文件仅记录现用版本。上游来源、版权与依赖许可见[NOTICE](<NOTICE.md>)；Git 历史保留，本版源码对应 `libxposed-102` 分支（发布时打 `v1.6.1` 标签），发布文件见 [GitHub Release](https://github.com/LittleOrange-i/FreedomPlus/releases)。
