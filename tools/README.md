# DrawLife 测试工具

## 从指定设备测试真实 FCM 推送

使用包含项目 Firebase 配置的 Debug 版，在目标设备上打开一次并联网。用 `adb devices` 核对设备序列号。发送器从 `app/google-services.json` 读取项目和应用 ID，每次通过 ADB 从 `--serial` 所选设备的 `no_backup/drawlife-fcm-registration.json` 读取 Token，并核对包名、Firebase 项目和应用 ID。设备离线、Token 尚未就绪或信息不匹配时，命令会停止。每次实际发送都使用这次从设备读取的 Token。

安装发送器依赖 `python3 -m pip install -r tools/requirements.txt`。服务账号需要目标 Firebase 项目的 `cloudmessaging.messages.create` 权限。可用 `GOOGLE_APPLICATION_CREDENTIALS` 指定服务账号密钥文件，也可放在 `~/.config/drawlife-fcm/<项目 ID>/serviceAccountKey.json`。未配置密钥时，发送器依次尝试使用 `FCM_ACCESS_TOKEN` 和 gcloud 应用默认凭据。[FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/send/v1-api)

以下命令演示两个独立的真实推送测试。每轮先打开测试页，允许通知，点「关闭前台服务」，再按 Home 把 App 切到后台。等两条测试之间的系统临时启动豁免过期，并在每轮发送前检查工具栏服务已停止。保持手机亮屏、解锁、竖屏，可以同时观察普通提醒过滤条件。命令中的序列号换成实际目标设备。

```sh
adb -s emulator-5554 shell dumpsys activity services com.test.test20261120drawlife
python3 tools/send_fcm_test.py --serial emulator-5554 data --priority normal
python3 tools/send_fcm_test.py --serial emulator-5554 data --priority high
adb -s emulator-5554 logcat -s DrawLife:I DrawLife_Log:I
```

对照发送器返回的 FCM message ID 和应用日志里的 `id`，确认同一条消息的 `requested`、`received` 和 `branch`。普通或未知优先级进入提醒检查，实际 `high` 才会通过 `fcm_high_priority` 入口尝试启动工具栏。随后在 `onStartCommand` 日志核对启动来源，并在 `dumpsys activity services` 里确认该服务的 `isForeground=true`。若源为 `application`，表示由进程初始化发起；若记录 `already active`，表示发送前服务已经启动。FCM 的 HTTP 成功响应只能证明服务器已接受消息。[Firebase 优先级说明](https://firebase.google.com/docs/cloud-messaging/android-message-priority)

`--validate-only` 让 FCM 校验请求。`notification` 子命令可发送标准通知消息。后台推送经过应用自己的高／普通优先级分支时，应使用上面的 `data` 子命令。需要把所选设备的 Token 另存到本机时，使用 `sync-token`，默认保存到 `~/.config/drawlife-fcm/<项目 ID>/registration-token-<设备序列号>.json`。

```sh
python3 tools/send_fcm_test.py --serial emulator-5554 --validate-only data
python3 tools/send_fcm_test.py --serial emulator-5554 notification --title "DrawLife 测试" --body "验证通知到达"
python3 tools/send_fcm_test.py --serial emulator-5554 sync-token
```

## 本地模拟数据广播

```sh
python3 tools/simulate_fcm_data.py --serial emulator-5554 --cold-start
```

这是 Debug 版的 ADB 广播测试，用于观察本地接收器和进程启动。`--cold-start` 要求 Android 13 及以上，会先停止模拟器里的 DrawLife 并检查冷启动条件。真实 FCM 的投递优先级与后台前台服务豁免需要用 HTTP v1 实测。

## 本地接收 Timer 心跳

在 Mac 上运行接收器并保留终端，在另一个终端给目标设备设置端口转发，然后打开含本次改动的 Debug 版。

```sh
python3 tools/receive_heartbeat.py
```

```sh
adb -s emulator-5554 reverse tcp:8765 tcp:8765
adb -s emulator-5554 logcat -s DrawLifeHeartbeat
```

Debug 版启动时立即检查，此后每分钟检查一次。首次生成的事件会打印 `ALIVE recorded`，通常在 2 分钟后再产生一条。接收器打印 `received` 和实际新增的 `new`，App 收到 HTTP 2xx 后打印 `ALIVE uploaded`。在两条心跳之间结束进程并重新打开，未到期时应看到 `check generated=false`。停止接收器后生成的心跳会留在手机，重新启动接收器后，下一条心跳到期时可以一起收到。测试接收器按安装标识和事件 ID 持久化去重。
