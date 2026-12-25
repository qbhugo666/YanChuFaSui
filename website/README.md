# 言出法随项目介绍页

介绍页展示如何用中文语音点击、滑动、输入和修改文字。安装步骤、常用口令和开发说明见[仓库首页](../README.md)。

- [在线查看项目介绍页](https://yanchufasui.pages.dev/)
- [查看页面源码](publish-ready/index.html)
- [查看 GitHub 正式版](https://github.com/qbhugo666/YanChuFaSui/releases/latest)

## v0.59.21 正式版

2026 年 12 月 26 日 · versionCode 187 · Android 7.0 及以上 · 安装包约 263 MB

介绍页的下载按钮指向 [VoiceControl-v0.59.21.apk](https://github.com/qbhugo666/YanChuFaSui/releases/download/v0.59.21/VoiceControl-v0.59.21.apk)。安装包内置离线语音模型。日常指令和听写默认在手机上完成。页面的「查看隐私说明」列出了实验室两项可选服务的数据用途和关闭方法。

## 网站文件

- `publish-ready/` 包含 Cloudflare Pages 的部署入口 `index.html` 和全部静态资源。
- `project-intro.html` 是本地介绍页原稿，下载地址与部署页面一致。网站目录下的 `index.html` 保留早期版式，下载入口通往 GitHub 正式版页面。
- 本地上传包 `intro-upload.zip` 使用 `publish-ready/` 的内容，根目录包含 `index.html` 和 `assets/`。APK 由 GitHub Releases 托管。

**仅在确认 GitHub 正式版可公开下载，且下载文件的 SHA-256 与发布校验值一致后，才能部署上传包。** 部署步骤和上线检查见[上传指南](UPLOAD_GUIDE.md)。
