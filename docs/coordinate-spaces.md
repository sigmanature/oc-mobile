# 坐标空间与度量依据

适用范围：小窗 / overlay / freeform / 后续自绘小窗
最后更新：2026-12-06

---

## 为什么需要这份文档

同一个 `width/height`，在 Android 里可能属于完全不同的坐标空间。我们已经踩过三次同类问题：

| 现象 | 当时取的值 | 实际属于 |
|---|---|---|
| 状态卡只能拖到上半屏 | `Service.resources.displayMetrics` | freeform 窗口空间 |
| 四角/比例在横屏下奇怪 | `dumpsys window` 的 `mFreeformScale=0.7` | 最近任务快照，不是 live 合成比例（实际 0.598） |
| 缩小窗口后控制条被截成 575px | 用 Service context 创建 overlay ComposeView | overlay 的测量被 freeform 窗口 configuration 限制 |

共同点：**Context 和 dumpsys 字段不是中立的，它们各自携带一个度量空间。**

---

## 四个空间

### 1. Display space

逻辑 display 的坐标空间，不是物理面板像素。

```text
portrait  (0,0)-(1280,2772)
landscape (0,0)-(2772,1280)
```

包含：

- 旋转
- density
- 分辨率缩放、折叠屏、多 display
- 系统栏、刘海是空间内部的 insets

只在 `display + rotation + resolution` 状态下“固定”。多 display 时每个 display 有自己的空间。

来源：

```kotlin
displayContext.getSystemService(WindowManager::class.java).maximumWindowMetrics
WindowInsets / DisplayCutout
```

### 2. App / window space

Activity 窗口自己的坐标空间，窗口左上角是 `(0,0)`。

来源：

```kotlin
Activity 的 WindowMetrics
Activity / View 的 Context.resources
View 的 WindowInsets
```

freeform 不是 Compose 组件，也不是我们实现的；它是系统窗口模式：

```text
WINDOWING_MODE_FREEFORM
```

我们的 Compose ChatScreen 只是这个窗口里的普通内容。状态卡、控制条、角柄是另外的 overlay window，和 freeform task 是 display 下的兄弟关系：

```text
Display
 ├─ Freeform task (Activity)
 │    └─ Compose ChatScreen
 ├─ Overlay: 状态卡
 ├─ Overlay: 控制条
 ├─ Overlay: 角柄
 └─ System bars / insets
```

### 3. Task space

Task 是系统承载 Activity 栈的容器（最近任务里的一项）。freeform task 有一个矩形 bounds：

```bash
cmd activity task resize <taskId> left top right bottom
```

单位是 display 坐标，但它是**系统分配的 alloc 区域**，不一定等于用户看到的像素：

- AOSP freeform：task bounds ≈ window bounds
- MIUI：task bounds 是“虚拟大窗口”，内容按 0.6–0.7 缩放后锚在左上角

所以 task space 是 resize 的输入空间，不是最终视觉输出。

来源：

```bash
dumpsys activity activities   # Task{...} / mBounds
ShizukuShell.runCommand("cmd activity task resize ...")
```

### 4. Visible space

合成后的输出：

```text
visible = transform(task) ∩ display
```

来源：

```bash
dumpsys SurfaceFlinger
  Layer [id] Task=<taskId>#...
  toDisplayTransform={ scale x=... y=... tx=... ty=... }
```

触摸输入不是在这个空间分发的；系统会把 display 触摸映射回窗口坐标。visible space 只用于**测量/反向计算**：

```text
visible -> task allocation
```

---

## Context 的度量状态

| Context | configuration 跟随 | 适合 | 不适合 |
|---|---|---|---|
| Application / Service | 当前进程/应用配置（freeform 时跟窗口） | 业务逻辑、DataStore | display 几何、overlay 创建 |
| Activity | 该 Activity 窗口 | 窗口内 Compose 布局 | 整屏 / overlay |
| `createDisplayContext(display)` | 逻辑 display | display 尺寸、display 级视图 | 带窗口类型的 overlay |
| `createWindowContext(TYPE_APPLICATION_OVERLAY)` | 指定窗口类型 + display | overlay 的 Compose 测量与 addView | app 内容 |
| `createConfigurationContext(config)` | 显式覆盖的配置 | 指定尺寸渲染 | 系统几何 |
| device-protected context | 存储加密状态 | 数据存储 | 几何 |

关键规则：

```text
Service context 的 resources / displayMetrics
不等于 display
```

它会跟着 freeform 窗口变。overlay 的 Compose 用 Service context 创建时，测量约束会变成窗口宽度。

---

## 规则

1. **命名带空间**
   `displayWorkArea` / `taskBounds` / `visibleBounds`，禁止裸 `width/height`。
2. **来源固定**
   - display：display/window context + WindowMetrics/Insets
   - window：Activity/View 的 metrics
   - task：dumpsys / Shizuku
   - visible：SurfaceFlinger transform
3. **overlay 视图用 overlay window context**
   API30+ 用 `createWindowContext(display, TYPE_APPLICATION_OVERLAY, null)`；低版本回退 display context。
   Service/Application context 没有 display 关联，调用无 display 参数的重载会抛
   `UnsupportedOperationException: Tried to obtain display from a Context not associated with one`。
4. **动作发生时重新取**
   不缓存 `displayMetrics`、bounds、scale；比例探测有 2 秒节流。
5. **跨空间只在显式边界转换**
   - `allocationForVisible(visible)`：visible → task
   - `visibleBounds(task)`：task → visible
   - overlay 坐标始终是 display 坐标
6. **越界必须 clamp**
   探测失败时回退到上一个值/OEM 默认值，不允许几何崩掉。
7. **边界打日志**
   至少记录 `display`、`task`、`visible`、`overlayRequestedW`。

---

## 代码地图

| 空间 | 代码 |
|---|---|
| Display | `MiniWindowDisplay.kt`：`realDisplayBounds` / `realDisplayWorkArea` |
| Window | `MiniWindowHost`：状态卡固定宽度 + 位置 clamp |
| Task | `MiniWindowController.freeformBounds` / `SystemSmallWindowLauncher` |
| Visible | `FreeformScale.probe`（SurfaceFlinger live 探测） |
| Overlay context | `overlayWindowContext()`：状态卡、控制条、角柄 |

---

## 验证清单

1. 旋转后：display/work area 是否互换，task bounds 是否按新工作区 clamp
2. 缩小窗口后：控制条 Requested width 是否仍等于完整宽度，而不是窗口宽度
3. 四角预设：visible bounds 是否贴住工作区边缘
4. 从最近任务返回：live scale 是否变化，窗口比例是否被修正
5. 多窗口/分屏：Activity 的 WindowMetrics 与 display 是否被正确区分
6. 键盘弹出：IME insets 是否只影响 window space，不影响 display/work area

---

## 后续：自绘小窗

自绘 overlay 小窗可以直接消掉 task/visible 两个空间：

```text
Overlay window 的 buffer 像素 = display 像素
```

但 display/window/IME/insets 的区分仍然存在，这份契约仍然适用。
