<template>
  <div class="agent-page">
    <!-- 左侧：历史会话侧边栏 -->
    <aside class="session-side">
      <div class="side-head">
        <el-button class="new-chat-btn" :icon="Plus" @click="handleNewSession">开启新对话</el-button>
        <el-input
          v-model="searchKeyword"
          class="search-input"
          size="small"
          placeholder="搜索会话标题"
          :prefix-icon="Search"
          clearable
        />
      </div>
      <div class="session-list">
        <template v-if="groupedSessions.length">
          <div v-for="group in groupedSessions" :key="group.label" class="session-group">
            <div class="group-label">{{ group.label }}</div>
            <div
              v-for="s in group.items"
              :key="s.session_id"
              class="session-item"
              :class="{ active: s.session_id === sessionId }"
              :title="s.title"
              @click="handleSwitchSession(s)"
            >
              <span class="session-title">{{ s.title }}</span>
              <span class="session-ops">
                <el-icon class="session-op" @click.stop="handleRenameSession(s)"><EditPen /></el-icon>
                <el-icon class="session-op session-delete" @click.stop="handleDeleteSession(s)"><Delete /></el-icon>
              </span>
            </div>
          </div>
        </template>
        <div v-else class="session-empty">{{ searchKeyword ? '未找到匹配会话' : '暂无历史会话' }}</div>
      </div>
    </aside>

    <!-- 右侧：聊天区 -->
    <div class="agent-chat">
    <!-- 顶部 -->
    <div class="chat-header">
      <div class="chat-title">
        <el-icon size="20" color="#409EFF"><ChatDotRound /></el-icon>
        <span>AI 助手</span>
        <el-tag v-if="sessionId" size="small" type="info" effect="plain" class="session-tag">
          会话 {{ sessionId.slice(0, 8) }}
        </el-tag>
      </div>
      <el-button size="small" :icon="Plus" @click="handleNewSession">开启新对话</el-button>
    </div>

    <!-- 消息区 -->
    <div ref="scrollRef" class="chat-body">
      <div v-if="messages.length === 0" class="chat-empty">
        <el-icon size="46" color="#c0c4cc"><MagicStick /></el-icon>
        <p class="empty-title">你好，我是用户画像平台智能助手</p>
        <p class="empty-desc">我可以帮你完成：创建标签、圈选人群、人群分析、人群投递。</p>
        <div class="quick-list">
          <div
            v-for="q in quickQuestions"
            :key="q"
            class="quick-item"
            @click="handleQuickAsk(q)"
          >
            {{ q }}
          </div>
        </div>
      </div>

      <div v-for="msg in messages" :key="msg.id" class="msg-row" :class="msg.role">
        <!-- 用户 -->
        <template v-if="msg.role === 'user'">
          <!-- 编辑态：就地编辑后重发 -->
          <div v-if="msg.id === editingMsgId" class="edit-box">
            <el-input
              v-model="editText"
              type="textarea"
              :rows="2"
              resize="none"
              autofocus
              @keydown="handleEditKeydown"
            />
            <div class="edit-actions">
              <el-button size="small" @click="handleCancelEdit">取消</el-button>
              <el-button
                size="small"
                type="primary"
                :disabled="!editText.trim()"
                @click="handleConfirmEdit(msg)"
              >发送</el-button>
            </div>
          </div>
          <!-- 展示态：气泡 + 悬停操作（复制 / 编辑） -->
          <template v-else>
            <div class="user-col">
              <div class="bubble user-bubble">{{ msg.content }}</div>
              <div class="user-actions">
                <el-icon class="user-op" title="复制" @click="handleCopy(msg)"><CopyDocument /></el-icon>
                <el-icon class="user-op" title="编辑" @click="handleEditUser(msg)"><EditPen /></el-icon>
              </div>
            </div>
            <el-avatar :size="34" class="avatar user-avatar">{{ userInitial }}</el-avatar>
          </template>
        </template>

        <!-- 助手 -->
        <template v-else>
          <el-avatar :size="34" :icon="MagicStick" class="avatar bot-avatar" />
          <div class="bot-col">
            <!-- 工具调用步骤 -->
            <div v-if="msg.tools.length" class="tool-steps">
              <div v-for="(t, i) in msg.tools" :key="i" class="tool-step">
                <el-icon v-if="t.state === 'running'" class="is-loading"><Loading /></el-icon>
                <el-icon v-else-if="t.state === 'success'" color="#67c23a"><CircleCheckFilled /></el-icon>
                <el-icon v-else color="#f56c6c"><CircleCloseFilled /></el-icon>
                <span class="tool-name">{{ toolLabel(t.name) }}</span>
                <span class="tool-state">{{ stateLabel(t.state) }}</span>
              </div>
            </div>

            <div class="bubble bot-bubble" :class="{ error: msg.error }">
              <div v-if="msg.content" class="bot-text" v-html="renderMarkdown(msg.content)"></div>
              <span v-if="msg.loading" class="typing">
                <i></i><i></i><i></i>
              </span>
            </div>

            <!-- 状态标记 + 操作栏（复制 / 重新生成） -->
            <div v-if="!msg.loading" class="bot-actions">
              <el-tag v-if="msg.status === 'stopped'" size="small" type="info" effect="plain">已停止</el-tag>
              <el-tag
                v-else-if="msg.status === 'error' || msg.error"
                size="small"
                type="danger"
                effect="plain"
              >回复失败</el-tag>
              <el-button link size="small" :icon="CopyDocument" @click="handleCopy(msg)">复制</el-button>
              <el-button
                v-if="isLastAssistant(msg)"
                link
                size="small"
                :icon="RefreshRight"
                @click="handleRegenerate(msg)"
              >重新生成</el-button>
            </div>
          </div>
        </template>
      </div>
    </div>

    <!-- 输入区（DeepSeek 形态：圆角容器内嵌输入 + 右下圆形发送/停止按钮） -->
    <div class="chat-footer">
      <div class="composer" :class="{ focused: composerFocused }">
        <el-input
          v-model="input"
          type="textarea"
          :rows="2"
          resize="none"
          :disabled="loading"
          class="composer-input"
          placeholder="输入你的需求，Enter 发送，Shift + Enter 换行"
          @keydown="handleKeydown"
          @focus="composerFocused = true"
          @blur="composerFocused = false"
        />
        <div class="composer-bar">
          <span class="tip">AI 生成的操作请在执行前确认，写操作会真实变更平台数据。</span>
          <button
            v-if="loading"
            type="button"
            class="round-btn stop"
            title="停止生成"
            @click="handleStop"
          >
            <span class="stop-square"></span>
          </button>
          <button
            v-else
            type="button"
            class="round-btn send"
            :disabled="!input.trim()"
            title="发送"
            @click="handleSend"
          >
            <el-icon><Promotion /></el-icon>
          </button>
        </div>
      </div>
    </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  ChatDotRound, MagicStick, Plus, Promotion, Loading,
  CircleCheckFilled, CircleCloseFilled, Delete, Search, EditPen,
  CopyDocument, RefreshRight,
} from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getLoginUser } from '@/utils/auth'
import {
  streamChat, agentSessionApi,
  type AgentStreamEvent, type AgentSessionInfo,
} from '@/api/agent'
import { marked } from 'marked'
import DOMPurify from 'dompurify'

// GFM 模式：支持表格、删除线等；breaks：单个换行也渲染为换行
marked.use({ gfm: true, breaks: true })

// 渲染助手回复的 Markdown；DOMPurify 消毒防止模型输出中的脚本/危险标签造成 XSS
const renderMarkdown = (text: string) => DOMPurify.sanitize(marked.parse(text, { async: false }))

interface ToolStep {
  name: string
  state: 'running' | 'success' | 'error'
}

interface ChatMsg {
  id: string
  role: 'user' | 'assistant'
  content: string
  tools: ToolStep[]
  loading?: boolean
  error?: boolean
  /** 助手消息状态：ok / stopped（已停止）/ error（失败） */
  status?: 'ok' | 'stopped' | 'error'
  /** 消息序号（编辑历史消息后截断重发用） */
  turnNo?: number
}

const TOOL_LABELS: Record<string, string> = {
  list_entities: '查询实体',
  list_available_datasets: '查询可用数据集',
  list_online_labels: '查询在线标签',
  get_label_operators: '查询标签操作符',
  list_datasources: '查询数据源',
  list_groups: '查询人群',
  list_analyzable_labels: '查询可分析标签',
  create_label: '创建标签',
  estimate_group: '预估人群规模',
  create_group: '创建人群',
  execute_group: '执行人群',
  analyze_label_distribution: '分析标签分布',
  save_group_analysis: '保存人群分析',
  create_export: '创建投递',
  execute_export: '执行投递',
}

const quickQuestions = [
  '有哪些实体和实体标识？',
  '帮我给某实体基于数据集字段创建一个标签',
  '圈出最近购买过 A 商品的高价值用户人群',
  '分析某人群在性别标签上的分布',
]

const messages = ref<ChatMsg[]>([])
const input = ref('')
const loading = ref(false)
const sessionId = ref('')
const scrollRef = ref<HTMLElement | null>(null)
/** 输入容器聚焦态（高亮边框） */
const composerFocused = ref(false)
/** 正在编辑的用户消息 id（空串表示无） */
const editingMsgId = ref('')
/** 编辑框内容 */
const editText = ref('')

let abortController: AbortController | null = null
let uid = 0
const genId = () => `m_${Date.now()}_${uid++}`

const userInitial = computed(() => {
  const user = getLoginUser()
  const name = user?.user_name || user?.userName || '我'
  return String(name).slice(0, 1)
})

const toolLabel = (name: string) => TOOL_LABELS[name] || name
const stateLabel = (state: ToolStep['state']) =>
  state === 'running' ? '调用中' : state === 'success' ? '完成' : '失败'

function scrollToBottom() {
  nextTick(() => {
    const el = scrollRef.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

watch(() => messages.value.map((m) => m.content.length + m.tools.length), scrollToBottom)

function handleKeydown(e: KeyboardEvent) {
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    handleSend()
  }
}

function handleQuickAsk(q: string) {
  input.value = q
  handleSend()
}

function handleNewSession() {
  handleStop()
  messages.value = []
  sessionId.value = ''
}

// ===== 历史会话侧边栏 =====
const sessions = ref<AgentSessionInfo[]>([])
const searchKeyword = ref('')

/** 侧边栏时间分组（DeepSeek 形态：今天 / 7 天内 / 30 天内 / 更早） */
const groupedSessions = computed(() => {
  const now = new Date()
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime()
  const groups: { label: string; items: AgentSessionInfo[] }[] = [
    { label: '今天', items: [] },
    { label: '7 天内', items: [] },
    { label: '30 天内', items: [] },
    { label: '更早', items: [] },
  ]
  for (const s of sessions.value) {
    const t = s.last_active_at || 0
    if (t >= startOfToday) groups[0].items.push(s)
    else if (startOfToday - t < 7 * 86400000) groups[1].items.push(s)
    else if (startOfToday - t < 30 * 86400000) groups[2].items.push(s)
    else groups[3].items.push(s)
  }
  return groups.filter((g) => g.items.length > 0)
})

async function loadSessions() {
  try {
    const res = await agentSessionApi.listSessions(searchKeyword.value.trim() || undefined)
    sessions.value = res.data.data || []
  } catch {
    // 请求拦截器已统一提示
  }
}

// 搜索防抖（300ms）
let searchTimer: ReturnType<typeof setTimeout> | null = null
watch(searchKeyword, () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(loadSessions, 300)
})

/** 重命名会话（弹出输入框） */
async function handleRenameSession(s: AgentSessionInfo) {
  let value: string
  try {
    const res = await ElMessageBox.prompt('请输入新的会话标题', '重命名会话', {
      inputValue: s.title,
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValidator: (v: string) => (v && v.trim() ? true : '标题不能为空'),
    })
    value = res.value
  } catch {
    return
  }
  try {
    await agentSessionApi.renameSession(s.session_id, value.trim())
    s.title = value.trim()
  } catch {
    // 请求拦截器已统一提示
  }
}

/** 判断是否为最后一条助手消息（仅最后一条可重新生成） */
function isLastAssistant(msg: ChatMsg) {
  const last = messages.value[messages.value.length - 1]
  return !!last && last.id === msg.id && msg.role === 'assistant'
}

/** 复制消息内容（助手回复 / 用户消息通用） */
async function handleCopy(msg: ChatMsg) {
  if (!msg.content) {
    ElMessage.warning('没有可复制的内容')
    return
  }
  try {
    await navigator.clipboard.writeText(msg.content)
    ElMessage.success('已复制到剪贴板')
  } catch {
    ElMessage.error('复制失败，请手动选择文本复制')
  }
}

/** 进入用户消息编辑态 */
function handleEditUser(msg: ChatMsg) {
  if (loading.value) return
  editingMsgId.value = msg.id
  editText.value = msg.content
  scrollToBottom()
}

/** 取消编辑 */
function handleCancelEdit() {
  editingMsgId.value = ''
  editText.value = ''
}

/** 编辑框回车发送 */
function handleEditKeydown(e: KeyboardEvent) {
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    const msg = messages.value.find((m) => m.id === editingMsgId.value)
    if (msg) handleConfirmEdit(msg)
  }
}

/**
 * 确认编辑：先截断后端该轮及之后的历史（保证模型上下文一致），
 * 再在前端移除该消息及其后内容，最后以编辑后文本走正常发送流程重发。
 */
async function handleConfirmEdit(msg: ChatMsg) {
  const text = editText.value.trim()
  if (!text || loading.value) return
  editingMsgId.value = ''
  editText.value = ''
  if (msg.turnNo != null && sessionId.value) {
    try {
      await agentSessionApi.truncateMessages(sessionId.value, msg.turnNo)
    } catch {
      return
    }
  }
  const idx = messages.value.findIndex((m) => m.id === msg.id)
  if (idx >= 0) messages.value = messages.value.slice(0, idx)
  input.value = text
  await handleSend()
}

/** 切换会话：拉取历史并回放（含工具步骤） */
async function handleSwitchSession(s: AgentSessionInfo) {
  if (s.session_id === sessionId.value) return
  handleStop()
  sessionId.value = s.session_id
  messages.value = []
  try {
    const res = await agentSessionApi.getHistory(s.session_id)
    const turns = res.data.data || []
    messages.value = turns.map((t) => ({
      id: genId(),
      role: t.role,
      content: t.content || '',
      status: t.status,
      turnNo: t.turn_no,
      error: t.status === 'error',
      tools: (t.tools || []).map((step) => ({ name: step.name, state: step.state })),
    }))
  } catch {
    messages.value = []
  }
  scrollToBottom()
}

/** 删除会话（二次确认） */
async function handleDeleteSession(s: AgentSessionInfo) {
  try {
    await ElMessageBox.confirm(`确定删除会话「${s.title}」吗？删除后不可恢复。`, '删除会话', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  try {
    await agentSessionApi.deleteSession(s.session_id)
    sessions.value = sessions.value.filter((x) => x.session_id !== s.session_id)
    if (sessionId.value === s.session_id) handleNewSession()
  } catch {
    // 请求拦截器已统一提示
  }
}

onMounted(loadSessions)

function handleStop() {
  if (abortController) {
    abortController.abort()
    abortController = null
  }
  loading.value = false
  const last = messages.value[messages.value.length - 1]
  if (last && last.role === 'assistant') {
    last.loading = false
    // 标记为已停止（与后端 doFinally 落盘的 stopped 状态一致）
    last.status = 'stopped'
    if (!last.content && last.tools.length === 0) last.content = '（已停止）'
  }
}

async function handleSend() {
  const text = input.value.trim()
  if (!text || loading.value) return

  const userMsg: ChatMsg = { id: genId(), role: 'user', content: text, tools: [] }
  messages.value.push(userMsg)
  const bot: ChatMsg = { id: genId(), role: 'assistant', content: '', tools: [], loading: true }
  messages.value.push(bot)
  input.value = ''
  loading.value = true
  scrollToBottom()

  abortController = new AbortController()

  await streamChat(
    { message: text, session_id: sessionId.value || undefined },
    {
      signal: abortController.signal,
      onEvent: (ev: AgentStreamEvent) => applyEvent(bot, ev, userMsg),
      onError: (msg: string) => {
        bot.loading = false
        bot.error = true
        bot.status = 'error'
        bot.content = bot.content || msg
        loading.value = false
      },
      onComplete: () => {
        bot.loading = false
        if (!bot.content && bot.tools.length === 0) {
          bot.content = '（本轮无文本回复）'
        }
        loading.value = false
        abortController = null
        // 刷新侧边栏（标题/最后活跃时间变化，新会话首次出现）
        loadSessions()
      },
    }
  )
}

/** 重新生成：复用会话最后一条用户消息重跑（后端删旧助手回复后重新流式作答） */
async function handleRegenerate(bot: ChatMsg) {
  if (loading.value || !sessionId.value) return
  // 重置目标气泡为流式接收态
  bot.content = ''
  bot.tools = []
  bot.error = false
  bot.status = undefined
  bot.loading = true
  loading.value = true
  scrollToBottom()

  abortController = new AbortController()
  await streamChat(
    { message: '', session_id: sessionId.value, regenerate: true },
    {
      signal: abortController.signal,
      onEvent: (ev: AgentStreamEvent) => applyEvent(bot, ev),
      onError: (msg: string) => {
        bot.loading = false
        bot.error = true
        bot.status = 'error'
        bot.content = bot.content || msg
        loading.value = false
      },
      onComplete: () => {
        bot.loading = false
        if (!bot.content && bot.tools.length === 0) {
          bot.content = '（本轮无文本回复）'
        }
        loading.value = false
        abortController = null
        loadSessions()
      },
    }
  )
}

function applyEvent(bot: ChatMsg, ev: AgentStreamEvent, userMsg?: ChatMsg) {
  switch (ev.type) {
    case 'session': {
      const isNew = !sessionId.value
      sessionId.value = ev.sessionId
      // 记录轮次序号，供后续编辑该用户消息时截断重发定位
      if (userMsg && ev.userTurnNo != null) userMsg.turnNo = ev.userTurnNo
      if (ev.assistantTurnNo != null) bot.turnNo = ev.assistantTurnNo
      // 新会话首包：立即刷新侧边栏列表
      if (isNew) loadSessions()
      break
    }
    case 'delta':
      bot.content += ev.content
      break
    case 'tool':
      bot.tools.push({ name: ev.name, state: 'running' })
      break
    case 'tool_result': {
      const step = [...bot.tools].reverse().find((t) => t.name === ev.name && t.state === 'running')
      if (step) {
        step.state = ev.state && ev.state.toUpperCase() === 'SUCCESS' ? 'success' : 'error'
      }
      break
    }
    case 'confirm':
      bot.tools.push(...(ev.tools || []).map((name) => ({ name, state: 'running' as const })))
      break
    case 'error':
      bot.error = true
      bot.content = bot.content ? `${bot.content}\n${ev.message}` : ev.message
      break
    case 'done':
      break
  }
  scrollToBottom()
}

onBeforeUnmount(() => {
  if (abortController) abortController.abort()
})
</script>

<style scoped lang="scss">
.agent-page {
  display: flex;
  gap: 12px;
  height: calc(100vh - 64px - 40px);
}

// ===== 左侧历史会话侧边栏 =====
.session-side {
  width: 240px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  background: #fff;
  border-radius: 8px;
  overflow: hidden;
  box-shadow: 0 1px 4px rgba(0, 21, 41, 0.06);

  .side-head {
    padding: 12px;
    border-bottom: 1px solid #ebeef5;

    .new-chat-btn {
      width: 100%;
    }

    .search-input {
      margin-top: 10px;
    }
  }

  .session-list {
    flex: 1;
    overflow-y: auto;
    padding: 8px;
  }

  .group-label {
    padding: 8px 8px 4px;
    font-size: 12px;
    color: #909399;
  }

  .session-item {
    display: flex;
    align-items: center;
    gap: 6px;
    padding: 8px 10px;
    border-radius: 6px;
    cursor: pointer;
    font-size: 13px;
    color: #606266;
    transition: background 0.2s;

    &:hover {
      background: #f2f3f5;
    }

    &.active {
      background: #ecf5ff;
      color: #409eff;
    }

    .session-title {
      flex: 1;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .session-ops {
      display: none;
      flex-shrink: 0;
      align-items: center;
      gap: 6px;
    }

    .session-op {
      color: #909399;

      &:hover {
        color: #409eff;
      }
    }

    .session-delete:hover {
      color: #f56c6c;
    }

    &:hover .session-ops {
      display: inline-flex;
    }
  }

  .session-empty {
    padding: 28px 0;
    text-align: center;
    font-size: 12px;
    color: #c0c4cc;
  }
}

.agent-chat {
  flex: 1;
  display: flex;
  flex-direction: column;
  height: 100%;
  background: #fff;
  border-radius: 8px;
  overflow: hidden;
  box-shadow: 0 1px 4px rgba(0, 21, 41, 0.06);
}

.chat-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 20px;
  border-bottom: 1px solid #ebeef5;

  .chat-title {
    display: flex;
    align-items: center;
    gap: 8px;
    font-size: 16px;
    font-weight: 600;
    color: #303133;

    .session-tag {
      margin-left: 4px;
      font-weight: 400;
    }
  }
}

.chat-body {
  flex: 1;
  overflow-y: auto;
  padding: 20px;
  background: #f7f8fa;
}

.chat-empty {
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;

  .empty-title {
    margin: 12px 0 0;
    font-size: 16px;
    color: #303133;
    font-weight: 500;
  }

  .empty-desc {
    margin: 0 0 16px;
    font-size: 13px;
    color: #909399;
  }

  .quick-list {
    display: flex;
    flex-direction: column;
    gap: 10px;
    width: 420px;
    max-width: 90%;
  }

  .quick-item {
    padding: 10px 14px;
    background: #fff;
    border: 1px solid #e4e7ed;
    border-radius: 8px;
    font-size: 13px;
    color: #606266;
    cursor: pointer;
    transition: all 0.2s;

    &:hover {
      border-color: #409eff;
      color: #409eff;
      background: #f0f7ff;
    }
  }
}

.msg-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin-bottom: 18px;

  &.user {
    justify-content: flex-end;
  }

  .avatar {
    flex-shrink: 0;
  }

  .user-avatar {
    background: #409eff;
    color: #fff;
    font-size: 14px;
  }

  .bot-avatar {
    background: #ecf5ff;
    color: #409eff;
  }
}

.bot-col {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-width: 76%;
}

.bubble {
  padding: 10px 14px;
  border-radius: 10px;
  font-size: 14px;
  line-height: 1.7;
  word-break: break-word;
  white-space: pre-wrap;
}

.user-bubble {
  background: #409eff;
  color: #fff;
  border-top-right-radius: 2px;
  max-width: 70%;
}

// 用户消息列：气泡 + 悬停操作（复制 / 编辑）
.user-col {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 4px;
  max-width: 70%;
}

.user-actions {
  display: none;
  align-items: center;
  gap: 10px;

  .user-op {
    font-size: 14px;
    color: #909399;
    cursor: pointer;

    &:hover {
      color: #409eff;
    }
  }
}

.msg-row.user:hover .user-actions {
  display: inline-flex;
}

// 用户消息编辑态容器
.edit-box {
  width: 70%;
  background: #fff;
  border: 1px solid #409eff;
  border-radius: 10px;
  padding: 8px 10px;
  box-shadow: 0 0 0 2px rgba(64, 158, 255, 0.1);

  .edit-actions {
    display: flex;
    justify-content: flex-end;
    gap: 8px;
    margin-top: 8px;
  }
}

.bot-bubble {
  background: #fff;
  color: #303133;
  border: 1px solid #ebeef5;
  border-top-left-radius: 2px;
  // Markdown 渲染后由标签自身控制换行，取消纯文本的 pre-wrap
  white-space: normal;

  &.error {
    border-color: #fde2e2;
    background: #fef0f0;
    color: #f56c6c;
  }

  // ===== Markdown 渲染样式 =====
  .bot-text {
    :deep(p) {
      margin: 4px 0;
    }

    :deep(h1), :deep(h2), :deep(h3), :deep(h4) {
      margin: 10px 0 6px;
      font-weight: 600;
      color: #303133;
      line-height: 1.4;
    }

    :deep(h1) { font-size: 18px; }
    :deep(h2) { font-size: 16px; }
    :deep(h3) { font-size: 15px; }
    :deep(h4) { font-size: 14px; }

    :deep(ul), :deep(ol) {
      margin: 4px 0;
      padding-left: 20px;
    }

    :deep(li) {
      margin: 2px 0;
    }

    :deep(strong) {
      font-weight: 600;
      color: #303133;
    }

    :deep(blockquote) {
      margin: 6px 0;
      padding: 4px 12px;
      border-left: 3px solid #dcdfe6;
      color: #909399;
      background: #f7f8fa;
      border-radius: 0 4px 4px 0;
    }

    :deep(code) {
      padding: 1px 5px;
      background: #f5f7fa;
      border: 1px solid #e4e7ed;
      border-radius: 4px;
      font-size: 12px;
      font-family: 'SFMono-Regular', Consolas, Menlo, monospace;
      color: #c7254e;
    }

    :deep(pre) {
      margin: 8px 0;
      padding: 10px 12px;
      background: #f5f7fa;
      border: 1px solid #e4e7ed;
      border-radius: 6px;
      overflow-x: auto;

      code {
        padding: 0;
        background: none;
        border: none;
        color: #303133;
      }
    }

    :deep(table) {
      display: block;
      margin: 8px 0;
      border-collapse: collapse;
      overflow-x: auto;
      font-size: 13px;
    }

    :deep(th), :deep(td) {
      padding: 6px 12px;
      border: 1px solid #dcdfe6;
      text-align: left;
    }

    :deep(th) {
      background: #f5f7fa;
      font-weight: 600;
      white-space: nowrap;
    }

    :deep(tr:nth-child(even) td) {
      background: #fafbfc;
    }

    :deep(hr) {
      margin: 10px 0;
      border: none;
      border-top: 1px solid #ebeef5;
    }

    :deep(a) {
      color: #409eff;
      text-decoration: none;

      &:hover {
        text-decoration: underline;
      }
    }

    // 首尾元素不留多余外边距
    :deep(> *:first-child) {
      margin-top: 0;
    }

    :deep(> *:last-child) {
      margin-bottom: 0;
    }
  }
}

.tool-steps {
  display: flex;
  flex-direction: column;
  gap: 4px;

  .tool-step {
    display: flex;
    align-items: center;
    gap: 6px;
    font-size: 12px;
    color: #909399;
    background: #fff;
    border: 1px solid #ebeef5;
    border-radius: 6px;
    padding: 4px 10px;
    width: fit-content;

    .tool-name {
      color: #606266;
    }

    .tool-state {
      color: #c0c4cc;
    }
  }
}

.bot-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-top: 2px;

  .el-button {
    color: #909399;

    &:hover {
      color: #409eff;
    }
  }
}

.typing {
  display: inline-flex;
  gap: 3px;
  margin-left: 6px;
  vertical-align: middle;

  i {
    width: 5px;
    height: 5px;
    border-radius: 50%;
    background: #c0c4cc;
    animation: blink 1.2s infinite ease-in-out;

    &:nth-child(2) { animation-delay: 0.2s; }
    &:nth-child(3) { animation-delay: 0.4s; }
  }
}

@keyframes blink {
  0%, 80%, 100% { opacity: 0.3; }
  40% { opacity: 1; }
}

.chat-footer {
  border-top: 1px solid #ebeef5;
  padding: 12px 20px 16px;

  // DeepSeek 形态：圆角容器内嵌输入区，右下角圆形发送/停止按钮
  .composer {
    border: 1px solid #dcdfe6;
    border-radius: 12px;
    background: #fff;
    padding: 10px 12px 8px;
    transition: border-color 0.2s, box-shadow 0.2s;

    &.focused {
      border-color: #409eff;
      box-shadow: 0 0 0 2px rgba(64, 158, 255, 0.1);
    }

    // 去除内嵌 textarea 自带边框，由外层容器统一描边
    .composer-input :deep(.el-textarea__inner) {
      border: none;
      box-shadow: none;
      background: transparent;
      padding: 0;
      resize: none;
    }

    .composer-bar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-top: 6px;

      .tip {
        font-size: 12px;
        color: #c0c4cc;
      }
    }
  }

  // 圆形发送/停止按钮
  .round-btn {
    width: 34px;
    height: 34px;
    flex-shrink: 0;
    border: none;
    border-radius: 50%;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    cursor: pointer;
    background: #409eff;
    color: #fff;
    transition: transform 0.1s, background 0.2s;

    &:active {
      transform: scale(0.94);
    }

    .el-icon {
      font-size: 16px;
    }

    // 停止态：蓝色圆内白色方块
    .stop-square {
      width: 12px;
      height: 12px;
      border-radius: 2px;
      background: #fff;
    }

    &.send:disabled {
      background: #c0c4cc;
      cursor: not-allowed;
    }
  }
}
</style>
