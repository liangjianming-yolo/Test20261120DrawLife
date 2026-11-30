package com.test.test20261120drawlife

import android.app.Application
import android.os.Process
import android.util.Log
import androidx.work.Configuration
import com.drawlife.backgroundtoolkit.BackgroundToolkit
import com.test.test20261120drawlife.background.DemoDailyReminderNotification
import com.test.test20261120drawlife.background.DemoHeartbeat
import com.test.test20261120drawlife.background.DemoToolbarNotification

internal const val LOG_TAG = "DrawLife"

class DrawLifeApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            // WorkManager 的系统任务 ID 与手动注册的 100 号 Job 分开。
            .setJobSchedulerJobIdRange(1_000, Int.MAX_VALUE)
            .build()

    override fun onCreate() {
        super.onCreate()
        Log.i(LOG_TAG, "Application.onCreate pid=${Process.myPid()}")
        // 系统广播也可能拉起应用进程，因此在 Application 中注册宿主实现。
        BackgroundToolkit.initialize(
            this,
            BackgroundToolkit.Config(
                foregroundNotification = DemoToolbarNotification,
                dailyReminderNotification = DemoDailyReminderNotification,
                heartbeat = DemoHeartbeat.config(this),
                jobId = 100,
                enablePeriodicWork = true,
                periodicWorkName = "WorkerServiceUnique",
                legacyJobServiceName = "com.test.test20261120drawlife.background.DrawLifeJobService"
            )
        )
    }
}
