# 迁移到 libxposed API 102

本文记录 FreedomPlus 从旧 Xposed API（`de.robv.android.xposed:api:82`）迁移到现代
libxposed API（`io.github.libxposed:api:102.0.0`）的审计结论与实现细节。

## 一、审计结论

### 1. 依赖与打包入口

| 项目 | 迁移前 | 迁移后 |
|---|---|---|
| 依赖 | `de.robv.android.xposed:api:82`（`api.xposed.info`，最高只到 82） | `io.github.libxposed:api:102.0.0`（Maven Central，`compileOnly`） |
| Java 入口 | `assets/xposed_init` | `META-INF/xposed/java_init.list` |
| 作用域 | `<meta-data name="xposedscope">` + `@array/xposed_scope` | `META-INF/xposed/scope.list` |
| 模块配置 | `xposedmodule` / `xposedminversion` / `xposeddescription` | `META-INF/xposed/module.prop` + `android:description` |
| 入口类型 | `IXposedHookLoadPackage` + `IXposedHookZygoteInit` | `io.github.libxposed.api.XposedModule` |

### 2. 不兼容点

1. **入口模型**：旧 API 由框架反射 `xposed_init` 里的类并调用固定接口方法；现代 API 要求入口继承
   `XposedModule`，回调改为 `onModuleLoaded` / `onPackageLoaded` / `onPackageReady`。
2. **模块路径**：`IXposedHookZygoteInit.StartupParam.modulePath` 不再存在，改用
   `getModuleApplicationInfo().sourceDir`。本项目 `exportNative` 用 `ZipFile(modulePath)` 解出
   `libdexkit.so` / `libmmkv.so`，`PluginResources`/`injectRes` 也用它 `addAssetPath`，所以该值必须准确。
3. **Hook 模型**：`XC_MethodHook` 的 before/after 被 OkHttp 式拦截链取代（`hook(Executable)
   .intercept(Hooker)`，`Chain.proceed(args)`），框架不再提供 `setResult` / `throwable`。
4. **工具类**：框架不再提供 `XposedHelpers`（`findClass` / `findMethodExact` / `callMethod` /
   字段读写 / `findAndHookMethod`）。本项目 18 个文件、约 60 处调用依赖它。
5. **资源类**：`android.content.res.XModuleResources`（旧框架 jar 提供）不可用。本项目仅
   `XplerModule.moduleResources()` 使用，且无调用方；资源注入实际走
   `AssetManager.addAssetPath`，属于公开 API，不受影响。
6. **`invokeOriginalMethod`**：改为 `getInvoker(member).setType(Invoker.Type.ORIGIN).invoke(...)`。
7. **框架标识**：旧代码靠反射 `XposedBridge.TAG` 猜框架名；现代 API 有
   `getFrameworkName()` / `getFrameworkVersion()` / `getApiVersion()`。
8. **模块应用自身**：现代 API 不再自动把模块 Load 进模块自己的进程；`XplerState.isEnabled`
   依赖的「自 Hook」需要把模块自身包名写进 `scope.list`，否则首页状态卡片会一直显示未激活。
9. **混淆**：libxposed 以 `compileOnly` 引入，不在 R8 的 library classpath 中，R8 无法推断
   「哪些方法是在实现框架接口」，会重命名 `Hooker.intercept`，运行期抛
   `AbstractMethodError`（表现为 Hook 全部静默失效）。必须显式保留适配层。

### 3. 迁移策略

不改写业务 Hook 语义，而是新增一层**很薄的适配层** `io.github.xpler.xapi`，用现代 API 还原
旧 `XC_MethodHook` / `XposedHelpers` 的行为：

- `XposedBridge.hookMethod()` → `hook().setExceptionMode(PROTECTIVE).intercept(BridgeHooker)`；
  在 `BridgeHooker` 内模拟 before → proceed → after → 结果/异常覆盖的旧语义；
- `XC_MethodHook.MethodHookParam` → 拦截链 `Chain` 的包装，`result` / `throwable` 可写并保持
  「提前返回则不回调 after」的旧行为；
- `XposedHelpers` → 纯 JDK 反射实现（继承链查找、按可赋值性选重载、`InvocationTargetError` 包装）；
- `XC_LoadPackage.LoadPackageParam` → 由 `PackageLoadedParam` + 进程名构造，字段仍可写，
  保留 `HookInit` 里「按进程名反向修正包名」的逻辑。

这样业务侧只改了 import，逻辑零改动，回归面最小。

## 二、改动清单

| 文件 | 改动 |
|---|---|
| `gradle/libs.versions.toml` | `xposed-api` 82 → `libxposed` 102.0.0，坐标改 `io.github.libxposed:api` |
| `core/build.gradle`、`xpler/build.gradle.kts` | `compileOnly(libs.libxposed.api)` |
| `core/src/main/AndroidManifest.xml` | 删除 4 条旧 Xposed 元数据，改 `android:description` |
| `core/src/main/assets/xposed_init` | 删除 |
| `core/src/main/resources/META-INF/xposed/{java_init.list,module.prop,scope.list}` | 新增 |
| `core/src/main/res/values/arrays.xml` | 删除（`xposed_scope` 改由 `scope.list` 承载） |
| `xpler/src/main/java/io/github/xpler/xapi/*` | 新增适配层（6 个文件） |
| `xpler/.../XplerEntrance.kt` | 改继承 `XposedModule`，`handleLoadPackage` 保留为可覆盖方法 |
| `xpler/.../XplerModule.kt` | 移除 `XModuleResources` |
| `xpler/.../core/proxy/LoadParam.kt` | 导入换包，并修正 `processName` setter 误写 `packageName` |
| 其余 14 个文件 | 仅 import 换包 |
| `app/proguard-rules.pro` | 新入口保留规则、`-dontwarn io.github.libxposed.**`、`-keep class io.github.xpler.xapi.**` |
| `tools/verify_ci_apk.py` | 校验 `META-INF/xposed/java_init.list`、`module.prop`、`scope.list` |

## 三、验证

- `:app:assembleDebug` / `:app:assembleRelease` 均通过；
- APK 内 `META-INF/xposed/*` 三件套存在，`assets/xposed_init` 已移除，DEX 中
  `de/robv/android/xposed` 引用为 0；
- CI 校验器单元测试 8 项通过；
- 真机（Android 11 / Vector v2.2 / 抖音 41.3.0）：
  - 框架按现代 API 加载：`VectorModuleManager: Loaded module io.github.fplus successfully`；
  - 5 个初始化阶段与 16 个 Hook 实体全部完成（约 110ms），延迟挂载阶段
    `hookCount=225 failures=0`；
  - 模块应用自身被注入，`XplerState.isEnabled` 回调返回 true（首页状态卡片行为不变）；
  - R8 版（Release）同样正常：移除 `-keep io.github.xpler.xapi.**` 时复现
    `AbstractMethodError`，加上后恢复正常，故该规则为必需项。

## 四、风险

1. `minApiVersion=101`，`targetApiVersion=102`：需要支持 libxposed API 101+ 的框架
   （LSPosed 1.9+ 的现代 API、Vector 2.x）。旧框架（仅 legacy API）会拒绝加载。
2. 适配层按旧语义实现，边界行为（重载选择、原始类型装箱）与 `XposedHelpers` 存在细节差异；
   本项目实际调用面已覆盖，但新增调用需注意。
3. `XC_MethodHook` 的 `protected` 改为 `public`（Kotlin 限制），不影响调用方。
4. 现代 API 下 `getApiVersion()` 返回 102（旧实现返回框架的 legacy API 版本 93），
   `XplerState.version` 语义随之变化，仅用于展示。
5. 资源替换能力（`XResources`）在现代 API 中已移除；本项目未使用，但后续勿再引入。

## 五、回滚

- 代码回滚：`git revert` 迁移提交，或切回 `main`。
- 依赖回滚：`libs.versions.toml` 改回 `de.robv.android.xposed:api:82`，恢复
  `assets/xposed_init` 与 manifest 元数据。
- 设备回滚：迁移前已备份旧安装包（`build/rollback/freedom+_1.5.1_legacy_api82.apk`），
  `adb install -r` 覆盖安装即可（同为调试签名）。
