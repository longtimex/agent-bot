import type { ApiTask } from "./apiTaskTypes.js"
import { maskSecretValues } from "./secretVault.js"

/** Mask every task field that may be rendered or persisted, including nested checkpoints. */
export function maskTaskSecrets(task: ApiTask): void {
  const mask = (value: string | undefined): string | undefined =>
    value === undefined ? undefined : maskSecretValues(value)
  // Prompts and resume material can echo a value the model just saw; mask them too so
  // neither the paused record nor a later retry can persist the credential.
  task.text = mask(task.text) ?? task.text
  task.resumeText = mask(task.resumeText)
  task.partial = mask(task.partial)
  task.progress = mask(task.progress)
  task.reply = mask(task.reply)
  task.error = mask(task.error)
  if (task.secretRequests) {
    for (const request of task.secretRequests) {
      if (request.purpose) request.purpose = mask(request.purpose)
    }
  }
  if (task.checkpoint) {
    task.checkpoint = {
      ...task.checkpoint,
      reason: mask(task.checkpoint.reason) ?? task.checkpoint.reason,
      ...(task.checkpoint.progress ? { progress: mask(task.checkpoint.progress) } : {}),
      ...(task.checkpoint.partial ? { partial: mask(task.checkpoint.partial) } : {}),
      ...(task.checkpoint.workspace ? { workspace: mask(task.checkpoint.workspace) } : {}),
    }
  }
}