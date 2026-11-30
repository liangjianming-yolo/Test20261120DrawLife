# 本地接收 Timer 心跳

在 Mac 上运行接收器并保留终端，在另一个终端给目标设备设置端口转发，然后打开含本次改动的 Debug 版。

```sh
python3 tools/receive_heartbeat.py
```

```sh
adb -s emulator-5554 reverse tcp:8765 tcp:8765
adb -s emulator-5554 logcat -s DrawLifeHeartbeat
```

Debug 版启动时立即检查，此后每分钟检查一次。首次生成的事件会打印 `ALIVE recorded`，通常在 2 分钟后再产生一条。接收器打印 `received` 和实际新增的 `new`，App 收到 HTTP 2xx 后打印 `ALIVE uploaded`。在两条心跳之间结束进程并重新打开，未到期时应看到 `check generated=false`。停止接收器后生成的心跳会留在手机，重新启动接收器后，下一条心跳到期时可以一起收到。测试接收器按安装标识和事件 ID 持久化去重。
