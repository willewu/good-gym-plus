# GoodGYM Cam（手机摄像头推流）

把 Android 手机变成 Good-GYM 的网络摄像头：相机画面以 MJPEG over HTTP 推到局域网，
电脑端在「工具 → 连接手机摄像头」里发现并连接。手机端不做识别，计数全部在电脑上完成。

## 构建

```bat
cd D:\ai_test\Good-GYM\android-app
gradlew.bat :app:assembleDebug
```

产物：`app\build\outputs\apk\debug\app-debug.apk`

首次构建需要联网拉取 AGP / CameraX 依赖，仓库已配置阿里云镜像。
`local.properties` 里的 `sdk.dir` 指向本机 SDK，**不要提交**。

## 安装与使用

1. `adb install -r app\build\outputs\apk\debug\app-debug.apk`，或直接把 APK 传到手机安装。
2. 手机与电脑连接**同一个 WiFi**（手机开热点、电脑连手机热点也算同一网段）。
3. 打开 App → 允许相机与通知权限 → 点「开始推流」。
4. 屏幕上会显示 `http://<手机IP>:8080/video`。
5. 电脑端 Good-GYM → 菜单「工具 → 连接手机摄像头」：
   - 列表里会出现 `GoodGYM-<机型>`（mDNS 自动发现），点选 → 连接；
   - 或手动填 IP 与端口 8080 → 先「测试连接」再「连接」。
6. 连接成功后画面出现在「摄像头画面」区，再做动作即可计数。

## 机位建议

侧视、镜头垂直于运动平面、全身入镜。App 输出的是**未经旋转的原始缓冲**：
手机横放（侧视仰卧起坐）时画面是横向的，电脑端保持「竖屏模式」关闭；
手机竖着架时，在电脑端打开「竖屏模式」把画面转正。
旋转手机后请停止并重新开始推流，以刷新方向。

## 端口与协议

- `GET /video` → `multipart/x-mixed-replace; boundary=frame`，每帧 JPEG（640x480, q60, 20fps）
- `GET /status` → `{"device","version","resolution","fps","port"}`
- 单客户端：新的连接会踢掉旧连接
- 入站连接会校验是否与手机同一网段，不同网段直接断开

## 排障

| 现象 | 处理 |
|---|---|
| 电脑列表里看不到手机 | 路由器可能开了「AP 隔离/客户端隔离」或屏蔽了组播；改用手动输入 IP |
| 手动连接提示不在同一网段 | 确认两者连的是同一个 WiFi，而不是一个连 WiFi、一个连有线/热点 |
| 连上了但黑屏 | 检查手机是否在推流（通知栏应有「正在推流」），点一次「测试连接」看是否回显分辨率 |
| 画面方向不对 | 调整电脑端「竖屏模式」，或横放/竖放手机后重启推流 |
| 后台一段时间后断开 | 系统省电策略杀掉了进程；在系统设置里给 GoodGYM Cam 关闭电池优化 |
| 电脑端断线 | Good-GYM 会按 1/2/4/8 秒退避自动重连，网络恢复后自动续上 |
