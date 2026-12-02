import { ApiError, type ApiRequestContext } from "./apiCore.js"
import type { FreezeController } from "./freeze.js"

/** GET/POST /freeze. Kept separate so the main API router stays within its size guard. */
export async function routeFreeze(
  freeze: FreezeController | undefined,
  ctx: ApiRequestContext,
  readJsonBody: (req: ApiRequestContext["req"]) => Promise<Record<string, unknown>>,
  json: (res: ApiRequestContext["res"], status: number, body: unknown) => void,
): Promise<void> {
  if (!freeze) throw new ApiError(409, "当前运行环境未启用全局冻结控制")
  if (ctx.method === "GET") {
    json(ctx.res, 200, { freeze: freeze.status })
    return
  }
  if (ctx.method === "POST") {
    const body = await readJsonBody(ctx.req)
    if (typeof body.active !== "boolean") throw new ApiError(400, "active 必须是布尔值")
    const status = body.active
      ? freeze.freeze(typeof body.reason === "string" ? body.reason : undefined)
      : freeze.unfreeze()
    json(ctx.res, 200, { ok: true, freeze: status })
    return
  }
  throw new ApiError(405, "freeze 仅支持 GET 或 POST")
}