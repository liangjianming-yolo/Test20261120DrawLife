package com.drawlife.backgroundtoolkit.background

import android.content.Context
import androidx.annotation.Keep
import androidx.work.WorkerParameters
import com.drawlife.backgroundtoolkit.background.work.DrawLifeWorker as CurrentDrawLifeWorker

/** 旧版工具库创建的周期任务保存了这个类的完整名称。用 @Keep 保留入口，让升级前的旧任务也能正常执行。 */
@Keep
class DrawLifeWorker(context: Context, parameters: WorkerParameters) :
    CurrentDrawLifeWorker(context, parameters)
