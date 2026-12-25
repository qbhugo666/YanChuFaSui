# 言出法随 · 品牌图形规范

[设计规范原图](design/logo-spec.png) · [Android 图形资源](app/src/main/res) · [圆形标志实现](app/src/main/java/com/voicecontrol/app/LogoCircleView.kt)

品牌标志由圆点和带深凹口的实心箭头组成。应用统一使用从设计原图提取的位图，保留原始轮廓和抗锯齿边缘。不同场景可以调整尺寸和底色，图形始终等比缩放。

## 应用内标志

| 使用位置 | 资源 | 显示规则 |
| --- | --- | --- |
| 主页、关于页和聆听状态卡 | [白色图形](app/src/main/res/drawable-nodpi/ic_logo_glyph_white.png) | 在品牌蓝圆形上居中显示，图形宽度为圆直径的 **56.7%** |
| [主页顶栏](app/src/main/res/layout/activity_main.xml) | [浅色主题](app/src/main/res/drawable-nodpi/tile_logo.png) · [深色主题](app/src/main/res/drawable-night-nodpi/tile_logo.png) | 使用对应主题的圆角方形位图，按 30 dp 显示 |

原始白色图形为 133 × 112 像素。圆点、间距和箭头的宽度分别约占图形的 32%、12% 和 56%。这些比例仅用于核对原图，代码和矢量资源中均不重新绘制轮廓。

## 桌面图标

- **常规图标**　以设计原图中的 256 × 256 像素深色方形图标为源，按屏幕密度输出 48、72、96、144 和 192 像素的 `mipmap-*/ic_launcher.png`。
- **自适应图标**　[图标配置](app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml) 使用 `#0B0B0B` 背景。前景与单色图层共用 `@mipmap/ic_launcher_fg`。各密度位图预留边距，避免部分桌面将图形拉伸至整个画布。

## 品牌色

| 色名 | 色值 | 用途 |
| --- | --- | --- |
| Ink | `#111111` | 主要文字与图形 |
| Paper | `#F7F7F5` | 浅色背景与深底图形 |
| Deep | `#0B0B0B` | 深色图标背景 |
| Slate | `#6F6F68` | 辅助文字 |
| Accent Blue | `#246BFE` | 圆形标志底色 |

## 更新与验收

品牌规范与标志变更须经项目负责人确认。更新时从批准的设计原图重新提取资源，保持透明通道与原始宽高比。应用的按钮和悬浮胶囊使用各自的主题色，调整品牌色时需单独评估这些界面。

在真机上分别检查浅色和深色主题，对照设计原图核验主页、关于页、聆听状态卡和桌面图标的轮廓、留白及居中位置。
