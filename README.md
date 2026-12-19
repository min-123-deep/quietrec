# 静录（QuietRec）— 不打扰游戏的录屏

一个纯 framework 实现的 Android 录屏 App：**没有任何悬浮窗、没有覆盖层**，只在通知栏留一条静默通知。
录游戏时画面不被遮挡、不弹窗、不响铃，走硬件编码，性能占用很低。

## 安装

APK 已生成：`/sdcard/Download/DSH-Go/静录-1.3.apk`（即手机「下载/DSH-Go」目录）

1. 用文件管理器点开该 APK；
2. 首次安装会提示「允许安装未知应用」，给文件管理器权限即可；
3. 安装完桌面出现「静录」图标。

> 签名是自签名的（v3 方案），所以系统会提示「来源未知」，这是正常的。

## 使用

1. 打开「静录」，选画质（流畅 540p / 均衡 720p / 高清 原生），决定是否录游戏内声音；
2. 点「开始录屏」→ 系统弹一次录屏授权，点「开始录制」；
3. 直接切回游戏，正常玩；
4. 要停下时下拉通知栏点「停止」，或回到静录点「停止录屏」。

视频存到：**相册 › Movies › 静录**，文件名 `静录_日期_时间.mp4`。

## 版本

- **v1.3**：录屏授权改为强制「整个屏幕」（Android 14+ 若只选了单个应用，切到别处画面会停）；日志导出到 `下载/DSH-Go/quietrec-log.txt`；视频连续 5 秒无帧时记告警。
- **v1.2**：加诊断日志（`Android/data/com.quietrec/files/recorder.log`）；视频编码异常退出时自动收尾，不再留下「画面早停、音轨拖尾」的文件。用于排查「切换应用后画面停止」。
- **v1.1**：修复音轨比视频轨长约 1 秒（结尾画面停住、声音还在）。原因：AAC 音频先于视频首帧开始录，两轨各自从 0 计时。现在等视频首帧真正产出后才开始收音，两条轨同时起步、同时收尾。
- **v1.0**：首个版本。

## 为什么"不打扰"

| 设计 | 作用 |
|---|---|
| 无悬浮窗 / 无覆盖层 | 不遮挡、不拦截触摸、游戏不会掉帧 |
| Foreground Service + 低优先级通知 | 后台稳定录制，通知静默、不弹 heads-up |
| 硬件 H.264 编码（MediaCodec） | 几乎不占 CPU，不抢 GPU 渲染 |
| AudioPlaybackCapture 直采 | 录游戏内声音，不需要麦克风、不需要 root |
| 旋转自动重建管线 | 竖屏启动 App、切到横屏游戏时自动换成人像/横屏正确几何，不会录出旋转画面 |

## 已知限制

- **游戏若声明了 `FLAG_SECURE` 或禁止音频捕获**，画面会黑屏 / 没有声音。这是系统级限制，不 root 无解。
- Android 14+ 每次开始录制都必须点一次系统授权弹窗（系统强制，无法绕过）。
- 录制中途旋转屏幕会切成新文件（前一段 <1 秒的片段会被自动丢弃）。
- 只录游戏/媒体声音，不录麦克风；音画同步以视频首帧为基准。

## 源码与构建

```
/root/workspace/android/
├── app/                 # 源码（Java，无 Gradle/AndroidX 依赖）
│   ├── AndroidManifest.xml
│   ├── res/             # 资源（图标、主题、字符串）
│   └── java/com/quietrec/
│       ├── MainActivity.java     # 界面：画质 / 声音 / 开始停止
│       └── RecorderService.java  # 前台服务：编码管线 + 旋转重建
├── build.sh             # 一键打包（aapt2 + javac + d8 + apksigner）
├── sdk/                 # build-tools 34 + platform-36 android.jar
└── out/quietrec.apk     # 构建产物
```

重新打包：

```bash
bash /root/workspace/android/build.sh
```

技术要点：arm64 主机上官方 build-tools 只有 x86_64 二进制，脚本通过
`qemu-x86_64-static -L /usr/lib/x86_64-linux-gnu` 运行 aapt2 / zipalign。

编译：`javac --source 11 --target 11 -classpath android.jar`，dex 用 `d8 --min-api 29`，
签名 `apksigner`（自签密钥 `quietrec.jks`，口令 `quietrec`）。
