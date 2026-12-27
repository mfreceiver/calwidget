# CalWidget

[![Release](https://img.shields.io/github/v/release/mfreceiver/calwidget?display_name=tag&sort=semver)](https://github.com/mfreceiver/calwidget/releases)

CalWidget 在 Android 14+ 上同步 CalDAV 日程与待办，支持离线查看、快捷新建、桌面挂件和提醒。针对小米 HyperOS 适配，按自建 Radicale 使用。

[下载 APK](https://github.com/mfreceiver/calwidget/releases) · [变更日志](CHANGELOG.md) · [发版与签名](docs/RELEASE.md)

## 下载与首次使用

1. 准备自建 Radicale 的 CalDAV 服务、地址和账户；发布版 APK 适用于 `arm64-v8a`，目标平台为小米 HyperOS 4（Android 14+）。
2. 从 [GitHub Releases](https://github.com/mfreceiver/calwidget/releases) 下载 `CalWidget-<X.Y.Z>.apk`。用 `sha256sum CalWidget-<X.Y.Z>.apk` 对照 Release 资产的 SHA256 摘要；签名证书指纹见 [发版文档](docs/RELEASE.md)。
3. 安装并打开应用，在设置中填写账户信息，测试连接并发现日历，再同步查看日程和待办。账号密码通过设备 Keystore 保护。

日历数据缓存在本地 SQLite，不接入系统日历；待办不同步到系统。通讯录同步可按需启用，详见 [产品需求](docs/REQUIREMENTS.md)。

## 构建与验证

需要 JDK 21 和 Android SDK（通过 `local.properties` 的 `sdk.dir` 或 `ANDROID_HOME` 配置）；`local.properties` 不入库。

```bash
./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

正式构建需要 release 签名凭据，缺失时会失败；发版只走 `scripts/release_build.sh`，详见 [发版文档](docs/RELEASE.md)。

## 更多文档

- [产品需求](docs/REQUIREMENTS.md) · [系统设计](docs/DESIGN.md) · [待办](docs/TODO.md)
- [0.7 架构](docs/ARCHITECTURE-0.7.md) · [0.7.2 设计](docs/DESIGN-0.7.2.md) · [初版历史里程碑](docs/HISTORY-0.1.md)
- [工程纪律](AGENTS.md) · [会话接力](docs/HANDOFF.md)

## 许可证

[MIT](LICENSE) © 2026 mfreceiver
