/** The user-visible execution mode of one task. */
export type TaskMode = "run" | "dry-run"

/** Metadata captured when a running or queued task is paused. */
export interface TaskCheckpoint {
  pausedAt: number
  reason: string
  progress?: string
  partial?: string
  workspace?: string
}

export const DRY_RUN_PREFIX = "🧪 只读演练"

/**
 * The agent-side half of dry-run. The OpenCode planner profile removes write-capable tools;
 * this prompt makes the expected deliverable explicit and tells the model not to pretend it ran
 * anything that it did not actually run.
 */
export function buildDryRunPrompt(text: string): string {
  return [
    "【只读演练模式】",
    "你处于只读演练模式。不要修改文件，不要执行 shell 命令，不要发起外部写请求，不要提交、推送、部署或删除任何内容。",
    "只使用读取、搜索和代码理解能力。先检查当前只读可见的信息，再输出一份可执行计划。",
    "",
    "请严格按以下结构回答：",
    "1. 目标理解",
    "2. 拟修改的文件与原因",
    "3. 拟执行的命令或外部请求",
    "4. 风险与回滚方式",
    "5. 验证与测试计划",
    "6. 预计最终结果",
    "",
    "如果由于只读权限无法完成某项检查，请明确写出缺口，不要猜测，也不要声称已经执行。",
    "",
    "用户原始请求：",
    text,
  ].join("\n")
}

/** A continuation prompt is deliberately honest: it resumes from observed state, not a fake cursor. */
export function buildResumePrompt(original: string, checkpoint: TaskCheckpoint, resumeCount: number): string {
  const parts = [
    "【从检查点继续任务】",
    `这是第 ${resumeCount} 次从暂停检查点继续。`,
    "暂停时 Agent 进程已被中断，因此不能保证恢复被中断的单个工具调用。",
    "继续前必须先检查当前工作区、已有文件和已产生的输出，避免重复已经完成的修改或外部副作用。",
    "如果无法确认某项副作用是否已完成，请先说明并询问，不要盲目重做。",
    "",
    "原始请求：",
    original,
  ]
  if (checkpoint.progress) parts.push("", "暂停时进度：", checkpoint.progress)
  if (checkpoint.partial) parts.push("", "暂停前已输出：", checkpoint.partial.slice(-8_000))
  if (checkpoint.workspace) parts.push("", "暂停时工作区摘要：", checkpoint.workspace)
  parts.push("", "请从当前真实状态继续，并在最终回复中说明哪些步骤已完成、哪些仍需执行。")
  return parts.join("\n")
}