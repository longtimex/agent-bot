package com.agentbot.app.ui

import androidx.lifecycle.viewModelScope
import com.agentbot.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

fun AppViewModel.refreshReminders() {
    if (remindersBusy) return
    remindersBusy = true
    guarded("加载提醒", onError = {
        remindersError = if (it.pushUnavailable()) null else "无法加载提醒：${it.message}"
        remindersBusy = false
    }) {
        remindersError = null
        remindersUnavailable = null
        try {
            // /info may have been read before a chat channel was paired. A 409 from the list
            // is authoritative, so retrying here also refreshes the reason the page shows.
            serverInfo = api.info(conn())
            reminders = api.reminders(conn())
        } catch (err: Exception) {
            remindersUnavailable = err.pushUnavailableReason()
            throw err
        } finally {
            remindersBusy = false
        }
    }
}

internal fun AppViewModel.refreshRemindersQuietly() = quietly({ remindersError = "无法加载提醒：$it" }) {
    try {
        serverInfo = api.info(conn())
        reminders = api.reminders(conn())
        remindersError = null
        remindersUnavailable = null
    } catch (err: Exception) {
        remindersUnavailable = err.pushUnavailableReason()
        throw err
    }
}

fun AppViewModel.refreshSchedules() {
    if (schedulesBusy) return
    schedulesBusy = true
    guarded("加载定时任务", onError = {
        schedulesError = if (it is ApiException && it.code == 409) null else "无法加载定时任务：${it.message}"
        schedulesBusy = false
    }) {
        schedulesError = null
        schedulesUnavailable = null
        try {
            serverInfo = api.info(conn())
            schedules = api.schedules(conn())
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            schedulesUnavailable = err.pushUnavailableReason()
            throw err
        } finally {
            schedulesBusy = false
        }
    }
}

internal fun AppViewModel.refreshSchedulesQuietly() = quietly({ schedulesError = "无法加载定时任务：$it" }) {
    try {
        serverInfo = api.info(conn())
        schedules = api.schedules(conn())
        schedulesError = null
        schedulesUnavailable = null
    } catch (err: Exception) {
        schedulesUnavailable = err.pushUnavailableReason()
        throw err
    }
}

/** The server's 409 here means the deployment has no chat delivery target. */
private fun Throwable.pushUnavailableReason(): String? =
    if (this is ApiException && code == 409) message else null

private fun Throwable.pushUnavailable(): Boolean = this is ApiException && code == 409

fun AppViewModel.refreshStatus() {
    if (statusBusy) return
    statusBusy = true
    guarded("加载状态", onError = { statusError = "无法加载运行状态：${it.message}" }) {
        statusError = null
        try {
            status = api.status(conn())
            val (summary, days) = api.usage(conn())
            usage = summary
            trend = days
            dailyReport = api.usageReport(conn())
            serverInfo = api.info(conn())
            budgetStatus = runCatching { api.budget(conn()) }.getOrNull()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            statusError = "无法加载运行状态：${err.message}"
        }
        statusBusy = false
    }
}

fun AppViewModel.updateBudget(dailyUsd: Double?, monthlyUsd: Double?, onDone: (Boolean) -> Unit = {}) {
    viewModelScope.launch {
        try {
            val res = api.setBudget(conn(), dailyUsd, monthlyUsd)
            budgetStatus = res
            toast = res.message ?: "费用预算已更新"
            onDone(true)
        } catch (err: Exception) {
            toast = "更新预算失败：${err.message}"
            onDone(false)
        }
    }
}

fun AppViewModel.refreshApprovals() {
    if (approvalsBusy) return
    approvalsBusy = true
    viewModelScope.launch {
        try {
            approvalsView = api.approvals(conn())
            approvalsError = null
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            approvalsError = "读取审批列表失败：${err.message}"
        } finally {
            approvalsBusy = false
        }
    }
}

fun AppViewModel.refreshApprovalsQuietly() {
    silent {
        approvalsView = api.approvals(conn())
        approvalsError = null
    }
}

fun AppViewModel.setApprovalMode(mode: String, onDone: () -> Unit = {}) {
    viewModelScope.launch {
        try {
            val res = api.setApprovalMode(conn(), mode)
            approvalsView = res
            approvalsActionError = null
            toast = res.message ?: "审批模式已更新"
        } catch (err: Exception) {
            approvalsActionError = "切换审批模式失败：${err.message}"
        } finally {
            onDone()
        }
    }
}

fun AppViewModel.decideApproval(id: String, decision: String) {
    viewModelScope.launch {
        try {
            val res = api.decideApproval(conn(), id, decision)
            approvalsView = res
            approvalsActionError = null
            toast = res.message ?: "已处理审批请求"
        } catch (err: Exception) {
            approvalsActionError = "处理审批失败：${err.message}"
        }
    }
}

fun AppViewModel.refreshWebhooks() {
    if (webhooksBusy) return
    webhooksBusy = true
    viewModelScope.launch {
        try {
            webhooksView = api.webhooks(conn())
            webhooksError = null
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            webhooksError = "读取 Webhook 列表失败：${err.message}"
        } finally {
            webhooksBusy = false
        }
    }
}

fun AppViewModel.createWebhook(name: String, promptTemplate: String, onDone: (Boolean) -> Unit = {}) {
    if (webhooksBusy) {
        onDone(false)
        return
    }
    webhooksBusy = true
    viewModelScope.launch {
        try {
            val res = api.createWebhook(conn(), name, promptTemplate)
            webhooksView = WebhooksView(hooks = res.hooks, triggerBaseUrl = res.triggerBaseUrl ?: webhooksView?.triggerBaseUrl)
            webhooksActionError = null
            toast = res.message ?: "已创建 Webhook"
            onDone(true)
        } catch (err: Exception) {
            webhooksActionError = "创建 Webhook 失败：${err.message}"
            onDone(false)
        } finally {
            webhooksBusy = false
        }
    }
}

fun AppViewModel.toggleWebhook(id: String) {
    if (webhooksBusy) return
    webhooksBusy = true
    viewModelScope.launch {
        try {
            val res = api.toggleWebhook(conn(), id)
            webhooksView = WebhooksView(hooks = res.hooks, triggerBaseUrl = webhooksView?.triggerBaseUrl)
            webhooksActionError = null
            toast = res.message ?: "已切换状态"
        } catch (err: Exception) {
            webhooksActionError = "切换 Webhook 状态失败：${err.message}"
        } finally {
            webhooksBusy = false
        }
    }
}

fun AppViewModel.testWebhook(id: String) {
    if (webhooksBusy) return
    webhooksBusy = true
    viewModelScope.launch {
        try {
            val res = api.testWebhook(conn(), id)
            webhooksView = WebhooksView(hooks = res.hooks, triggerBaseUrl = webhooksView?.triggerBaseUrl)
            webhooksActionError = null
            toast = res.message ?: "已触发测试"
        } catch (err: Exception) {
            webhooksActionError = "测试 Webhook 失败：${err.message}"
        } finally {
            webhooksBusy = false
        }
    }
}

fun AppViewModel.deleteWebhook(id: String, onDone: (Boolean) -> Unit = {}) {
    if (webhooksBusy) {
        onDone(false)
        return
    }
    webhooksBusy = true
    viewModelScope.launch {
        try {
            val res = api.deleteWebhook(conn(), id)
            webhooksView = WebhooksView(hooks = res.hooks, triggerBaseUrl = webhooksView?.triggerBaseUrl)
            webhooksActionError = null
            toast = res.message ?: "已删除 Webhook"
            onDone(true)
        } catch (err: Exception) {
            webhooksActionError = "删除 Webhook 失败：${err.message}"
            onDone(false)
        } finally {
            webhooksBusy = false
        }
    }
}

fun AppViewModel.addReminder(text: String) {
    guarded("添加提醒") {
        api.addReminder(conn(), text)
        refreshReminders()
        toast = "提醒已创建"
    }
}

fun AppViewModel.deleteReminder(id: Long) {
    guarded("删除提醒") {
        api.deleteReminder(conn(), id)
        refreshReminders()
    }
}

/** 延后一条待触发提醒，并立即同步刷新列表时间。 */
fun AppViewModel.snoozeReminder(id: Long, minutes: Int) {
    guarded("延后提醒") {
        api.snoozeReminder(conn(), id, minutes)
        refreshReminders()
        toast = "已延后 $minutes 分钟，列表已同步"
    }
}

fun AppViewModel.addSchedule(text: String) {
    guarded("添加定时任务") {
        api.addSchedule(conn(), text)
        refreshSchedules()
        toast = "定时任务已创建"
    }
}

fun AppViewModel.setSchedulePaused(id: Long, pause: Boolean) {
    guarded("暂停/恢复") {
        api.pauseSchedule(conn(), id, pause)
        refreshSchedules()
    }
}

fun AppViewModel.deleteSchedule(id: Long) {
    guarded("删除定时任务") {
        api.deleteSchedule(conn(), id)
        refreshSchedules()
    }
}

fun AppViewModel.runScheduleNow(id: Long) {
    guarded("立即执行定时任务") {
        api.runSchedule(conn(), id)
        refreshSchedules()
        toast = "已开始执行定时任务 #$id，结果会发送到当前聊天渠道"
    }
}
