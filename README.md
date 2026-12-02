# ComposePdfViewer

基于 [Android PdfRenderer](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer)
的 Compose PDF 阅读器，支持连续滚动、双指缩放、双击缩放以及按页等比显示。最低支持 Android 5.0（API 21）。

## 使用方式

将 [PdfViewer.kt](./compose/src/main/java/com/aitsuki/pdfviewer/compose/PdfViewer.kt) 复制到使用 Compose Foundation 和 Kotlin 协程的项目中，再传入一个本地 PDF 文件：

```kotlin
PdfViewer(pdfFile = file)
```

一些额外的参数解释：

```kotlin
PdfViewer(
    pdfFile = file,
    maxBitmapCacheBytes = 32 * 1024 * 1024, // 位图缓存上限，不是阅读器总内存上限
    minTargetRenderWidthPx = 1080, // 目标渲染宽度下限；实际位图可能受像素预算和边长限制而更窄
    maxTargetRenderWidthPx = 1600, // 目标渲染宽度上限，不影响页面布局宽度
    placeholderPageRatio = sqrt(2f), // 高 / 宽；只用于还不知道实际尺寸的页面占位
    maxZoom = 3f, // 相对于初始尺寸的最大缩放倍数；1f 禁用缩放
)
```

### 自定义状态界面

以下可选参数接受 Composable；不传则保留内置提示：

| 参数               | 显示时机               | 传给 Composable 的参数                  |
|--------------------|------------------------|-----------------------------------------|
| `loadingContent`   | 正在打开整份 PDF       | 无                                      |
| `emptyContent`     | PDF 已打开，但没有页面 | 无                                      |
| `errorContent`     | 文档打开失败           | 异常、重新打开文档的回调                |
| `pageErrorContent` | 单页渲染失败           | 从 1 开始的页码、异常、只重试该页的回调 |

单页渲染中仍显示空白占位。手势放大使用已有位图，不会触发高清重渲染。

## 其它类似项目

https://github.com/afreakyelf/Pdf-Viewer

https://github.com/GRizzi91/bouquet