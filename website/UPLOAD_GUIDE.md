# 言出法随 v0.59.21 网站上传指南

2026 年 12 月 26 日 · 正式版 · versionCode 187

**先验证 GitHub 公开下载，再部署网站。** 本地页面和上传包已指向 v0.59.21，线上状态以实际访问结果为准。

## 1. 核对正式安装包

1. 在未登录 GitHub 的浏览器中打开 [v0.59.21 发布页](https://github.com/qbhugo666/YanChuFaSui/releases/tag/v0.59.21)。
2. 从公开地址下载 [VoiceControl-v0.59.21.apk](https://github.com/qbhugo666/YanChuFaSui/releases/download/v0.59.21/VoiceControl-v0.59.21.apk) 和 [SHA256SUMS.txt](https://github.com/qbhugo666/YanChuFaSui/releases/download/v0.59.21/SHA256SUMS.txt)。
3. 确认下载的 APK 约 263 MB。计算文件的 SHA-256，与发布校验文件及本地签名正式包逐项核对。下载失败或校验值不一致时，保留线上原页面，暂停部署。

## 2. 核对网站上传包

本地 `intro-upload.zip` 与 `publish-ready/` 的内容一致。ZIP 根目录直接放置 `index.html` 和 `assets/`，共 17 个文件。上传包只包含静态网页和素材，APK 由 GitHub Releases 提供。

- 桌面端使用四段 H.264 MP4，宽 720 像素，每秒 24 帧，无音轨，播放索引前置，合计 1,908,699 字节。移动端使用四张循环 WebP 动图，兼容微信等内置浏览器。
- 每次重新打包后，核对文件清单和内容，确认四组演示、静态海报、分享图片和黑色 Logo 均齐全。
- 在「查看隐私说明」中核对云端语音和 AI 操作默认关闭、按需开启、数据用途以及费用说明。

## 3. 部署与验收

通过前两项检查后，在 Cloudflare Pages 的 `yanchufasui` 项目中新建部署，上传 `intro-upload.zip`。入口为压缩包根目录的 `index.html`，无需构建命令。

部署完成后，分别用桌面和手机打开[线上首页](https://yanchufasui.pages.dev/)，核对版本、APK 下载地址和文件、隐私说明、Open Graph 分享图、Logo、反馈与联系入口。检查四组演示的静音循环、离屏暂停、静态海报和灵敏度画面裁切。
