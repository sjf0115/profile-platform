import { getToken } from '@/utils/auth'
import request from '@/utils/request'
import type { ApiResponse } from '@/types'

/**
 * AI 助手后端下发的流式事件（data 均为单行 JSON）。
 * - session：首个事件，回传 sessionId 用于续接会话
 * - thinking：模型思考过程增量（渲染为 DeepSeek 式可折叠思考块）
 * - delta：助手回复的增量文本
 * - tool：开始调用某个工具
 * - tool_result：工具调用结束（state: SUCCESS/ERROR/...）
 * - confirm：需要用户确认的敏感操作
 * - clarify：槽位缺失/歧义时的结构化澄清问句（带可点候选）
 * - plan_preview：写操作执行计划预览（规则树/预估人数/风险提示 + 审批入口）
 * - done：本轮对话结束
 * - error：出错
 */

/** 澄清候选项（id 用于回填，name 用于展示） */
export interface ClarifyCandidate {
  id?: string
  name?: string
}

/** 单条结构化澄清问句（对应后端 IntentResult.Clarification） */
export interface Clarification {
  /** 槽位路径，如 condition_filter[0].label */
  slotPath?: string
  /** 澄清问句 */
  question?: string
  /** 候选项（单选/多选） */
  candidates?: ClarifyCandidate[]
}

/**
 * 计划展示行（对应后端 ExecutionPlan.PlanField）。
 * 随 SSE plan_preview 事件下发，采用 camelCase（后端 SSE 走 JSONUtils，非 Spring 的 SNAKE_CASE）。
 */
export interface PlanField {
  /** 字段名，如「圈选实体」 */
  label?: string
  /** 字段值，如「用户(user_id)」 */
  value?: string
  /** 语义类型：text-普通文本 / condition-圈选条件树 / estimate-预估人数 / target-投递目标 */
  kind?: 'text' | 'condition' | 'estimate' | 'target' | string
}

/**
 * 写操作执行计划预览（对应后端 ExecutionPlan，随 SSE plan_preview 下发，camelCase）。
 * LLM 只生成计划、绝不落库；用户一次审批后经后端确定性执行器落库。
 */
export interface PlanPreview {
  /** 计划ID（审批往返定位） */
  planId?: string
  /** 意图，如 GROUP_CREATE */
  intent?: string
  /** 人类可读动作，如「创建人群」 */
  action?: string
  /** 计划标题 */
  title?: string
  /** 一句话摘要（同时作为助手回复文本） */
  summary?: string
  /** dry-run 预估人数（null 表示不适用或预估失败） */
  estimatedCount?: number | null
  /** 规则树/参数的可读展示行 */
  fields?: PlanField[]
  /** 风险提示（如预估为 0、名称自动命名、segments 暂不合并等） */
  warnings?: string[]
  /** 圈选原因/补充说明（可选） */
  reason?: string
}

export type AgentStreamEvent =
  | {
      type: 'session'
      sessionId: string
      /** 本轮用户消息序号（编辑重发定位用） */
      userTurnNo?: number
      /** 本轮助手消息序号 */
      assistantTurnNo?: number
    }
  | { type: 'delta'; content: string }
  | { type: 'thinking'; content: string }
  | { type: 'tool'; name: string }
  | { type: 'tool_result'; name: string; state: string }
  | { type: 'confirm'; tools: string[] }
  | { type: 'clarify'; text?: string; clarifications?: Clarification[] }
  | { type: 'plan_preview'; text?: string; plan?: PlanPreview }
  | { type: 'done' }
  | { type: 'error'; message: string }

export interface ChatStreamHandlers {
  /** 每收到一个事件回调 */
  onEvent: (event: AgentStreamEvent) => void
  /** 传输层错误（网络/HTTP 非 2xx） */
  onError?: (message: string) => void
  /** 流正常结束 */
  onComplete?: () => void
  /** 用于中断请求 */
  signal?: AbortSignal
}

export interface ChatPayload {
  message: string
  session_id?: string
  /** 重新生成：复用会话最后一条用户消息重跑，此时 message 可为空 */
  regenerate?: boolean
}

/**
 * 以 fetch + ReadableStream 方式消费后端 SSE 流（携带 Authorization 头，不使用 EventSource）。
 *
 * 后端经 vite 代理：前端 `/api/agent/chat` -> 后端 `/agent/chat`。
 */
export async function streamChat(
  payload: ChatPayload,
  handlers: ChatStreamHandlers
): Promise<void> {
  const token = getToken()
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Accept: 'text/event-stream',
  }
  if (token) {
    headers['Authorization'] = `Bearer ${token}`
  }

  let response: Response
  try {
    response = await fetch('/api/agent/chat', {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
      signal: handlers.signal,
    })
  } catch (e: any) {
    if (e?.name === 'AbortError') return
    handlers.onError?.(e?.message || '网络请求失败')
    return
  }

  if (!response.ok) {
    const msg =
      response.status === 401
        ? '登录已过期，请重新登录'
        : `请求失败（HTTP ${response.status}）`
    handlers.onError?.(msg)
    return
  }
  if (!response.body) {
    handlers.onError?.('当前浏览器不支持流式响应')
    return
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  try {
    for (;;) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })

      // SSE 事件以空行（\n\n）分隔
      const chunks = buffer.split('\n\n')
      buffer = chunks.pop() || ''
      for (const chunk of chunks) {
        for (const rawLine of chunk.split('\n')) {
          const line = rawLine.trimEnd()
          if (!line.startsWith('data:')) continue
          const dataStr = line.slice(5).trim()
          if (!dataStr) continue
          try {
            handlers.onEvent(JSON.parse(dataStr) as AgentStreamEvent)
          } catch {
            // 忽略无法解析的分片
          }
        }
      }
    }
    handlers.onComplete?.()
  } catch (e: any) {
    if (e?.name === 'AbortError') return
    handlers.onError?.(e?.message || '流式读取失败')
  }
}

/** 会话摘要（侧边栏列表项） */
export interface AgentSessionInfo {
  session_id: string
  title: string
  /** 最后活跃时间（毫秒时间戳） */
  last_active_at: number
}

/** 历史回放中的工具步骤 */
export interface HistoryToolStep {
  name: string
  state: 'success' | 'error'
}

/** 历史回放单轮消息 */
export interface HistoryTurn {
  role: 'user' | 'assistant'
  content: string
  /** 助手消息状态：ok-正常, stopped-用户中断, error-失败 */
  status?: 'ok' | 'stopped' | 'error'
  /** 消息序号（编辑历史消息后截断重发用） */
  turn_no?: number
  tools: HistoryToolStep[]
  /** 模型思考过程全文（思考模式开启时落盘） */
  thinking?: string
  /** 思考累计耗时（毫秒） */
  think_ms?: number
}

/** AI 助手会话管理 API（MySQL 持久化会话） */
export const agentSessionApi = {
  /** 当前用户会话列表（按最后活跃时间倒序；keyword 非空时按标题搜索） */
  listSessions: (keyword?: string) =>
    request.get<ApiResponse<AgentSessionInfo[]>>('/agent/sessions', {
      params: keyword ? { keyword } : undefined,
    }),

  /** 会话历史回放（含工具轨迹） */
  getHistory: (sessionId: string) =>
    request.get<ApiResponse<HistoryTurn[]>>(`/agent/sessions/${sessionId}/history`),

  /** 重命名会话标题 */
  renameSession: (sessionId: string, title: string) =>
    request.put<ApiResponse<boolean>>(
      `/agent/sessions/${sessionId}/title`,
      null,
      { params: { title } }
    ),

  /** 删除单个会话 */
  deleteSession: (sessionId: string) =>
    request.delete<ApiResponse<boolean>>(`/agent/sessions/${sessionId}`),

  /** 截断会话：删除 turn_no >= fromTurn 的全部消息（编辑历史消息后重发前调用） */
  truncateMessages: (sessionId: string, fromTurn: number) =>
    request.delete<ApiResponse<boolean>>(`/agent/sessions/${sessionId}/messages`, {
      params: { fromTurn },
    }),

  /** 清空当前用户全部会话 */
  clearSessions: () => request.delete<ApiResponse<boolean>>('/agent/sessions'),
}

/**
 * 计划审批结果（对应后端 PlanResultVO，REST 返回，采用 snake_case）。
 * 注意：REST 走 Spring 的 SNAKE_CASE 序列化，与 SSE（camelCase）命名不同。
 */
export interface PlanResult {
  /** 计划ID（前端据此定位对应卡片） */
  plan_id?: string
  /** 意图，如 GROUP_CREATE */
  intent?: string
  /** 终态：executed-已执行 / rejected-已拒绝 / failed-执行失败 */
  status?: 'executed' | 'rejected' | 'failed' | string
  /** 是否执行成功（仅 executed 为 true） */
  success?: boolean
  /** 人类可读结果摘要 */
  message?: string
  /** 幂等命中：本次未重复执行，复用了同幂等键的历史成功结果 */
  deduped?: boolean
  /** 新建人群ID（GROUP_CREATE 成功时回填） */
  group_id?: string
  /** 新建人群名称（GROUP_CREATE 回填） */
  group_name?: string
  /** 预估/实际人数（GROUP_CREATE 回填，可为 null） */
  estimated_count?: number | null
}

/**
 * 计划级审批：批准执行 / 拒绝一个待执行计划（独立 REST 往返，不占用 SSE 对话流）。
 *
 * 请求体经 Spring SNAKE_CASE 反序列化为后端 PlanApproveRequest，故字段用 snake_case。
 */
export function approvePlan(planId: string, approved: boolean, sessionId?: string) {
  return request.post<ApiResponse<PlanResult>>('/agent/plan/approve', {
    plan_id: planId,
    approved,
    session_id: sessionId,
  })
}
