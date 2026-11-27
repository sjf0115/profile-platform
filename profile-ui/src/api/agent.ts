import { getToken } from '@/utils/auth'
import request from '@/utils/request'
import type { ApiResponse } from '@/types'

/**
 * AI 助手后端下发的流式事件（data 均为单行 JSON）。
 * - session：首个事件，回传 sessionId 用于续接会话
 * - delta：助手回复的增量文本
 * - tool：开始调用某个工具
 * - tool_result：工具调用结束（state: SUCCESS/ERROR/...）
 * - confirm：需要用户确认的敏感操作
 * - done：本轮对话结束
 * - error：出错
 */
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
  | { type: 'tool'; name: string }
  | { type: 'tool_result'; name: string; state: string }
  | { type: 'confirm'; tools: string[] }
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
