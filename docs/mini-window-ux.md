# 小窗 / Mini window UX 经验与设计笔记

记录人：Nanzhe + agent
适用范围：`app/src/main/kotlin/dev/minios/ocremote/ui/mini/` 与 Shizuku freeform 小窗
最后更新：2026-12-06

---

## 1. 现状

- 系统小窗通过 Shizuku 以 `freeform` task 启动，控制条（文中称 SLM，Small-window Manager）是 `TYPE_APPLICATION_OVERLAY`。
- SLM 提供：⠿ 拖动、S/M/L 尺寸、四角预设、关闭。
- 拖动已改为“预览框跟手，松手一次 resize”，避免每个移动事件触发 ChatScreen 重排。
- MIUI 把 freeform 内容按 0.7 缩放放在 task 左上角，因此四角预设按“可见窗口”补偿 task bounds。

## 2. 已确认的现象

### 2.1 系统接管移动权

- 小窗打开时进入最近任务，系统会把小窗浮动/重新布局，移动权被系统接管。
- 点一下我们的 SLM 后，管理权又回到我们这边。
- 接管期间系统可能改变 task 的 bounds，甚至改变 freeform 的可见缩放比例；我们的 `freeformBounds` 还停留在上一次自己发送的值。

后果：

- SLM 锚点位置不对；
- 下一次 S/M/L 或四角预设按旧尺寸计算，出现“奇怪的比例”；
- 如果系统把可见比例从 0.7 改成别的值，四角补偿和尺寸都会偏。

### 2.2 缩放是离散的

- 现在只有 S/M/L 三档，点一下瞬间跳变。
- 移动有预览框，缩放没有；缩放过程看不到目标尺寸。
- 缺少“拖动边/角自由缩放”和“最大化/还原”。

### 2.3 横屏适配缺失

- 横屏时 S/M/L 仍按工作区的宽、高比例同时缩放。
- 期望：横屏下**保留宽度、压低高度**（宽屏小窗应该更扁），保证聊天内容和输入框可见。
- 旋转后没有重新按新方向计算预设，窗口可能压到导航栏/刘海或留出奇怪空白。

### 2.4 快速放大

- 目前没有“快速点小窗放大”的手势；SLM 也没有最大化按钮。

## 3. 根因（代码层）

1. `MiniWindowController.freeformBounds` 只记录我们最后一次请求的 allocation，不监听系统的 task 变化。
2. `freeformContentScale()` 硬编码 Xiaomi = 0.7；系统接管后可能不再是 0.7。
3. `applyFreeformPreset()` / `clampAllocationToVisible()` 只按工作区比例，没有方向分支。
4. 缩放没有预览层；每次 resize 都直接改 task。

## 4. 短期修复计划

### 4.1 动作前重新读取真实几何

- 在以下时机通过 Shizuku 查询当前 task 的真实 bounds，更新 `freeformBounds`：
  - SLM 被触摸（拖动/缩放开始）；
  - 点 S/M/L 或四角预设；
  - `MainActivity.onResume` 或从最近任务返回。
- 查询命令：`dumpsys activity activities` 中该 task 的 `mBounds`。
- 如果可解析，同时读取当前 freeform 可见缩放（`dumpsys window` snapshot 的 `mFreeformScale`），不要长期依赖硬编码 0.7；读取失败再回退 0.7。

### 4.2 横竖屏预设矩阵

以 `realDisplayWorkArea()` 为准，按方向分别定义：

| 方向 | S | M | L |
|---|---|---|---|
| 竖屏 | 宽 0.60 / 高 0.45 | 宽 0.75 / 高 0.60 | 宽 0.88 / 高 0.75 |
| 横屏 | 保留宽度（约 0.55–0.70），高度压到 0.55–0.75 | 保留更宽，高度适中 | 接近全宽，高度 0.8–0.9 |

- 横屏原则：**宽度优先，高度受控**；不要等比缩小。
- 旋转后若当前窗口超出新工作区，自动 clamp 并重新 anchor SLM。
- 预留刘海/挖孔/导航栏：始终用 `realDisplayWorkArea()`。

### 4.3 缩放预览

- SLM 增加一个角部手柄（或长按 S/M/L 进入自由缩放）。
- 拖动时只更新一个半透明预览矩形（位置 + 尺寸），松手发一次 `task resize`。
- 预览阶段不触发 ChatScreen 重排。
- 可选：双指捏合、双击标题栏最大化/还原。

### 4.4 最大化/还原

- SLM 增加“最大化”预设：工作区全尺寸（保留系统栏）。
- 记住最大化前的 bounds，再点一次还原。

### 4.5 已实现（2026-12-06）

- `FreeformScale`：手动覆盖 → dumpsys 探测 → 厂商回退；启动后和从最近任务返回时重新探测
- 探测优先使用 **SurfaceFlinger 的 task layer transform**（真实合成比例），`dumpsys window` 的 TaskSnapshot `mFreeformScale` 只作为回退。实测横屏 snapshot=0.7，而 live=0.5979
- 探测到比例变化时，用最后一次“目标可见窗口”重新计算 task bounds，避免窗口比例错误
- `FreeformControlBar`：⠿ 移动、⤡ 自由缩放（预览框，松手提交）、⛶ 最大化/还原
- 窗口右下角新增独立拖动柄，拖动时同样走“预览 → 松手提交”；最小尺寸从 240×180dp 降到 120×100dp，不再卡在固定宽度
- overlay 视图改用 display context 创建：Service 的 configuration 会跟随 freeform 窗口，之前缩小窗口后控制条被限制到 575px
- 预设改为“可见窗口比例”，横屏单独一套比例；旋转时保留宽度、压低高度并重新 clamp
- 最大化状态旋转后保持最大化（否则会变成半宽条）
- 附带修复 `OpenCodeConnectionService`：`startForegroundService` 后先 `startForeground`，再做 SSH/网络，避免隧道超时触发 service ANR

## 5. 回归测试清单（每次改小窗必跑）

1. **B 站视频横竖屏**：打开 B 站 → 播放视频 → 旋转横屏/竖屏 → 检查小窗是否遮挡播放控件、字幕、评论区输入框。
2. **最近任务接管**：小窗打开 → 进最近任务 → 点另一个应用 → 回到 OC Mobile → 检查 SLM 位置、窗口大小、比例是否正常；再点 S/M/L/四角是否正确。
3. **移动**：拖到四个角、贴边、跨过导航栏/状态栏；松手后 bounds 与可见窗口一致。
4. **缩放**：S/M/L、四角、最大化/还原；横屏下宽度是否保留、高度是否受控。
5. **快速放大**：双击/点按小窗是否能快速最大化，且不误触聊天内容。
6. **键盘**：小窗内打开输入法 → 旋转 → 检查输入框是否被 IME 遮挡。
7. **导航方式**：手势导航与三键导航各测一次，底部安全区是否一致。
8. **Shizuku 断开**：小窗开着时停掉 Shizuku → 移动/缩放应有提示；重启后能恢复。
9. **PiP 回退**：关闭悬浮窗权限 → 打开小窗应回退 PiP，且提示正确。

## 6. 开发经验（流程层）

写 UI/功能不是主要难点；难点是**一开始就把横竖屏、系统接管、视觉遮挡纳入设计**。

- 任何窗口尺寸/位置逻辑，都必须同时考虑 portrait / landscape / 分屏 / 最近任务接管。
- 不要缓存 `Context.resources.displayMetrics` 或最后一次 resize 的结果；动作发生时重新读。
- 手势交互统一“预览 → 松手提交”，避免中途重排。
- 每加一个窗口操作，先写一条对应的“遮挡/横竖屏”测试用例。
- 系统可能随时改变窗口（recents、旋转、厂商小窗），我们的状态必须可被系统覆盖后重新同步。

## 7. 长期方向：自己的小窗 UI

目标：不依赖 Shizuku freeform，自己控制窗口位置/尺寸/缩放/贴边，跨 Android 版本和厂商。

### 7.1 方案

- 用 `TYPE_APPLICATION_OVERLAY`（或 `TYPE_APPLICATION` + 权限）承载**真实 ChatScreen composable**。
- 自建 `WindowFrameController`：
  - 拖动：移动整个 overlay；
  - 缩放：边/角手柄，最小尺寸、最大工作区；
  - 贴边/四角/最大化/还原；
  - 横竖屏重排；
  - 记住每个方向的位置与尺寸。
- 复用现有 `MiniSessionMonitor` / ChatScreen，不复制消息/附件/语音逻辑。

### 7.2 需要提前验证的问题

- Overlay 窗口的 IME 焦点与输入法弹出（`FLAG_NOT_FOCUSABLE` 必须去掉，处理返回键/焦点）。
- 生命周期与前台服务：进程被杀、锁屏、分屏。
- 是否需要在最近任务中可见；是否需要 PiP 作为回退。
- 厂商对 overlay 的额外限制（MIUI 每次安装会重置悬浮窗权限）。
- 多显示器/折叠屏。

### 7.3 迁移路径

1. 保留 Shizuku freeform 作为“系统小窗”入口。
2. 新增“自绘小窗”实现，共用 ChatScreen。
3. 用设置开关选择：系统小窗 / 自绘小窗 / PiP。
4. 自绘小窗稳定后，默认切换，Shizuku 只作为可选增强。

---

## 8. 相关代码

- `ui/mini/MiniWindowController.kt`：freeform 生命周期、预设、拖动/缩放、Shizuku 恢复
- `ui/mini/SystemSmallWindowLauncher.kt`：`am start --windowingMode 5`、task 复用、默认 bounds
- `ui/mini/FreeformControlBar.kt` / `FreeformControlHost.kt`：SLM UI 与拖动预览
- `ui/mini/MiniWindowDisplay.kt`：真实屏幕/工作区、MIUI 0.7 缩放
- `ui/mini/ShizukuShell.kt`：服务状态、权限、命令
- `ui/mini/MiniSessionMonitor.kt`：共享会话状态
