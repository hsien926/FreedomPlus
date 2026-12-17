# PR #9 AIGC 修复审阅：FreedomPlus 1.6.1

审阅日期：2026-12-17（北京时间）。本报告基于 PR 最新页面、GitHub API、补丁及本地历史静态证据；未连接设备，未执行 AIGC 真机验收。

**发布决定：1.6.1 不直接吸收 PR #9，保持当前主线崩溃处理逻辑。** 最新根因说明具有参考价值，但补丁没有证明异常后的绑定完整性和生命周期状态可恢复。后续优先研究前置布局检查，仅跳过不兼容的 AIGC 组件。

## 最新提交、主线与 CI

| 项目 | 结果 |
| --- | --- |
| PR | [#9：fix(crash): 兜住 AIGC 组件的 NPE](https://github.com/hsien926/FreedomPlus/pull/9)，审阅时仍为 open |
| 最新 head | `aa47f9896fb60431ae33be69fdfa78474667d052` |
| API 更新时间 | `2026-12-16T16:41:53Z`，北京时间 2026-12-17 00:41:53 |
| 审阅时远端 main | `63f142450e4ecd1e303486f38b226fb67f083d05` |
| 提交关系 | main 是 head 的直接父提交和 merge base；ahead 1、behind 0 |
| 变更 | 3 文件，+250/-0；崩溃容错、异常匹配逻辑及单测；不再包含 CI 修改 |
| 合并状态 | API 显示 `mergeable=true`、`mergeable_state=clean`，仅代表没有文本冲突 |
| 最新 CI | [Build 49849349913 / job 153604013888](https://github.com/hsien926/FreedomPlus/actions/runs/49849349913/job/153604013888)，success |

核对入口：[PR API](https://api.github.com/repos/hsien926/FreedomPlus/pulls/9)、[主线与 head 比较](https://github.com/hsien926/FreedomPlus/compare/63f142450e4ecd1e303486f38b226fb67f083d05...aa47f9896fb60431ae33be69fdfa78474667d052)、[完整补丁](https://github.com/hsien926/FreedomPlus/pull/9.patch)、[CI 步骤 API](https://api.github.com/repos/hsien926/FreedomPlus/actions/runs/49849349913/jobs)。

CI 回归测试与编译、元数据/签名/DEX 校验均成功；工作流执行 `:core:testDebugUnitTest`、Debug 与 Release 构建。该次 PR 运行跳过正式密钥恢复和签名候选上传，实际上传未签名 release。CI 成功不能证明真实宿主的组件状态恢复已通过。

## 2026-12-16 根因核对

[作者根因评论](https://github.com/hsien926/FreedomPlus/pull/9#issuecomment-7778048102) 基于抖音 40.3.0 / 400301 APK 反编译及现场崩溃栈，说明：

1. AIGC 工厂由组件注册表选择；`AdComponentShouldLoadService.LJJJI(provider)` 只检查广告数据、risk model、hint data 等，没有检查 ViewHolder 类型或所需布局。
2. `ForwardFeedReversionVideoViewHolder` 的转发布局缺少 `oul`、`oog`、`g0w` 等 AIGC 子 View，但对应 item 仍加载该组件。
3. `AdFeedAigcComponent.LJJII`（onBind）对查找到的子 View 调单参 `Intrinsics.checkNotNull`，因此可能产生 message 为 null 的 NPE。
4. 异常沿组件 dispatcher、AdFeedComponentCore 及中间绑定层冒泡至 `VideoViewHolder.bind`。
5. `LJJIJLIJ`（unBind）只调用父类并隐藏容器，不访问这些子 View；最新补丁删除该 hook 有根因依据。

上述解释明确了组件选择与布局不匹配的问题。本次独立取得的是作者说明与补丁，没有独立取得原始 40.3.0 APK 的相关完整方法、现场完整栈及最新 head 的真机复现结果。PR 所述此前连续两天无闪退对应旧修复；正文明确本次收窄后仍需真机确认，不能将旧结果归到最新 head。

## 四条关键风险

### 1. `VideoViewHolder.bind` 出口清异常不能补回剩余绑定

[HCrashTolerance.kt:357](https://github.com/hsien926/FreedomPlus/blob/aa47f9896fb60431ae33be69fdfa78474667d052/core/src/main/java/io/github/fplus/core/hook/HCrashTolerance.kt#L357) 在 `@OnAfter("bind")` 命中后直接 `params.setThrowable(null)`，没有补齐后续绑定、回滚或可信重绑。

异常冒泡至该出口时，中间方法均已退出；清异常只改变调用者看到的结果，不会回到抛出点继续执行。异常调用之后的组件、VM、监听器及显示状态初始化存在被跳过的风险。具体缺失哪些工作，仍需 40.3.0 完整方法证明，不能凭异常消失认定绑定正常。

本地框架证据：[MethodParam.kt](../xpler/src/main/java/io/github/xpler/core/proxy/MethodParam.kt) 第 53—55 行仅设置 Xposed throwable；[MethodHookCallbackImpl.kt](../xpler/src/main/java/io/github/xpler/core/callback/MethodHookCallbackImpl.kt) 第 42—52 行为普通 after 回调，没有续执行机制。建议从后续拟合入方案删除该 bind 出口吞异常逻辑。

### 2. 组件级 after 清异常没有证明组件状态可恢复

[HCrashTolerance.kt:292](https://github.com/hsien926/FreedomPlus/blob/aa47f9896fb60431ae33be69fdfa78474667d052/core/src/main/java/io/github/fplus/core/hook/HCrashTolerance.kt#L292) 在 AIGC 方法失败后先清异常，再隐藏容器。外层调用链可以继续，但组件本身已部分执行。

补丁没有证明异常前是否写过绑定数据、注册过监听器或修改生命周期状态，也没有证明 rebind、select、unBind 不再访问残缺状态。隐藏提示条不能等同恢复组件状态。现有证据支持认定恢复契约尚未建立，不能断言某一种后续故障必然发生。

### 3. 异常特征不等于缺布局根因，且没有版本约束

[AdFeedAigcTolerance.kt:17](https://github.com/hsien926/FreedomPlus/blob/aa47f9896fb60431ae33be69fdfa78474667d052/core/src/main/java/io/github/fplus/core/hook/logic/AdFeedAigcTolerance.kt#L17) 只要求无 message 的 NPE、前 8 帧出现目标方法，不验证实际缺失 View 或具体故障位置；同方法内其他无 message 的判空失败也会命中。

[第 38—41 行](https://github.com/hsien926/FreedomPlus/blob/aa47f9896fb60431ae33be69fdfa78474667d052/core/src/main/java/io/github/fplus/core/hook/logic/AdFeedAigcTolerance.kt#L38) 还接受 `AdFeedAigcComponent$*` 嵌套类，单测明确要求该场景命中，所以实现并非严格限定所称精确类名。宿主版本只用于日志，代码未限定 40.3.0。

### 4. 容器恢复依赖不唯一的反射 getter，且异步隐藏没有绑定身份校验

[HCrashTolerance.kt:323](https://github.com/hsien926/FreedomPlus/blob/aa47f9896fb60431ae33be69fdfa78474667d052/core/src/main/java/io/github/fplus/core/hook/HCrashTolerance.kt#L323) 用 `declaredMethods.firstOrNull` 选任意无参且返回 View 子类的方法，没有唯一候选断言。新增 getter 后可能选错；没有 getter、返回 null 或调用失败时，原异常已经被清除。

本地 [BaseHook.kt](../core/src/main/java/io/github/fplus/core/base/BaseHook.kt) 第 108—110 行显示 `refresh` 使用 `handler.post`。异步任务没有校验当前绑定身份，快速复用或重绑后仍执行旧隐藏动作的风险未覆盖。

## 41.3.0 历史证据与今天设备版本的边界

此前本地静态核验保留了固定 APK 的方法映射；这些历史资料不随源码发布，不作为本次真机通过的证据。可复核的 APK 指纹和结论如下。

该历史报告针对固定 APK SHA-256 `f3f48b0e6ca811bd9ff7775054860f9e09cb47710020aab177efe1828db5cfad`，记录 AIGC 类位于 `classes22.dex`，声明方法中没有 `LJJII`、`LJJIJLIJ`，无参 `LinearLayout` getter 为 `LJJJLZIJ`。

框架 [HookEntity.kt](../xpler/src/main/java/io/github/xpler/core/entity/HookEntity.kt) 第 109—110 行只枚举目标类声明方法，因此该历史 APK 上组件级 `@OnAfter("LJJII")` 无法匹配。类仍存在，所以不会触发 PR 中仅针对 `NoneHook` 的目标类缺失告警；框架会报告缺方法，但通用 installed 日志不能作为安装成功证据。

本轮评论表情验收设备的宿主版本为 **41.3.0 / 410301**。这一事实只说明版本号，**没有验证 AIGC 行为**；不能据此认定设备 APK 与历史固定 SHA 相同，也不能将历史静态方法映射视为今天 AIGC 真机验证。

这些证据不能外推所有 41.x：旧方法不匹配不代表同类问题不存在，未来出现同名方法也不代表旧吞异常逻辑安全。

## 后续修复方向与验收要求

优先在组件选择/注册边界核验当前布局是否具备 AIGC 所需子 View。在已确认的 40.3.0 路径上，缺布局时仅不加载该组件，保持 ViewHolder 及其他组件正常绑定。若选择边界无法取得布局，再研究 onBind 前检查，同时证明跳过该方法不会破坏父类或 dispatcher 生命周期契约。

重新评估合入前至少需要：

- 固定原始 40.3.0 APK、资源和完整故障栈，核实组件选择、onBind、unBind 的完整状态变更。
- 覆盖完整布局、缺任一必需子 View、容器缺失、未知布局；健康布局正常绑定，已知不兼容布局仅跳过 AIGC。
- 用调用计数或可观测状态证明后续组件和 ViewHolder 剩余绑定继续执行，组件 hook 未安装时也不通过 bind 出口清异常伪装成功。
- 覆盖失败 item 与正常 item 连续复用、rebind、select/unselect、pause/resume、unBind，检查旧状态、旧监听器及异步任务。
- 补第 8/9 帧边界、同方法其他无 message NPE、嵌套类、多个或继承 View getter、getter 抛异常等测试。当前 9 个纯逻辑单测不覆盖 Hook 安装、布局或恢复状态。
- 在同一候选 APK 上真机复现 40.3.0 转发布局 AIGC 广告，验证播放、交互、连续滑动和后台返回；41.x 按各自 APK 独立映射与验收。

本次 1.6.1 维持主线崩溃逻辑，PR #9 留待上述证据补齐及方案收敛后重新评估，不宣称已交付 AIGC 修复或完成 41.x 兼容验证。
