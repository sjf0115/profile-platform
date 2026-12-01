# 用户画像平台 AI 助手（Agent）能力技术文档

> 本文严格以 `profile-web` 模块 `com.data.profile.web.agent` 包下的**最新源码**为准，逐层拆解 AI 助手（内部代号 `profile-copilot`）的需求背景、架构设计与核心实现，并在文末集中复盘落地过程中的踩坑与取舍。
>
> 涉及源码：后端 41 个 Java 文件（`agent/` 包）+ 2 份 classpath 资源（slot schema、评测集）+ 4 张 MySQL 表；前端 `profile-ui/src/views/agent/index.vue` 与 `profile-ui/src/api/agent.ts`。

---

## 一、需求分析：画像平台为什么需要一个 Agent

### 1.1 业务背景与痛点

用户画像平台的核心业务对象是**实体（Entity）→ 标签（Label）→ 人群（Group）→ 投递（Export）→ 分析（Analysis）**这条链路。传统 Web 表单交互存在几个固有痛点：

1. **操作路径长**：圈选一个人群，用户要先选实体标识，再从几十上百个标签里挑，逐个配置操作符与取值，还要理解"文本型标签不能用 `gt`、数值型不能用 `contains`"这类隐性约束。
2. **元数据认知门槛高**：`entity_identifier_id`、`label_id`、`dataset_field_name` 这些 ID 类参数对用户是黑盒，必须先在多个列表页之间跳转查询。
3. **重复性组合操作**：一句话能说清的诉求（"圈出最近 30 天消费大于 1000 的女性用户"），在表单里要拆成五六步点击。

AI 助手的目标，就是让用户**用一句自然语言**驱动上述链路，同时**不牺牲平台原有的权限、归属、数据一致性保障**。

### 1.2 目标与非目标

**目标（已落地）：**

- 自然语言驱动的**元数据问答**（有哪些实体/标签/人群、标签含义、支持的操作符）。
- 自然语言驱动的**人群圈选（GROUP_CREATE）**，且写操作必须经过"计划预览 → 用户审批 → 确定性执行"。
- **流式（SSE）**的对话体验，实时展示助手思考文本与工具调用轨迹。
- 会话**持久化**（MySQL），支持列表、历史回放、重命名、删除、重新生成。
- 全链路**结构化审计**（意图/置信度/槽位/计划/审批/工具/时延）与**在线指标 + 离线评测**。

**非目标（当前版本明确不做）：**

- 不做任意深度的嵌套圈选条件（受平台固定 5 层规则模型限制，当前仅支持"顶层 AND + 单层分组"两层）。
- `segments`（叠加已有人群二次圈选）当前版本**仅在计划里展示，执行时不合并**。
- `COMPOSITE`（多步复合写任务）暂无独立规划器分解，仍走**通用 ReAct + 工具确认**；其余 5 个写意图（GROUP_CREATE / LABEL_CREATE / GROUP_EXECUTE / GROUP_ANALYZE / GROUP_EXPORT）已全部接入槽位流水线与计划审批（见 §6 Roadmap）。

### 1.3 三条贯穿全局的设计原则

理解整套代码，先记住这三条原则——几乎每个模块的取舍都能回溯到它们：

**原则一：准确率本质是"输出空间设计"问题，而非"提示词工程"问题。**

让模型自由吐出一段圈选规则 JSON，再事后用 fuzzy matching 纠偏，是低准确率的根源。正确做法是**事前约束**：按用户权限 + 关键词相关性，把合法的实体名/标签名/人群名/操作符**动态灌入 JSON Schema 的 `enum`**，让模型"只能从合法值里选"。这把"开放式生成"降维成"受控选择"。落地在 [SlotExtractor](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/SlotExtractor.java) + [SemanticCatalog](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/SemanticCatalog.java)。

**原则二：LLM 只负责"理解"，确定性代码负责"解析、校验、落库"。**

模型抽取出来的是"自然值"（标签名、算子别名、口语取值如"1千"），绝不能直接落库。必须经过一层**纯 Java 的确定性解析**：名称→真实 ID、算子归一、按标签数据类型校验取值。这层代码**绝不调用 LLM、绝不抛异常中断对话**，任何不确定都转化为"结构化澄清"。落地在 [SlotResolver](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/SlotResolver.java)。

**原则三：写操作走 Plan-then-Approve-then-Execute，LLM 全程退出写关键路径。**

模型不直接创建人群。它（经由确定性代码）只生成一份**人类可读的执行计划**，落库为 `pending` 态；用户在卡片上**一次审批**后，由**不含任何 LLM 调用**的 [DeterministicExecutor](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/exec/DeterministicExecutor.java) 依据持久化的解析槽位落库。幂等键 + 状态机 CAS 保证"审批一次、执行一次"。

---

## 二、架构设计：Router（监督者）+ 专家 Agent

### 2.1 意图分类：8 类意图是整个系统的"路由表"

一切从 [IntentType](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/intent/IntentType.java) 这个枚举开始。它定义了 8 类意图（6 个原子意图 + 2 个控制意图），每个意图携带三个属性：中文描述 `desc`、是否写域 `writeDomain`、是否控制类 `control`：

| 意图 | 中文描述 | writeDomain | control | 当前路由目标 |
|------|---------|:-----------:|:-------:|-------------|
| `LABEL_CREATE` | 创建标签 | ✅ | ❌ | 通用 ReAct（全工具） |
| `GROUP_CREATE` | 圈选人群 | ✅ | ❌ | **槽位流水线 + 计划审批** |
| `GROUP_EXECUTE` | 执行人群圈选 | ✅ | ❌ | 通用 ReAct（全工具） |
| `GROUP_ANALYZE` | 人群分析 | ✅ | ❌ | 通用 ReAct（全工具） |
| `GROUP_EXPORT` | 人群投递 | ✅ | ❌ | 通用 ReAct（全工具） |
| `META_QUERY` | 元数据查询 | ❌ | ❌ | **只读 ReAct**（仅语义工具） |
| `COMPOSITE` | 多意图组合 | ❌ | ✅ | 通用 ReAct（全工具） |
| `FALLBACK` | 闲聊或超纲 | ❌ | ✅ | 只读 ReAct（仅语义工具） |

`writeDomain` 属性有一个关键用途：[Guardrails](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/guard/Guardrails.java) 的写配额限流**只对写域意图生效**，只读/控制类意图不限流。

`fromCode(String)` 是宽松解析：忽略大小写与首尾空白，**无法识别时回退 `FALLBACK` 而非抛异常或返回 null**——这是"路由链路绝不因模型吐错枚举名而中断"原则的第一道防线。

#### 2.1.1 每个意图怎么做：三条实现路径

8 类意图并非各写一套逻辑，而是按「读写属性 + 结构化程度」收敛到**三条实现路径**。理解这三条路径，就理解了"每个意图是如何做的"：

| 路径 | 覆盖意图 | 落地方式 | 使用 Agent / 工具集 | 是否槽位 Schema |
|------|---------|---------|--------------------|:--------------:|
| **A. 只读 ReAct** | `META_QUERY`、`FALLBACK` | 单专家 ReAct 自由问答 | `metaQaAgent` + `metaQaToolkit`（仅语义只读工具） | ❌ |
| **B. 全工具 ReAct** | `COMPOSITE` | 单专家 ReAct，模型自主「先查语义层→再构造参数→写操作前复述确认」 | `profileReActAgent` + `agentToolkit`（语义/标签/人群/分析/投递 5 类全工具） | ❌ |
| **C. 槽位流水线 + 计划审批** | `GROUP_CREATE`、`GROUP_EXECUTE`、`GROUP_ANALYZE`、`GROUP_EXPORT`、`LABEL_CREATE`（**全部 5 个写意图**） | 确定性四段流水线：SlotExtract（LLM 结构化抽取）→ SlotResolve（Java 名称→ID/算子归一/类型校验）→ 缺槽歧义批量澄清 → 生成 ExecutionPlan 下发 `plan_preview`，用户一次审批后由 `DeterministicExecutor` 落库（**LLM 退出写路径**） | 不走 ReAct；抽取阶段借用 base 模型做结构化输出 | ✅ 每意图一份 `{intent小写}.slots.json`（共 5 份） |

路由分发口径见 [routeAndStream](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/core/ProfileAgentService.java#L302-L318)：`switch` 显式处理 `META_QUERY`/`FALLBACK`（→路径 A）与**五个写意图**（→路径 C，统一进入 `writeIntentSlotFlow`），**其余（`COMPOSITE`）落 `default`→路径 B**。

逐意图详解：

| 意图 | 触发语料示例 | 路径 | 关键实现要点 |
|------|------------|:---:|-------------|
| `LABEL_CREATE` | 「基于消费金额建一个高价值用户标签」 | **C** | 槽位流水线：label_name/entity/dataset/dataset_field_name 四要素，字段按数据集字段清单确定性校验，详见 §2.1.2 |
| `GROUP_CREATE` | 「圈出最近30天消费≥1000的深圳用户」 | **C** | 首个跑通的确定性槽位流水线（含 dry-run 预估），详见 §2.1.2 与 §3.5–3.8 |
| `GROUP_EXECUTE` | 「执行/重跑这个人群，看下任务状态」 | **C** | 槽位流水线：仅 group 单槽；审批后 `executeByRelatedId(groupId, MANUAL)`；受 Guardrails 写配额限流 |
| `GROUP_ANALYZE` | 「分析这个人群的标签分布并保存」 | **C** | 槽位流水线：group + labels（可分析标签）+ compare_groups（可选）；审批后 `saveAnalysis`；只看分布不落库的只读诉求由意图分类分流到 A/B |
| `GROUP_EXPORT` | 「把人群投递到 Kafka/MinIO」 | **C** | 槽位流水线：group/datasource/table_name/target_column + execute_now；审批后 `create`（execute_now=true 续调触发）；投递为敏感写，计划带警告 |
| `META_QUERY` | 「有哪些实体/标签？contains 算子什么意思？」 | A | 只读 ReAct，仅语义工具，绝无写能力 |
| `COMPOSITE` | 「先建标签再圈人群再投递」 | B | **当前现状**：暂无独立规划器分解，直接落 `default` 由全工具 ReAct 串行处理（枚举注释所述"监督者规划分解"为后续演进目标，见 §6） |
| `FALLBACK` | 闲聊 / 超纲请求 | A | 与 `META_QUERY` 同走只读 ReAct，礼貌兜底 |

> ✅ **槽位设计已覆盖全部写意图**：`agent/slot-schema/` 目录下现有 **5 份 Schema 文件**（group_create / group_execute / group_analyze / group_export / label_create），5 个写意图全部走确定性槽位流水线 + 计划审批；路径 B 仅剩 `COMPOSITE`（需监督者规划分解，见 §6）。Phase 1 先把"结构化程度最高、最易臆造 ID、错误代价最大"的圈选场景做成样板，Phase 2 已验证并推广到其余 4 个写意图。

#### 2.1.2 写意图槽位设计详解（GROUP_CREATE 为主，其余四意图同模式）

路径 C 的"单一事实源"是 [group_create.slots.json](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/resources/agent/slot-schema/group_create.slots.json)（draft-07），它**同时充当 LLM structured-output 约束与服务端入参校验**。核心认知写在 Schema 的 description 里：**准确率是"输出空间设计"问题——圈选规则本质是一棵 WHERE 式过滤 AST**。

**（1）槽位清单**（顶层 `properties`）：

| 槽位 | 类型 | 是否核心 | enum 运行时来源 | 说明 |
|------|------|:-------:|----------------|------|
| `entity` | enum | ✅ | 权限内实体标识，上限 20 | 圈选主体（user/device/member…），决定标签命名空间 |
| `condition_filter` | `condition_node[]` | ✅ | — | 过滤树，顶层数组元素间隐式 **AND** |
| `segments` | enum[] | ❌ | 权限内已有人群，上限 20 | 二次圈选，与 condition_filter 按 AND 合并 |
| `group_name` | string\|null | ❌ | — | 缺省时系统按条件自动生成 |
| `group_desc` | string\|null | ❌ | — | 圈选原因，用于 PlanPreview 展示 |
| `clarification_needed` | string | ❌（逃逸） | — | 信息不足时填写；**一旦填写，翻译为规则前必须剥离，且不得同时给臆测的 condition_filter** |

**（2）条件树三定义**（`definitions`，递归 AST）：`condition_leaf`（单标签条件：`label`+`operator` 必填，非判空算子须给 `values`）、`condition_group`（`and`/`or` 分组）、`condition_node`（`anyOf` 叶子或分组二选一）。

**（3）三处精妙设计**（准确率的关键）：

1. **enum 是运行时占位**：Schema 文件里 enum 写的是 `["<可圈选实体，按权限注入>"]` 之类占位串，由 [injectEnums](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/SlotExtractor.java#L97-L137) 在运行时替换为真实候选，灌入 4 个位置——`entity`（权限内实体，≤20）、`segments`（已有人群，≤20）、`condition_leaf.label`（把整句用户消息当关键词做相关性召回 Top-30）、`condition_leaf.operator`（**全 12 算子全集**，因抽取期还不知道每个标签的数据类型，留待 SlotResolver 按类型二次校验）。**事前约束让模型只能选合法值**，从源头杜绝臆造 ID。
2. **`clarification_needed` 逃逸 + `anyOf` 双路径**：核心槽 `entity`/`condition_filter` **绝不放进顶层 `required`**，而是用顶层 `anyOf` 定义两条合法路径——「正常路径（`required:[entity, condition_filter]`）」或「澄清路径（`required:[clarification_needed]`）」。**为什么？** 若把核心槽设为 required，模型在信息不足时会被迫臆造一个值来满足 Schema；留出逃逸口，模型就能诚实说"我信息不够"。
3. **两层嵌套限制**：Schema 支持递归，但 SlotResolver 在解析期判「同组不能同时含 and 与 or」「不支持超过两层嵌套」为 INVALID。因为平台规则模型是**固定 5 层**，`buildNestedRule` 只能无损映射"顶层 AND + 单层分组"，第三层会破坏映射——所以提前拦截并引导用户简化，而非等落库才失败。

抽取（SlotExtract）与解析（SlotResolve）的逐段实现、SemanticCatalog 名称→ID 三级降级匹配、算子别名归一、批量澄清聚合等，详见 **§3.5–§3.8**。

**（4）其余四个写意图的槽位设计**（Phase 2 推广，均沿用「enum 运行时占位 + `clarification_needed` 逃逸 + `anyOf` 双路径 + 核心槽不进顶层 required」同一套模式）：

| 意图 | 核心槽（加粗为 enum 注入） | 可选槽 | 审批后确定性执行动作 |
|------|--------------------------|--------|---------------------|
| `GROUP_EXECUTE` | **group**（人群单选） | — | `taskExecutionService.executeByRelatedId(groupId, MANUAL)` |
| `GROUP_ANALYZE` | **group**、**labels**（可分析标签数组，在人群所属实体命名空间内解析） | **compare_groups**、analysis_name/desc（缺省自动生成并回写） | `groupAnalysisService.saveAnalysis(...)` |
| `GROUP_EXPORT` | **group**、**datasource**、table_name、target_column（自由文本必填） | export_name（缺省自动生成并回写）、export_desc、execute_now（默认 false） | `exportService.create(...)`；execute_now=true 续调 `executeByRelatedId(exportId, MANUAL)`，触发失败则计划整体标 failed 并附「任务已创建但触发失败」 |
| `LABEL_CREATE` | label_name、**entity**、**dataset**（跨实体候选 ≤20）、dataset_field_name（自由文本，resolve 期按数据集字段清单校验，不匹配→澄清附「字段+类型」候选） | label_data_type、label_desc | 组装 LabelRequest → `labelService.create(label, datasetId, fieldName)`（固定属性对齐 `LabelTools.createLabel`） |

两处关键取舍：① 自由文本槽（表名/列名/字段名）没有候选源，靠 resolver 按真实数据做确定性校验（如 LABEL_CREATE 的字段名按 `getAvailableTables` 返回的 fields 大小写不敏感匹配）；② LABEL_CREATE 的 `label_data_type` 以绑定字段真实类型启发式推断为准（含 int/decimal/double/float/numeric→数值型，date/time→时间型，其余→文本型），模型给值仅在无法推断时兜底；重名在 resolve 期按在线标签池 best-effort 拦截，权威校验由 `LabelService.create` 执行期兜底。

### 2.2 分层架构总览

整个 Agent 子系统按职责分为 7 层，自顶向下：

```
┌─────────────────────────────────────────────────────────────┐
│  接入层  AgentChatController (SSE)  /  AgentPlanController    │
│          AgentSessionController     /  AgentOpsController     │
├─────────────────────────────────────────────────────────────┤
│  编排层  ProfileAgentService（对话中枢：轮次编排 + 路由分发）  │
├─────────────────────────────────────────────────────────────┤
│  路由层  IntentRouter（监督者，结构化输出分类 8 类意图）        │
├─────────────────────────────────────────────────────────────┤
│  槽位流水线  SlotExtractor → SlotResolver → (Clarify|Plan)     │
│              SemanticCatalog（enum 注入源 + 名称→ID 解析源）    │
├─────────────────────────────────────────────────────────────┤
│  工作流层  GroupWorkflowAgent（生成 ExecutionPlan + dry-run）  │
├─────────────────────────────────────────────────────────────┤
│  审批执行  AgentPlanService（状态机 CAS + 幂等）               │
│            Guardrails（写配额）→ DeterministicExecutor（落库）  │
├─────────────────────────────────────────────────────────────┤
│  共享层  AgentSessionService（记忆）/ Tools（工具）/           │
│          AgentUserContextSupport（上下文透传）/                │
│          Observability（指标 + 评测）/ AgentTrace（审计）       │
└─────────────────────────────────────────────────────────────┘
```

### 2.3 两个 ReActAgent Bean 与工具集装配

[AgentScopeConfig](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/config/AgentScopeConfig.java) 基于 **AgentScope 2.0.5** 装配了模型、工具集与 Agent。它定义了 2 段系统提示词常量与 2 个 `ReActAgent` Bean：

**（1）模型 Bean：base / thinking 双 Bean 隔离** —— 使用通义千问（Qwen），API Key 优先取配置 `agent.api-key`，回退环境变量 `DASHSCOPE_API_KEY`。注意这里有**两个模型 Bean**：`dashScopeChatModel`（base，不开思考，供意图路由/槽位抽取等结构化输出调用与标题生成使用）与 `dashScopeThinkingModel`（按 `agent.enable-thinking` 显式传 `enableThinking`，仅供 `profileReActAgent` / `metaQaAgent` 两个对话 Agent 注入）。**为什么要拆两个 Bean？** DashScope 的思考开关只能在模型级设置（`GenerateOptions` 只有 `thinkingBudget`、没有按调用开关），而模型 Bean 又被 Router/SlotExtractor 共享——全局开思考会拖慢分类并可能干扰结构化输出，所以用独立 thinking Bean 把影响面收敛到对话链路。base Bean 有一段**SSE 长连接加固**至关重要（thinking Bean 通过共用的 `buildChatModel` 继承同样的加固）：

```java
.httpTransport(JdkHttpTransport.builder()
        .config(HttpTransportConfig.builder()
                .connectTimeout(Duration.ofSeconds(30))
                .readTimeout(Duration.ofMinutes(10))
                .responseTimeout(Duration.ofMinutes(10))
                .streamIdleTimeout(Duration.ofMinutes(10))
                .httpVersion(HttpVersion.HTTP_1_1)   // ← 强制 HTTP/1.1
                .build())
        .build());
```

**为什么强制 HTTP/1.1？** JDK HttpClient 在 HTTP/2 下跑长流时，容易因连接被 shutdown（GOAWAY / 空闲断连）导致流中断报 `Operation timed out`（堆栈里能看到 `Http2Connection.shutdown`）。同时把读/流空闲超时从默认 5 分钟放宽到 10 分钟，容忍"思考型模型"的长静默期。偶发断流仍由 AgentScope 内置重试兜底（默认最多 3 次、退避 2s→30s）。这个坑的完整复盘见 §5.1。

**（2）两个 Agent Bean：**

| Bean | 名称 | 提示词 | 工具集 | 编排层是否引用 |
|------|------|--------|--------|:-------------:|
| `profileReActAgent` | profile-copilot | `SYSTEM_PROMPT`（全能力） | `agentToolkit`（5 类全工具） | ✅ 是 |
| `metaQaAgent` | profile-meta-qa | `META_QA_PROMPT`（只读） | `metaQaToolkit`（仅 `semanticTools`） | ✅ 是 |

> ✅ **死 Bean 已清理（Phase 2）**：早期版本还定义过第三个 Bean `groupReActAgent`（profile-group-copilot，`GROUP_CREATE_PROMPT` + `groupToolkit`）——那是 Phase 1 设想的「窄提示词 + 窄工具集专家 ReAct」方案，被更可靠的「确定性槽位流水线 + 计划审批」取代后成为无注入点的死 Bean，已于 Phase 2 连同 `groupToolkit()`、`GROUP_CREATE_PROMPT` 一并删除（YAGNI + Git 可找回 + 避免多 Toolkit Bean 按类型注入歧义；兜底语义由 `profileReActAgent` 统一承担）。

工具通过 `Toolkit.registerTool(Object)` 反射注册其 `@Tool` 方法。`agentToolkit` 注册了全部 5 类工具，日志会打印实际注册的工具名与数量。

### 2.4 工具体系：语义层（只读）+ 业务能力层（写）

工具分两大类，这是"先查语义层再构造参数"原则的载体：

**语义层工具（只读，`readOnly=true, concurrencySafe=true`）** —— [SemanticTools](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/tool/SemanticTools.java)：

| 工具名 | 作用 |
|--------|------|
| `list_entities` | 查实体与实体标识，拿 `entity_identifier_id` |
| `list_available_datasets` | 查某实体标识下可用数据集与字段 |
| `list_online_labels` | 查在线标签，拿真实 `label_id` 与数据类型 |
| `get_label_operators` | 查操作符及其适用数据类型 |
| `list_datasources` | 查数据源，拿 `datasource_id` |
| `list_groups` | 查已有人群，拿 `group_id` |

**业务能力工具（写，`readOnly=false, concurrencySafe=false`）**：

| 工具类 | 工具名 | 作用 |
|--------|--------|------|
| [LabelTools](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/tool/LabelTools.java) | `create_label` | 创建数据集导入型标签 |
| [GroupTools](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/tool/GroupTools.java) | `estimate_group` / `create_group` / `execute_group` | 预估 / 创建 / 执行人群 |
| [GroupAnalysisTools](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/tool/GroupAnalysisTools.java) | `list_analyzable_labels` / `analyze_label_distribution` / `save_group_analysis` | 人群分析 |
| [ExportTools](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/tool/ExportTools.java) | `create_export` / `execute_export` | 人群投递 |

`SYSTEM_PROMPT` 里用硬性规则约束模型："严禁凭空捏造 ID、字段名、操作符。构造任何标签或人群参数前，必须先调用语义层工具查询真实值"，并要求写操作（尤其投递与执行）"执行前必须向用户清晰复述将要创建/执行的内容并取得确认"。

### 2.5 数据模型：4 张表支撑记忆、审计与审批

建表语句见 [init.sql](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/resources/sql/init.sql#L718-L804)：

**（1）`profile_agent_session`（会话）**：`session_id`（唯一）、`user_id`（归属）、`title`、`last_active_at`。索引 `idx_user_active(user_id, last_active_at)` 支撑"按用户 + 活跃时间倒序"的列表查询。

**（2）`profile_agent_session_message`（会话消息）**：`role`（user/assistant）、`content`、`trace`（工具调用轨迹 JSON）、`status`（ok/stopped/error）、`turn_no`（会话内递增序号）。索引 `idx_session_turn(session_id, turn_no)`。

**（3）`profile_agent_trace`（结构化审计轨迹）**：这是观测与评测的数据底座。关键字段 `phase`（shadow/live/slot/plan/approve）、`intent`、`confidence`、`raw_slots`、`resolved_slots`、`plan`、`approval`、`tools`、`tokens`、`latency_ms`、`status`（ok/error）。索引 `idx_phase_id(phase, id)` 支撑按阶段聚合。

**（4）`profile_agent_task_state`（写操作任务状态）**：Plan-then-Approve-then-Execute 的核心载体。`plan_id`（唯一，审批往返定位）、`idempotency_key`、`resolved_slots`（确定性执行依据）、`plan`（预览 JSON）、`status`（pending/approved/executed/rejected/failed）、`result`。两个关键索引：`idx_idem(idempotency_key, user_id)` 支撑幂等去重，`UNIQUE(plan_id)` 支撑审批定位。

`phase` 字段的取值贯穿全链路，是理解审计数据的钥匙：
- `shadow`：Phase 0 影子分类（异步、不改行为）
- `live`：Phase 1 正式路由分类
- `slot`：GROUP_CREATE 槽位解析（`status=clarify` 表示触发澄清）
- `plan`：计划生成
- `approve`：审批（`approval` 字段记 approved/rejected/blocked）


---

## 三、核心功能实现（逐段拆解）

本章按"一次对话从进入到落库"的真实调用顺序，逐段拆解核心实现。每段先给关键源码，再解释**为什么这么写**。

### 3.1 接入层：SSE 流式对话入口

[AgentChatController.chat()](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/controller/AgentChatController.java#L97-L212) 是整个系统的入口，用 `SseEmitter` 桥接 AgentScope 的 `Flux<AgentEvent>`。它定义了 4 个安全常量：

```java
private static final long SSE_TIMEOUT = 5 * 60 * 1000L;  // SSE 超时 5 分钟
private static final long HEARTBEAT_SECONDS = 20L;        // 心跳 20 秒
private static final int MAX_MESSAGE_LENGTH = 8000;       // 单条消息上限
private static final int RATE_LIMIT_PER_MINUTE = 20;      // 每用户每分钟 20 次
```

方法体的执行顺序经过精心设计，每一步都有明确理由：

**第 1 步：在请求线程捕获 `UserContext`。** 这是**最关键的一步**。因为后续 Reactor 流跑在 `boundedElastic` 调度线程，`UserContextHolder` 的 ThreadLocal 会丢失。所以必须在 Tomcat 请求线程里先把用户上下文取出来：

```java
UserContext userContext;
try {
    userContext = UserContextHolder.getUserContext();
} catch (Exception e) {
    sendError(emitter, "未登录或登录已失效，请先登录");
    emitter.complete();
    return emitter;
}
```

**第 2 步：用户级限流。** 因为每次对话都要调用付费 LLM，用固定窗口限流（`tryAcquireRate`）防滥用。窗口逻辑：距上次窗口起点超过 60 秒则重置计数，否则计数达 20 就拒绝。

**第 3 步：开启轮次。** 普通对话调 `beginTurn`（落盘用户消息）；`regenerate=true` 时调 `beginRegenerateTurn`（复用最后一条用户消息、删除旧助手回复）。注意 `regenerate` 时**跳过消息非空与长度校验**，因为此时 `message` 可为空。

**第 4 步：下发首个 `session` 事件**，回传真实 `sessionId` 与 `userTurnNo`/`assistantTurnNo`，供前端续接会话与"编辑重发"定位。

**第 5 步：启动心跳。** 用 `ScheduledExecutorService` 每 20 秒发一个 SSE 注释帧（`:ping`）。**为什么需要心跳？** 长时间工具调用期间流可能静默，中间的 Nginx/网关代理会因空闲超时提前掐断连接。注释帧不是 `data:` 行，前端解析时自动忽略。

**第 6 步：订阅 Reactor 流。** 核心是 `subscribeOn(Schedulers.boundedElastic())`——把阻塞式的模型调用放到弹性线程池，绝不阻塞 Tomcat 请求线程：

```java
Flux<AgentEvent> flux = profileAgentService.continueTurn(turn, userContext);
Disposable disposable = flux
        .subscribeOn(Schedulers.boundedElastic())
        .subscribe(
                ev -> handleEvent(emitter, ev),
                err -> { ping.cancel(false); /* 发 error 事件 */ },
                () -> { ping.cancel(false); /* 发 done 事件 */ }
        );
```

这里用了一个 `AtomicBoolean completed` 做 CAS，保证 `done`/`error` 事件**只发一次**（防止 onComplete 与 onError 竞态重复下发）。`emitter.onCompletion/onTimeout/onError` 三个回调里都取消心跳并 `disposable.dispose()`，防止连接泄漏。

**错误 sanitization（信任边界）**：订阅 `err` 回调与 `beginTurn` 异常 catch 里，**绝不把 `err.getMessage()` 原样下发**——模型厂商的原始报错（HTTP 状态 dump、SSE event 流、`request_id`、帮助链接）属于内部信息。统一经 [AgentErrorMapper](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/support/AgentErrorMapper.java) 处理：沿 cause 链聚合关键词归类（限流/认证/参数/内容安全/超时/网络/服务端）→ 映射为可行动的友好文案并附 8 位反馈码；服务端 `log.error` 同值记录反馈码 + 分类 + 完整堆栈。业务友好文案（如「当前会话正在回复中」）则原样透传。前端另有 `sanitizeError` 兜底过滤技术特征（见 §4.3）。完整复盘见 §5.7。

**事件规范化 `handleEvent`**：把 AgentScope 的事件类型翻译成前端约定的单行 JSON：
- `ThinkingBlockDeltaEvent` → `{"type":"thinking","content":...}`（思考增量，仅 thinking 模型 Bean 开启时产生；Start/End 事件不下发，前端自行闭合计时相位）
- `TextBlockDeltaEvent` → `{"type":"delta","content":...}`
- `ToolCallStartEvent` → `{"type":"tool","name":...}`
- `ToolResultEndEvent` → `{"type":"tool_result","name":...,"state":...}`
- `RequireUserConfirmEvent` → `{"type":"confirm","tools":[...]}`
- `CustomEvent(clarify)` → `{"type":"clarify","text":...,"clarifications":[...]}`
- `CustomEvent(plan_preview)` → `{"type":"plan_preview","text":...,"plan":{...}}`
- `AgentEndEvent` → **不下发**（结束以 Flux `onComplete` 为准，避免重复 `done`）

所有事件用 `MapBuilder`（内部 `LinkedHashMap`）构造，**保证 JSON 字段顺序稳定**（`type` 永远在第一位），便于前端与人工调试。

### 3.2 编排中枢：ProfileAgentService 的轮次编排

[ProfileAgentService](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/core/ProfileAgentService.java) 是对话中枢。它把"一轮对话"拆成 `beginTurn`（请求线程，做变更）与 `continueTurn`（订阅时，发流）两段。

**`beginTurn`：会话归属解析 + 并发锁 + 落盘用户消息。**

```java
public AgentChatTurn beginTurn(String sessionId, String message, UserContext userContext) {
    String userId = userContext.getUser().getUserId();
    String sid = agentSessionService.resolveOrCreate(sessionId, userId, message);
    acquireSessionLock(sid);          // ← 会话级并发锁
    try {
        int userTurnNo = agentSessionService.nextTurnNo(sid);
        agentSessionService.saveUserTurn(sid, message, userTurnNo);
        if (!agentProperties.isRouterLiveEnabled()) {
            intentRouter.classifyShadowAsync(sid, userTurnNo, userId, message);  // Phase 0 影子
        }
        return new AgentChatTurn(sid, userTurnNo, userTurnNo + 1);
    } catch (RuntimeException e) {
        releaseSession(sid);          // ← 异常时释放锁，防死锁
        throw e;
    }
}
```

**会话级并发锁 `activeSessions`** 是一个 `ConcurrentHashMap.newKeySet()`。`acquireSessionLock` 用 `add` 的返回值判断：若集合已含该 sessionId（`add` 返回 false），说明同一会话正在回复中，直接抛异常"当前会话正在回复中"。**为什么要锁到会话粒度？** 防止同一会话并发两轮导致上下文互相污染与 `turn_no` 竞态。注意影子分类只在 `!routerLiveEnabled` 时触发——避免与 Phase 1 的 live 分类重复调用模型（同一轮烧两次钱）。

**`continueTurn`：加载上下文 → token 裁剪 → 路由分发 → 落盘。**

```java
public Flux<AgentEvent> continueTurn(AgentChatTurn turn, UserContext userContext) {
    List<Msg> loaded = agentSessionService.loadContext(sessionId, agentProperties.getMaxHistoryMessages());
    List<Msg> snapshot = trimToTokenBudget(loaded, agentProperties.getMaxContextTokens());  // Phase 3 记忆加固
    String userMessage = lastUserText(snapshot);

    RuntimeContext runtimeContext = RuntimeContext.builder()
            .sessionId(sessionId).userId(userId)
            .put(UserContext.class, userContext)   // ← 把用户上下文塞进 RuntimeContext
            .build();

    return Flux.defer(() -> routeAndStream(...))   // ← defer 保证在订阅线程执行
            .doOnNext(event -> collect(event, replyAccumulator, trace))
            .doFinally(signal -> { releaseSession(sessionId); /* 落盘助手轮次 */ });
}
```

三个设计要点：

1. **`RuntimeContext.put(UserContext.class, userContext)`**：这是解决"工具方法运行在 Reactor 线程、ThreadLocal 丢失"的钥匙。AgentScope 框架会把 RuntimeContext 里的 `UserContext` 注入到每个 `@Tool` 方法的 `UserContext` 形参。工具内部再用 [AgentUserContextSupport.runAs](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/support/AgentUserContextSupport.java#L32-L42) 在 try/finally 里重建并清理 ThreadLocal。

2. **`Flux.defer`**：把 `routeAndStream`（含同步的意图分类 LLM 调用）延迟到**订阅时**执行。因为 Controller 用了 `subscribeOn(boundedElastic)`，`defer` 保证这段阻塞逻辑跑在弹性线程而非请求线程。

3. **`doFinally` 统一收尾**：无论正常完成（ON_COMPLETE）、用户中断（CANCEL）还是异常（ON_ERROR），都释放并发锁 + 落盘助手轮次。落盘时按 signal 类型定 `status`：CANCEL→`stopped`（内容兜底"（已停止）"）、ON_ERROR→`error`、正常→`ok`。**这保证了前后端状态一致**——即使用户点了"停止"，已生成的部分回复也会被持久化，刷新后能看到。首轮成功完成后还会异步生成语义标题（`generateTitleAsync`，用同模型、独立线程池、失败静默保留截断标题）。

### 3.3 记忆与上下文裁剪：CJK 感知的 token 预算

`continueTurn` 里的 `trimToTokenBudget` 是 Phase 3 的记忆加固。[AgentSessionService.loadContext](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/core/AgentSessionService.java#L122-L140) 先按 `maxHistoryMessages`（默认 40）取最近 N 条，`trimToTokenBudget` 再按 `maxContextTokens`（默认 12000）做二次裁剪：

```java
private List<Msg> trimToTokenBudget(List<Msg> snapshot, int maxTokens) {
    if (maxTokens <= 0 || snapshot == null || snapshot.size() <= 1) return snapshot;
    int n = snapshot.size();
    int used = 0, keepFrom = n - 1;
    for (int i = n - 1; i >= 0; i--) {          // ← 从最新往最旧遍历
        int t = approxTokens(snapshot.get(i));
        if (i == n - 1) { used += t; keepFrom = i; continue; }  // 最后一条无条件保留
        if (used + t > maxTokens) break;         // 超预算即停
        used += t; keepFrom = i;
    }
    if (keepFrom == 0) return snapshot;
    return new ArrayList<>(snapshot.subList(keepFrom, n));  // 返回连续后缀
}
```

**从最新往最旧遍历 + 始终保留最后一条**：最后一条是本轮用户消息，是"当前意图"，绝不能裁掉。裁剪返回的是**连续后缀子列表**（不修改入参），保证对话历史的连续性。

`approxTokens` 是 **CJK 感知**的近似估算：

```java
private int approxTokens(Msg msg) {
    String text = msg.getTextContent();
    int cjk = 0;
    for (int i = 0; i < text.length(); i++) if (isCjk(text.charAt(i))) cjk++;
    int other = text.length() - cjk;
    return (int) Math.ceil(cjk + other / 3.5) + 1;  // CJK≈1 token/字，其余≈3.5 字/token
}
```

**为什么不用简单的"字符数/2"？** 旧实现统一按"2 字符 ≈ 1 token"会**显著低估中文**（中文常接近 1 token/字），导致裁剪偏松、极端下超出模型上下文窗口。`isCjk` 通过 `Character.UnicodeBlock` 判断中日韩统一表意文字 + 全角标点/形式。这是纯粗粒度控制（非精确计费），宁可多裁也不超预算。完整复盘见 §5.4。

### 3.4 意图路由：监督者 IntentRouter

[IntentRouter](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/IntentRouter.java) 是"Router + 专家 Agent"主干的入口，用**便宜的结构化输出**把用户消息归类到 8 类意图之一。

**分类提示词由枚举动态生成**，避免与 `IntentType` 漂移：

```java
private static String buildIntentCatalogPrompt() {
    StringBuilder sb = new StringBuilder("【可选意图】\n");
    for (IntentType type : IntentType.values()) {
        sb.append("- ").append(type.name()).append(": ").append(type.getDesc()).append("\n");
    }
    return sb.toString();
}
```

`classify()` 的核心是**低温 + 极小 maxTokens** 的结构化输出调用：

```java
dashScopeChatModel.stream(msgs, Collections.<ToolSchema>emptyList(),
                GenerateOptions.builder().temperature(0.0).maxTokens(60).build())
```

`temperature(0.0)` 保证分类稳定可复现；`maxTokens(60)` 因为只需吐 `{"intent":"GROUP_CREATE","confidence":0.93}` 这么一小段——**这是"便宜"的体现**：分类不带任何工具（`emptyList()`），token 消耗极低。用户消息还被 `StringUtils.abbreviate(userMessage, 1000)` 截断，防止超长输入。

解析用 `parseClassification` → `extractJsonObject`（截取第一个 `{` 到最后一个 `}`，剥离 ```json 代码块与解释性噪声）→ `IntentType.fromCode`。分类后按 `routerConfidenceThreshold`（默认 0.6）判定 `lowConfidence`。**任何异常都降级为 `FALLBACK` + `confidence=0`**，保证调用方不中断。

路由器有三种调用模式，对应三个 Phase：

| 方法 | Phase | 线程 | 副作用 | 用途 |
|------|-------|------|--------|------|
| `classifyShadowAsync` | Phase 0 | 独立守护线程池（2 线程） | 写 trace(phase=shadow) + 日志 | 不改行为，人工抽检准确率 |
| `classifyLive` | Phase 1 | 对话主链路（boundedElastic） | 写 trace(phase=live) | 分类结果直接驱动分发 |
| `classify` | 通用 | 调用方线程 | 无 | 被离线评测复用（纯分类） |

**shadow 模式的价值**：Phase 0 上线时，`classifyShadowAsync` 在独立线程池异步分类，**完全不改变现有单 ReActAgent 的行为**，仅把结果写进 `profile_agent_trace`（phase=shadow）供人工抽检。这让团队能在"零风险"前提下积累意图准确率数据，再决定是否开启 Phase 1 正式分发。`classifyShadowAsync` 里任何异常都被吞掉（`status=error` 记 trace），绝不影响主流程。

**路由分发 `routeAndStream`**（在 ProfileAgentService）：

```java
switch (type) {
    case META_QUERY:
    case FALLBACK:
        return metaQaAgent.streamEvents(snapshot, runtimeContext);   // 只读专家
    case GROUP_CREATE:
    case GROUP_EXECUTE:
    case GROUP_ANALYZE:
    case GROUP_EXPORT:
    case LABEL_CREATE:
        return writeIntentSlotFlow(type, ...);                        // 槽位流水线（五写意图通用）
    default:
        return profileReActAgent.streamEvents(snapshot, runtimeContext);  // 全工具主 Agent（COMPOSITE 兜底）
}
```

三重安全回退：路由未开启（`!routerLiveEnabled`）、空消息、分类异常，都回退到主 ReAct，保证对话不中断；槽位流水线内部异常（抽取/解析/计划生成）同样回退主 ReAct。

### 3.5 槽位流水线（上）：SlotExtract + enum 运行时注入

这是整个系统**准确率的核心**。[SlotExtractor.extract](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/SlotExtractor.java)（统一入口，按意图参数化）的流程：

```java
SlotSchema schema = SlotSchema.load(intent);            // 按 {intent小写}.slots.json 加载 draft-07 schema
ObjectNode schemaWithEnums = injectEnums(intent, schema.getSchemaNode(), userMessage, ctx);  // 按意图灌候选
String prompt = buildPrompt(intent, schemaWithEnums, userMessage);   // 角色句按意图生成
String raw = callModel(prompt);                          // temp=0.0, maxTokens=1000
JsonNode slots = parseJsonObject(sessionId, raw);        // 含畸形 JSON 括号修复（见 §5.8）
```

**Slot Schema 是"单一事实源"**：[group_create.slots.json](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/resources/agent/slot-schema/group_create.slots.json) 同时作为"LLM structured-output 约束"与"服务端入参校验"。它的核心认知写在 description 里：**圈选规则本质是一棵 WHERE 式过滤 AST**（`condition_filter` 递归树）。Schema 用 `definitions` 定义了 `condition_leaf`（单标签条件）/ `condition_group`（and/or 分组）/ `condition_node`（二选一），顶层 `condition_filter` 是 `condition_node` 数组（元素间隐式 AND）。

Schema 里最精妙的设计有两处：

1. **enum 是运行时占位**：schema 文件里 enum 写的是 `["<可圈选实体，按权限注入>"]` 这样的占位字符串，由 `injectEnums` 在运行时替换为真实候选。
2. **`clarification_needed` 逃逸字段 + `anyOf` 双路径**：核心槽（entity/condition_filter）**绝不放进顶层 required**，而是用 `anyOf` 定义两条合法路径——"正常路径（给 entity + condition_filter）"或"澄清路径（只给 clarification_needed）"。**为什么？** 如果把核心槽设为 required，模型在信息不足时会被迫臆造一个值来满足 schema；留出 `clarification_needed` 逃逸口，模型就能诚实地说"我信息不够"。

**enum 注入 `injectEnums`** 按意图分支、按权限 + 相关性召回候选。GROUP_CREATE 灌入 4 个位置：

```java
setEnum(root, "/properties/entity", entityNames);                          // 实体（上限 20）
setEnum(root, "/properties/segments/items", groupNames);                   // 已有人群（上限 20）
setEnum(root, "/definitions/condition_leaf/properties/label", labelNames); // 标签（相关性 Top-30）
setEnum(root, "/definitions/condition_leaf/properties/operator", ALL_OPERATORS); // 算子全集（12）
```

标签候选用 `semanticCatalog.recallLabels(userMessage, 30, ctx)`——**把整句用户消息当关键词**做相关性召回（完全相等 > 前缀 > 包含），取 Top-30。算子这里注入**全集**（抽取期还不知道每个标签的数据类型），由后续 SlotResolver 按类型二次校验。

其余四意图的注入分支（复用同一套 `setEnum` JSON Pointer 机制与上限常量）：`GROUP_EXECUTE` 灌 group（人群 ≤20）；`GROUP_ANALYZE` 灌 group/compare_groups.items（共用人群候选）与 labels.items（跨实体召回可分析标签 Top-30）；`GROUP_EXPORT` 灌 group 与 datasource（数据源 ≤20）；`LABEL_CREATE` 灌 entity（≤20）与 dataset（抽取期 entity 未知，跨实体召回数据集 ≤20，带资源安全阀）。

`buildPrompt` 的角色句按意图生成：GROUP_CREATE 保持 Phase 1 验证过的专属话术（4 条硬性约束：只能从 enum 选、enum 为空就用 `clarification_needed`、每叶子必须给 label+operator、数值用规范十进制）；其余四意图共用通用约束（enum 只能选合法值、自由文本槽只能取用户明确表述绝不猜测、可选槽未提及直接省略）+ 各自专属规则（如 GROUP_EXPORT 的 execute_now 仅在用户明确表达「立即投递/马上执行」时为 true）。`callModel` 用 `temperature(0.0)` 保证稳定。**任何异常返回 null**，调用方据此降级；监控埋点（`AGENT_MONITOR` 的 slot_extract 阶段）已补 `intent` 字段，可按意图聚合成功率/畸形率。

### 3.6 槽位流水线（中）：SemanticCatalog 语义目录

[SemanticCatalog](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/SemanticCatalog.java) 是"enum 注入候选源"与"名称→ID 解析源"的**统一收敛点**。它的所有查询都在 `AgentUserContextSupport.runAs` 内执行，**复用平台 Service 的权限与归属语义**，与 `SemanticTools` 只读工具层同源——保证"注入候选"与"解析校验"口径一致（不会出现"注入了一个用户无权访问的标签"）。

它定义了标签数据类型常量与算子子集：

```java
public static final int DATA_TYPE_TEXT = 1;    // 文本型
public static final int DATA_TYPE_NUMBER = 2;  // 数值型
public static final int DATA_TYPE_DATE = 3;    // 时间型

TEXT_OPERATORS     = [eq, ne, contains, not_contains, is_null, is_not_null]
NUM_DATE_OPERATORS = [eq, ne, gt, gte, lt, lte, in, not_in]
NULLARY_OPERATORS  = [is_null, is_not_null]   // 不带 values
```

`operatorsForDataType(dataType)` 按类型返回合法算子子集——**这是"结构层拦截非法组合"的基础**（文本标签不给 gt/lt）。

**名称→ID 匹配**采用"精确 ID > 精确名 > 模糊包含"的三级降级策略。以 `matchLabel` 为例：

```java
for (Label l : pool) if (key.equalsIgnoreCase(l.getLabelId())) return singletonList(l);  // ID 精确命中，唯一
// 再按 name 分 exact / fuzzy 两档
if (!exact.isEmpty()) return exact;
return fuzzy;
```

返回的是**候选列表**（0/1/多）：0 个→INVALID、1 个→RESOLVED、多个→AMBIGUOUS。这个"返回列表而非单值"的设计，让上层 SlotResolver 能据此决定是解析成功还是触发澄清。

**算子归一 `normalizeOperator`** 是准确率的另一大功臣。它维护一张别名表 `OPERATOR_ALIASES`，把中英文/符号/口语全部归一到标准 op：

```java
putAliases(m, "gte", ">=", "≥", "大于等于", "不小于", "至少", "不低于");
putAliases(m, "lte", "<=", "≤", "小于等于", "不大于", "至多", "不超过", "不高于");
putAliases(m, "contains", "包含", "含", "like", "包括");
putAliases(m, "is_null", "为空", "空", "null", "isnull", "没填", "未填写");
```

归一时先 `trim().toLowerCase().replaceAll("\\s+", "")`，命中标准算子直接返回，否则查别名表，**无法识别返回 null**（调用方判 INVALID）。这意味着用户说"消费金额不低于1000"，"不低于"能被正确归一为 `gte`。

### 3.7 槽位流水线（下）：SlotResolve 确定性解析 + 批量澄清

[SlotResolver.resolve](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/SlotResolver.java)（统一入口，按意图分发；GROUP_CREATE 委托 `resolveGroupCreate`）把"自然值"解析为"可落库结构"。它的类注释写明了铁律：**本类绝不调用 LLM、绝不抛异常中断对话，任何不确定都转化为结构化澄清。**

解析顺序有依赖关系：

```java
// 1) 实体（决定标签解析的命名空间）——必须最先解析
String entityIdentifierId = resolveEntity(text(rawSlots, "entity"), rc);
rc.entityIdentifierId = entityIdentifierId;
// 2) 人群名/描述（可选自由文本，原样保留）
// 3) 条件过滤树（递归解析）——依赖 entityIdentifierId 作为标签命名空间
// 4) segments（可选，已有人群二次圈选）
```

**实体必须最先解析**，因为标签是挂在实体标识下的——`matchLabel(labelRaw, entityIdentifierId, ctx)` 需要实体作为命名空间来缩小标签候选池。

**澄清逃逸短路**：若模型填了 `clarification_needed`，直接短路返回澄清，**翻译为规则前必须剥离**（绝不带着臆测的 condition_filter 往下走）：

```java
String clarifyText = text(rawSlots, "clarification_needed");
if (StringUtils.isNotBlank(clarifyText)) {
    return builder.needClarify(true).clarificationText(clarifyText)...build();
}
```

**递归条件树解析 `resolveNode`**：判断节点含 `and`/`or` 则走 `resolveGroup`，否则走 `resolveLeaf`。

`resolveGroup` 体现了**两层限制**：

```java
if (hasAnd && hasOr) { rc.invalid(path, "同一分组不能同时包含 and 与 or..."); return; }
for (child : arr) {
    if (child.has("and") || child.has("or")) {   // 分组内再嵌分组
        rc.invalid(cpath, "暂不支持超过两层的嵌套条件...");  // 判 INVALID
        continue;
    }
    ConditionNode leaf = resolveLeaf(child, rc, cpath);
}
```

**为什么限制两层？** 平台规则模型是**固定 5 层**（非无限递归），`buildNestedRule` 只能无损映射"顶层 AND + 单层分组"。第三层嵌套会破坏映射，所以在这里就判 INVALID 并引导用户简化（而不是等到落库时才失败）。

`resolveLeaf` 是**逐叶三步校验**（标签→算子→取值），任一步失败就记澄清并返回 null：

```java
// ① 标签名 → ID
List<Label> labelHits = semanticCatalog.matchLabel(labelRaw, rc.entityIdentifierId, rc.ctx);
if (labelHits.isEmpty()) { rc.invalid(path+".label", "未找到标签「"+labelRaw+"」...", labelCandidates(...)); return null; }
if (labelHits.size() > 1) { rc.ambiguous(path+".label", "标签「"+labelRaw+"」匹配到多个...", candidatesFromLabels(labelHits)); return null; }
// ② 算子归一 + 类型校验
String op = semanticCatalog.normalizeOperator(opRaw);
if (op == null) { rc.invalid(path+".operator", "不支持的操作符..."); return null; }
if (!semanticCatalog.isValidOperator(op, dataType)) { rc.invalid(path+".operator", "标签「"+labelName+"」不支持操作符「"+op+"」..."); return null; }
// ③ 取值类型强转（判空类算子跳过）
if (!semanticCatalog.isNullaryOperator(op)) {
    for (String v : rawValues) { String coerced = coerceValue(v, dataType, rc, path+".values"); if (coerced==null) return null; values.add(coerced); }
}
return ConditionNode.leaf(labelId, labelName, op, values);
```

`coerceValue` 按数据类型强转/校验：数值型用正则 `-?\d+(\.\d+)?` 校验（先把前导 `+` 去掉），非法则澄清"数值型标签的取值必须是规范数字（如 1000、3.5）"；时间型校验日期格式；文本型原样返回。

**批量澄清（减少对话轮次）**：所有缺/歧义/非法槽都累积进 `ResolveCtx.clarifications`，最后**一次性问全部**，而不是逐个来回问。每条澄清带**可点候选**（实体/标签/算子/人群，上限 `CANDIDATE_LIMIT=15`）。`ResolveCtx` 是个内部类，封装了 `slotStates`（逐槽状态）、`clarifications`（澄清列表）、`tree`（已解析条件树），提供 `resolved/missing/ambiguous/invalid` 四个语义化方法。

最终 `needClarify` 的判定是三重或：

```java
boolean needClarify = rc.needClarify() || entityIdentifierId == null || rc.tree.isEmpty();
```

即：有任何澄清项、或实体没解析出来、或条件树为空，都需要澄清。

**其余四个写意图的解析分支**（`resolveGroupExecute` / `resolveGroupAnalyze` / `resolveGroupExport` / `resolveLabelCreate`）复用同一套 `ResolveCtx` 批量澄清机制，但只做「名称→ID / 校验 / 批量澄清」，不涉及条件树。公共子逻辑被抽为三块：`clarifyEscape`（模型填了 `clarification_needed` 即短路返回澄清；`rawSlots=null` 时也走引导话术；未命中返回 null 由各分支继续具体解析）、`resolveGroupSlot`（单人群槽解析，复用 `matchGroup` 的 0/1/多 语义）、`resolveGroupArray`（人群数组槽批量解析，如 compare_groups）。各分支要点：

- **GROUP_EXECUTE**：仅 group 单槽，最简分支，产出 `group_id/group_name`。
- **GROUP_ANALYZE**：group + labels（必填非空，在人群所属实体命名空间内经 `matchAnalyzableLabel` 解析）+ compare_groups（可选），产出 `label_ids/label_names/compare_group_ids`；analysis_name/desc 原样透传（缺省自动生成发生在计划构建期，见 §3.9）。
- **GROUP_EXPORT**：group + datasource（`matchDatasource`）+ 自由文本 table_name/target_column（仅做非空校验，无候选源）+ execute_now 布尔归一。
- **LABEL_CREATE**：entity + dataset（`matchDataset` 命中时携带字段清单）→ `dataset_field_name` 按数据集真实 fields 大小写不敏感匹配，不匹配→澄清并附「字段名（类型）」候选；`label_data_type` 以字段真实类型启发式推断为准（`inferDataType`：含 date/time→3，含 int/decimal/double/float/numeric/number→2，其余→1），模型给值仅在无法推断时兜底；label_name 重名在 resolve 期按在线标签池 best-effort 拦截，权威校验由 `LabelService.create` 执行期兜底。

### 3.8 澄清与计划预览的下发

回到 ProfileAgentService 的 `writeIntentSlotFlow`（五写意图通用，`type` 由路由 switch 透传）：

```java
rawSlots = slotExtractor.extract(sessionId, type, userMessage, userContext);
resolved = slotResolver.resolve(type, rawSlots, userContext);
resolved.setConfidence(intent.getConfidence());   // 回填路由置信度
recordSlotTrace(sessionId, userTurnNo, userId, type, resolved, rawSlots);  // 写 phase=slot 审计
if (resolved.isNeedClarify()) return clarifyFlux(resolved);          // 澄清短路
return planPreviewFlux(sessionId, userTurnNo, userId, type, resolved, userContext);
```

**澄清短路 `clarifyFlux`**：发一个 `clarify` 的 `CustomEvent`（携带聚合问句文本 + 结构化候选）后立即完成流。`buildClarifyText` 把多条澄清聚合成"为了准确完成人群圈选，请补充以下信息：1. ... （可选：候选A、候选B 等）"的可读文本，候选超过 8 个用"等"截断。

**计划预览 `planPreviewFlux`**：

```java
String planId = UUID.randomUUID().toString();
Map<String, Object> resolvedSlots = resolved.getResolvedSlots();
ExecutionPlan plan = groupWorkflowAgent.buildPlan(planId, type, resolvedSlots, userContext);  // GROUP_CREATE 含 dry-run
String idempotencyKey = GroupWorkflowAgent.idempotencyKey(type.name(), resolvedSlots, userId);

agentTaskStateMapper.insert(AgentTaskState.builder()
        .planId(planId).sessionId(sessionId).turnNo(userTurnNo).userId(userId)
        .intent(type.name())
        .idempotencyKey(idempotencyKey)
        .resolvedSlots(JSONUtils.toJsonString(resolvedSlots))   // ← 确定性执行依据
        .plan(JSONUtils.toJsonString(plan))
        .status(AgentTaskState.STATUS_PENDING)                  // ← 待审批
        .build());
recordPlanTrace(...);  // 写 phase=plan 审计

Map<String, Object> value = new LinkedHashMap<>();
value.put("text", plan.getSummary());
value.put("plan", plan);
return Flux.<AgentEvent>just(new CustomEvent(PLAN_PREVIEW_EVENT, value));
```

关键点：**解析槽位与计划同时落库**（`resolved_slots` 是后续确定性执行的唯一依据），状态置 `pending`，然后下发 `plan_preview` 事件。整个写意图的 SSE 流到这就结束了——**审批是独立的 REST 往返，不占用 SSE 流**。

### 3.9 工作流层：GroupWorkflowAgent 生成计划 + dry-run 预估

[GroupWorkflowAgent.buildPlan](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/workflow/GroupWorkflowAgent.java)（签名含 `IntentType`，switch 五分支）是"写域 = 代码状态机/图 orchestrator"的落地：LLM 只在 SlotExtract 节点抽槽，本类在其后把确定性解析槽位组装为**人类可读的执行计划**。

**五分支与 dry-run 的取舍**：仅 GROUP_CREATE（`buildGroupCreatePlan`）做 dry-run 预估，其余四意图（`buildGroupExecutePlan` / `buildGroupAnalyzePlan` / `buildGroupExportPlan` / `buildLabelCreatePlan`）没有可预估对象，`estimatedCount=null`、计划只做参数复述 + warning 提示。五分支产出同一 `ExecutionPlan` 结构，前端 `plan_preview` 渲染零改动。**自动命名回写同样泛化**：GROUP_ANALYZE 的 analysis_name、GROUP_EXPORT 的 export_name 缺省时自动生成（「人群名_分析/投递_时间戳」）并回写 `resolved_slots`，与 GROUP_CREATE 的 group_name 回写是同一一致性保障。

GROUP_CREATE 分支的 **dry-run 预估（只读，不落库）**：

```java
GroupRule rule = groupTools.buildNestedRule(conds);   // 规则树无损映射为平台 GroupRule
estimated = AgentUserContextSupport.runAs(ctx, () -> groupService.estimateGroupCount(rule));
```

预估**失败不阻断计划生成**，而是降级为一条 warning（"预估人数暂不可用"）。这体现了"预估是辅助信息、不是必要前提"的取舍。

计划会累积多条 warning：预估为 0（"请检查圈选条件是否过严"）、自动命名（"未指定人群名称，已自动命名为「AI人群_时间戳」"）、segments 非空（"当前版本仅展示，执行时暂不合并"）。

**名称回写**是一个容易忽略但重要的一致性保障：

```java
if (StringUtils.isBlank(groupName)) { groupName = "AI人群_" + 时间戳; autoName = true; }
rs.put("group_name", groupName);   // ← 回写解析槽位
```

**为什么要回写？** 保证"计划预览展示的名称"与"审批后执行落库的名称"**完全一致**。如果不回写，自动生成的名称只存在于计划里，而 `resolved_slots` 里仍是空——执行时会再次生成一个**不同时间戳**的名称，导致用户看到的和实际创建的对不上。

计划用 `ExecutionPlan.PlanField`（label/value + 语义 kind）组织展示行，kind 有 `text`/`condition`/`estimate`/`target` 四种供前端差异化渲染。`renderTree` 把条件树渲染成可读文本（顶层用"且"连接，分组按 logic 用"且/或"，叶子为"标签 算子 取值"）。

**幂等键 `idempotencyKey`**：

```java
public static String idempotencyKey(String intent, Map<String, Object> resolvedSlots, String userId) {
    Map<String, Object> canonical = resolvedSlots == null ? new TreeMap<>() : new TreeMap<>(resolvedSlots);
    String raw = intent + "|" + JSONUtils.toJsonString(canonical) + "|" + userId;
    return sha256Hex(raw);
}
```

**用 `TreeMap` 固定顶层键序**是关键——否则同样的槽位因 JSON 字段顺序不同会算出不同的哈希，幂等去重就失效了。相同"意图 + 槽位 + 用户"→ 相同键，用于重试/重复审批去重。

### 3.10 审批执行：AgentPlanService 状态机 CAS + 幂等去重

用户在卡片上点"批准执行"或"取消"，前端走独立 REST 调 [AgentPlanController.approve](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/controller/AgentPlanController.java#L40-L58)，回调 [AgentPlanService.approve](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/core/AgentPlanService.java#L64-L77)。它按顺序做 5 件事：

**① 归属校验**：计划必须属于当前用户，跨用户按"不存在或无权操作"语义处理（不泄露计划存在性）。

**② 写配额守卫（在 CAS 之前拦截）**：

```java
String blocked = guardrails.checkWriteQuota(state.getUserId(), state.getIntent());
if (blocked != null) {
    recordTrace(state, "blocked", TRACE_OK);   // ← 配额拦截是"正常业务结果"，记 ok
    return PlanResultVO...status(FAILED).message(blocked).build();
}
```

**被拦截的计划保持 `pending`**（不产生终态污染），配额恢复后用户可重新审批。

**③ 状态机 CAS**：

```java
int rows = agentTaskStateMapper.compareAndSetStatus(planId, STATUS_PENDING, STATUS_APPROVED);
if (rows == 0) return currentResult(planId, "该计划已处理，无需重复审批");  // 幂等返回
```

`compareAndSetStatus` 是一条带 `WHERE status='pending'` 的 UPDATE，靠**数据库行锁 + 影响行数**实现 CAS。**并发双击/重复请求时，只有一个能成功把 pending 改成 approved**（rows=1），其余 rows=0 直接幂等返回当前终态，绝不重复执行。

**④ 幂等键去重**：

```java
List<AgentTaskState> executed = agentTaskStateMapper.selectExecutedByIdempotencyKey(
        state.getIdempotencyKey(), state.getUserId());
if (!executed.isEmpty()) {
    PlanResultVO dedup = reusePriorResult(executed.get(0), state.getPlanId());  // 复用历史结果
    ...
    return dedup;
}
```

同幂等键 + 同用户**已成功执行过**，复用历史结果（标记 `deduped=true`），绝不重复创建人群。这层防护的是"用户换了个会话、或用不同措辞但解析出相同槽位"的场景。

**⑤ 确定性执行 + 落终态**：

```java
PlanResultVO result = deterministicExecutor.execute(state, ctx);
String terminal = result.isSuccess() ? STATUS_EXECUTED : STATUS_FAILED;
agentTaskStateMapper.updateResult(planId, terminal, JSONUtils.toJsonString(result));
recordTrace(state, "approved", result.isSuccess() ? TRACE_OK : TRACE_ERROR);
appendSessionMessage(state, result.getMessage());   // 补写会话历史，刷新可见
```

状态机全貌：`pending → approved → executed/failed`（批准路径），或 `pending → rejected`（拒绝路径）。`appendSessionMessage` 把审批结果摘要**补写进会话历史**（独立 REST 往返、非 SSE 流），保证用户刷新页面后能看到"人群创建成功：《XXX》"。

**`recordTrace` 的 TRACE_OK/TRACE_ERROR 解耦**是一个重要的指标正确性设计：

```java
private static final String TRACE_OK = "ok";       // 流程按预期完成（含拒绝、配额拦截）
private static final String TRACE_ERROR = "error"; // 确定性执行真正失败
```

用户拒绝（rejected）、配额拦截（blocked）都是**预期内的正常业务结果**，记 `TRACE_OK`；仅确定性执行真正失败才记 `TRACE_ERROR`。**这样在线指标 errorRate 只反映工具/流程真实故障，不被正常限流/拒绝虚高。** 这个改动的来龙去脉见 §5.3。

### 3.11 确定性执行器：DeterministicExecutor

[DeterministicExecutor](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/exec/DeterministicExecutor.java) 是"LLM 退出写关键路径"的最终执行者——**本类不含任何 LLM 调用**。它按 `state.intent` 分支，五个写意图各有独立执行方法：

```java
public PlanResultVO execute(AgentTaskState state, UserContext ctx) {
    switch (intent) {
        case INTENT_GROUP_CREATE:  return executeGroupCreate(state, ctx);
        case INTENT_GROUP_EXECUTE: return executeGroupExecute(state, ctx);
        case INTENT_GROUP_ANALYZE: return executeGroupAnalyze(state, ctx);
        case INTENT_GROUP_EXPORT:  return executeGroupExport(state, ctx);
        case INTENT_LABEL_CREATE:  return executeLabelCreate(state, ctx);
        default: /* 暂不支持该意图的确定性执行 → failed */
    }
}
```

`executeGroupCreate` 从持久化的 `resolved_slots` JSON 里取出真实 ID/名称/条件树，**层层校验后**落库：

```java
JsonNode rs = JSONUtils.parseNode(state.getResolvedSlots());
String entityId = text(rs, "entity_identifier_id");
String groupName = text(rs, "group_name");
if (isBlank(entityId) || isBlank(groupName)) return fail(planId, "缺少必要参数...");
JsonNode cf = rs.get("condition_filter");
if (cf == null || !cf.isArray() || cf.size() == 0) return fail(planId, "圈选条件为空...");
List<ConditionNode> conditions = JSONUtils.toList(cf.toString(), ConditionNode.class);

GroupRule rule = groupTools.buildNestedRule(conditions);   // 无损映射
GroupRequest request = new GroupRequest();
request.setGroupName(groupName); request.setGroupType(GroupType.RULE.getCode());
request.setEntityIdentifierId(entityId); request.setGroupRule(rule);
request.setOwner(ctx.getUser().getUserId());               // ← 创建人归属

Group group = GroupConverter.request2do(request);
int rows = AgentUserContextSupport.runAs(ctx, () -> groupService.create(group));  // runAs 内落库
```

**全程在 `runAs` 内执行**，保证创建人归属与鉴权正确。**不抛异常**，失败以 `PlanResultVO.message` 返回（`fail` 工厂方法，intent 透传当前分支）。执行成功回填 `groupId`/`groupName`/`estimatedCount`。

其余四个分支遵循同一契约——从 `resolved_slots` 取真实 ID，`runAs` 内**直调平台 Service**（不解析 Tool 返回字符串）：

- **GROUP_EXECUTE**：`taskExecutionService.executeByRelatedId(groupId, MANUAL)`，回填 instanceId。
- **GROUP_ANALYZE**：组装 `GroupAnalysis`（groupId + labelIdList + compareGroupIdList + 名称/描述）→ `groupAnalysisService.saveAnalysis`。
- **GROUP_EXPORT**：组装 `ExportRequest`（exportType=1 群组投递、exportMode=1 数据源投递、schedulerType=1 手动，`exportConfig` 为 {group_id, datasource_id, table_name, target_column} 的 JSON，对齐前端 `export/create`）→ `exportService.create`；**execute_now 二段执行**——为 true 时续调 `executeByRelatedId(exportId, MANUAL)`，触发失败**不重试创建**（避免重复投递任务），计划整体标 failed 并附「投递任务已创建（exportId=…）但触发执行失败，可在投递管理页手动执行，勿重复创建」。
- **LABEL_CREATE**：组装 `LabelRequest`（属性标签、数据集字段绑定，固定属性对齐 `LabelTools.createLabel`）→ `LabelConverter.request2do` → `labelService.create(label, datasetId, fieldName)`，重名等权威校验由 Service 执行期兜底。

### 3.12 规则树无损映射：buildNestedRule

[GroupTools.buildNestedRule](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/tool/GroupTools.java#L237-L313) 把递归 `ConditionNode` 树映射为平台**固定 5 层**的 `GroupRule` 结构，与前端 `group/create` 完全一致：

```
GroupRule(type=rule)
  └─ RuleExpression(logic=AND)          ← 顶层数组隐式 AND
       └─ RuleGroup(logic=组合逻辑)      ← 每个顶层节点一个 RuleGroup
            └─ Rule(type=1 标签)
                 └─ RuleFilterExpression(AND)
                      └─ RuleFilterGroup(AND)
                           └─ RuleFilter(type=1, id=labelId, op, values)
```

映射规则：顶层数组（隐式 AND）→ `RuleExpression(AND)`，每个顶层节点 → 一个 `RuleGroup`；叶子 → `RuleGroup(AND)` 内单个 Rule；分组 → `RuleGroup(logic=AND/OR)`，其每个叶子子节点 → 一个 Rule。

**两层限制的强制点**在 `toRuleGroup`：

```java
for (ConditionNode child : children) {
    if (child == null || !child.isLeaf()) {
        throw new IllegalArgumentException("暂不支持超过两层的嵌套条件（分组内不能再嵌套分组）");
    }
    rules.add(toRule(child));
}
```

这是**最后一道防线**（SlotResolver 已提前拦截，这里再兜底）。注释里标了 roadmap：扩展模型/执行器后放开任意深度。

GroupTools 还保留了旧的扁平参数版 `buildRule`（供 `estimate_group`/`create_group` 工具用，接收 label_ids/operators/values 三个平行数组），与 `buildNestedRule`（供槽位流水线用，接收条件树）并存——前者服务通用 ReAct，后者服务确定性流水线。

### 3.13 守卫与配额：Guardrails

[Guardrails.checkWriteQuota](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/guard/Guardrails.java#L45-L68) 是 Phase 3 的写操作守卫：

```java
public String checkWriteQuota(String userId, String intent) {
    int limit = agentProperties.getMaxWriteExecutionsPerDay();   // 默认 50
    if (limit <= 0 || isBlank(userId) || isBlank(intent)) return null;  // 不限
    IntentType type = IntentType.fromCode(intent);
    if (!type.isWriteDomain()) return null;   // ← 非写域意图不限流
    try {
        Date since = new Date(System.currentTimeMillis() - ONE_DAY_MS);  // 24h 滑动窗口
        int used = agentTaskStateMapper.countExecuted(userId, intent, since);
        if (used >= limit) return String.format("今日「%s」操作已达上限（%d 次/天）...", type.getDesc(), limit);
    } catch (Exception e) {
        log.warn("[guard] 写配额查询失败，放行: ...");   // ← fail-open
    }
    return null;
}
```

三个设计要点：
1. **只对写域意图限流**（`isWriteDomain`），只读/控制类不受影响。
2. **fail-open 策略**：配额查询本身异常时**放行**（DB 仍是最终事实源，幂等键已防重复创建），避免守卫组件故障阻断正常业务。
3. **24h 滑动窗口**用 `countExecuted(userId, intent, since)` 统计已执行次数。`since` 与 SQL 里的时间字段选择有讲究，见 §5.3。

### 3.14 观测与评测

**在线指标 [AgentMetricsService.metrics](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/observability/AgentMetricsService.java#L57-L101)** 基于 trace + task_state 聚合，算出计划点名的四项核心指标：

| 指标 | 口径 | 数据源 |
|------|------|--------|
| 澄清率 clarifyRate | slot 阶段 `status=clarify` / 全部 slot 轨迹 | trace(phase=slot) |
| 审批拒绝率 approvalRejectRate | `rejected / (executed+rejected+failed)` | task_state |
| 错误率 errorRate | 全阶段 `status=error` / 全部轨迹 | trace |
| fallback 率 fallbackRate | `FALLBACK / live 分类总数` | trace(phase=live) |

统计窗口 `days` 有上限保护：`int window = days <= 0 ? 7 : Math.min(days, MAX_WINDOW_DAYS)`（`MAX_WINDOW_DAYS=90`），防止超大 days 触发全表聚合慢查询。

**离线评测 [IntentEvalService.runIntentEval](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/observability/IntentEvalService.java#L48-L116)** 加载 [intent-golden.json](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/resources/agent/eval/intent-golden.json)（26 条 golden 语料，覆盖 8 类意图），逐条调 `intentRouter.classify`（**纯分类、不写 trace、无副作用**）与期望比对，产出总体准确率、各意图准确率明细与错分样本，作为意图提示词/模型改动的**回归质量门**。

`parseExpected` 对 golden 语料的期望意图做**严格校验**：只接受合法 `IntentType` 名，非法返回 null 并跳过 + 告警。**为什么不复用 `fromCode`？** 因为 `fromCode` 会把拼写错误静默降级为 FALLBACK，导致"期望意图"被污染、准确率失真。这个改动的复盘见 §5.3。

**运营接口 [AgentOpsController](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/controller/AgentOpsController.java)** 暴露两个端点，都加了 `@RequiresPermission(code = "agent:ops", name = "AI助手-运营")`：
- `GET /agent/ops/metrics?days=7`：在线指标
- `POST /agent/ops/eval/intent`：手动触发离线评测

**为什么评测端点必须加权限？** 它会逐条真实调用分类模型（26 条 = 26 次 LLM 调用），属高成本离线任务。若任意登录用户可反复触发，会造成 token 成本失控甚至 DoS。权限校验的灰度开关细节见 §5.5。

**中间监控日志 [AgentMonitorLog](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/support/AgentMonitorLog.java)**：独立 logger 名 `AGENT_MONITOR`，每阶段输出一条**单行 JSON**（固定字段 `stage/ts/sessionId` + 阶段字段），覆盖六个埋点：`intent`（live/shadow 模式、意图、置信度、耗时）、`slot_extract`（ok/parse_failed/error、rawLen、耗时）、`slot_resolve`（complete/clarify、澄清数）、`plan`（planId、字段数）、`approve`（决策、终态）、`error`（反馈码 ref + 分类 category，与 §3.1 的 sanitization 同值，可反查完整堆栈）。与既有两层观测互补：`agent_trace` 表负责跨轮次结构化审计（供指标/回放），SSE 事件流 `collect()` 负责轮次内事件采集，本层负责**实时 grep/日志平台聚合**（不依赖 DB）。如需独立文件落盘，在日志配置中为 `AGENT_MONITOR` 加 appender（additivity=false）即可。**为什么不用 AgentScope Hook？**Hook 拦截的是 Agent 内部推理循环，而本系统所有中间事件已经通过 `streamEvents` 的 Flux 事件流暴露（`collect()` 即拦截点），再挂 Hook 会与事件流重复且耦合框架内部 API；意图/槽位等「路由层」中间态本就在 Agent 之外产生，显式埋点更直接可控。

---

## 四、前端交互：把流式事件渲染成对话

前端只有两个关键文件：[api/agent.ts](file:///Users/smartsi/学习/Code/profile-platform/profile-ui/src/api/agent.ts)（接口层）与 [views/agent/index.vue](file:///Users/smartsi/学习/Code/profile-platform/profile-ui/src/views/agent/index.vue)（对话页）。它们把后端的 SSE 事件流翻译成用户可感知的对话体验。

### 4.1 为什么用 fetch + ReadableStream，而不是原生 EventSource

[streamChat](file:///Users/smartsi/学习/Code/profile-platform/profile-ui/src/api/agent.ts) 没有用浏览器原生的 `EventSource`，而是用 `fetch` + `response.body.getReader()` 手动读流。原因是 `EventSource` 有两个硬限制：

1. **只能发 GET**，无法用 POST 提交 `message`/`sessionId`/`regenerate` 请求体。
2. **不能自定义请求头**，无法带上 `Authorization`（平台的鉴权头）。

因此这里用 `fetch` 发起 `POST /agent/chat`，拿到 `ReadableStream` 后逐块读取、按 `\n\n` 切分 SSE 帧、再逐帧 `JSON.parse`。**关键细节：跨分片缓冲。** TCP 分包不保证一个 SSE 帧恰好落在一个 chunk 里，所以必须维护一个 `buffer` 字符串，每次 `decoder.value` 追加后只处理「已完整（以分隔符结尾）」的帧，剩余半截留在 buffer 等下一 chunk 拼接。少了这步就会出现偶发的 `JSON.parse` 失败。

同时传入 `AbortController.signal`，用户点「停止」时 `abort()` 中断 fetch，触发后端 `doFinally(CANCEL)` 落盘 `stopped` 状态——前后端的「停止」语义由此闭环。

### 4.2 序列化命名：SSE 用 camelCase，REST 用 snake_case

这是一个极易踩坑的不一致点，务必记住：

| 通道 | 序列化器 | 键名风格 | 例子 |
|------|---------|---------|------|
| SSE 事件流 | 后端 `JSONUtils`（手写 `MapBuilder`） | **camelCase** | `sessionId` / `userTurnNo` / `planId` |
| REST 响应（prod profile） | Jackson + 全局 snake_case 策略 | **snake_case** | `plan_id` / `resolved_slots` |

而前端 axios **不做键名转换**。所以 [PlanPreview](file:///Users/smartsi/学习/Code/profile-platform/profile-ui/src/api/agent.ts)（走 SSE 下发）的字段按 camelCase 定义，[PlanResult](file:///Users/smartsi/学习/Code/profile-platform/profile-ui/src/api/agent.ts)（走 REST `approvePlan` 返回）的字段按 snake_case 定义。**为什么 SSE 是 camelCase？** 因为 SSE 事件是后端用 `MapBuilder` 手工拼的 `LinkedHashMap`（见 §3.1），键名由代码字面量决定，天然 camelCase，不经过 Jackson 的命名策略。理解这点，才不会在对接计划卡片时把两套字段名搞混。

### 4.3 事件驱动渲染：applyEvent 状态机

[applyEvent](file:///Users/smartsi/学习/Code/profile-platform/profile-ui/src/views/agent/index.vue#L676-L723) 是前端渲染的中枢，用一个 `switch (ev.type)` 把每类事件映射到对话气泡 `ChatMsg` 的状态变更：

- `session`：回填 `sessionId`，记录 `userTurnNo`/`assistantTurnNo`（供「编辑重发」截断定位）；若是新会话首包，立即刷新左侧列表。
- `thinking`：思考增量。首帧初始化 `bot.thinking = ''`、展开思考块（`thinkExpanded = true`）并记录计时相位起点，后续帧累加 `ev.content`。applyEvent 顶部统一调用 `closeThinkPhase(bot)`：**任何非 thinking 事件到达都视为思考相位结束**，把相位时长累加进 `thinkMs`（口径 = 各 ThinkingBlock Start→End 实际时长之和，不含工具执行耗时）。流式期间思考块展开显示「思考中…」，`onComplete` 时折叠并显示「已思考（用时 X 秒）」——即 DeepSeek 式交互。思考文本与用时随后端 trace 一起持久化（`{"tools":[...],"thinking":"...","thinkMs":n}`），历史回放时直接还原（默认折叠）。
- `delta`：文本增量，`bot.content += ev.content`，实现打字机效果。
- `tool` / `tool_result`：工具调用轨迹。`tool` 事件 push 一个 `state=running` 的步骤；`tool_result` 用 `[...bot.tools].reverse().find(...)` **从后往前**找到最近一个同名 running 步骤，置为 success/error。**为什么反向找？** 因为同名工具可能被多次调用，反向匹配保证结果对应到最近那次调用，而非最早那次。
- `clarify`：渲染**澄清卡片**（`bot.clarify = ev.clarifications`）。用户点候选项时 `pickClarifyCandidate` 把候选名回填输入框（已有内容则追加），可继续补充再发送。
- `plan_preview`：渲染**计划审批卡片**（`bot.plan = ev.plan`，`bot.planStatus = 'pending'`）。
- `error`：置 `bot.error = true`，把**后端已 sanitization 的友好文案**（附反馈码）拼到已有内容后；前端 `sanitizeError` 再兜底——检测到 `event:`/`data:`/`HTTP_STATUS`/`request_id`/堆栈等技术特征时替换为通用文案，**原始报错永不渲染**（只存在于服务端日志）。
- `done`：空处理（收尾在 `onComplete` 里做）。

### 4.4 计划审批的前端状态机

[handleApprovePlan](file:///Users/smartsi/学习/Code/profile-platform/profile-ui/src/views/agent/index.vue#L740-L758) 处理用户点「批准/拒绝」，它**走独立的 REST 往返**（`approvePlan`），与 SSE 主链路解耦：

```
pending ──点击──▶ approving ──REST成功──▶ executed / rejected / failed
                     │
                     └──REST异常──▶ 回退 pending（允许重试）
```

关键设计：进入时先判 `if (!planId || msg.planStatus === 'approving') return`——用 `approving` 中间态**防止用户连点导致重复提交**。后端已有幂等键兜底，但前端先行拦截可避免无意义的网络往返。异常时**回退 `pending` 而非停在 `approving`**，让用户可以重试；据后端返回的 `status`（executed/rejected/failed）切换卡片终态并弹出对应的 success/info/error 提示。

### 4.5 会话管理与重新生成

左侧会话列表支持新建、切换、重命名、删除。「重新生成」复用 `streamChat` 但传 `regenerate=true`，后端 `beginRegenerateTurn` 会复用最后一条用户消息、删除旧助手回复后重跑（见 §3.1 第 3 步）。`onBeforeUnmount` 里 `abortController?.abort()` 保证离开页面时中断在途请求，避免连接泄漏。

---

## 五、踩坑复盘（集中）

本章把落地过程中真实踩到的坑集中复盘。每个坑按「现象 → 根因 → 解法」组织。

### 5.1 HTTP/2 下 SSE 长流随机中断

**现象**：对话跑一会儿，流突然断，报 `Operation timed out`，堆栈里能看到 `Http2Connection.shutdown`。偶发、难复现，短对话正常、长对话（多轮工具调用）高发。

**根因**：JDK HttpClient 默认走 HTTP/2，长流期间服务端/中间层可能发 GOAWAY 或空闲断连，HTTP/2 的连接复用机制此时会主动 shutdown 连接，导致正在进行的 stream 被掐断。

**解法**：在 `dashScopeChatModel` 的 `JdkHttpTransport` 配置里**强制 `httpVersion(HttpVersion.HTTP_1_1)`**，并把 `readTimeout`/`responseTimeout`/`streamIdleTimeout` 从默认 5 分钟放宽到 **10 分钟**，容忍「思考型模型」的长静默期。此外在 SSE 层加 **20 秒心跳注释帧**（`:ping`）防止中间网关空闲超时（见 §3.1 第 5 步）。偶发断流仍由 AgentScope 内置重试兜底（最多 3 次、退避 2s→30s）。三管齐下后断流基本消失。

### 5.2 Reactor 线程丢失 UserContext（ThreadLocal 塌陷）

**现象**：工具方法里取 `UserContextHolder.getUserContext()` 抛「未登录」，但 Controller 明明已登录。

**根因**：SSE 用 `subscribeOn(Schedulers.boundedElastic())`，Reactor 把订阅切到弹性线程池执行，而 `UserContextHolder` 基于 **ThreadLocal**——它绑定在 Tomcat 请求线程上，切线程后就丢了。

**解法**：**三段式上下文透传**。① Controller 在请求线程先 `UserContextHolder.getUserContext()` 取出，作为参数传给 `continueTurn`（见 §3.1 第 1 步）；② 编排层 `RuntimeContext.builder().put(UserContext.class, userContext)` 把它塞进 AgentScope 的 RuntimeContext，框架会注入到每个 `@Tool` 方法的 `UserContext` 形参；③ 工具内部用 [AgentUserContextSupport.runAs](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/support/AgentUserContextSupport.java#L32-L42) 在 **try/finally** 里把 UserContext 重新 set 回当前 Reactor 线程的 ThreadLocal，执行完 finally 里 `clear()`。**为什么必须 finally clear？** 弹性线程池的线程会被复用，不清理会导致用户身份「串号」——这是比丢上下文更严重的安全事故。

### 5.3 指标失真：errorRate 虚高、配额窗口错位、评测集污染

三个观测相关的坑，都属「数据口径不对导致决策被误导」：

1. **errorRate 被正常业务虚高**：最初把「用户拒绝计划（rejected）」「守卫拦截（blocked）」也记成 `status=error`，导致 errorRate 高得吓人。但这些其实是**正常业务结果**，不是系统错误。**解法**：在 [AgentPlanService](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/core/AgentPlanService.java) 里解耦 TRACE_OK/TRACE_ERROR——rejected/blocked 记 `ok`，**只有真正执行失败才记 `error`**。

2. **写配额 24h 窗口用了错误的时间字段**：限流统计 `countExecuted` 最初按 `gmt_create` 过滤，但计划可能今天创建、明天才审批执行，用创建时间会把「昨天创建今天执行」的记录漏算，配额形同虚设。**解法**：改用 `gmt_modified`（状态变为 executed 的时刻）作为窗口基准。

3. **评测集拼写错误被静默降级**：`IntentEvalService` 最初复用 `IntentType.fromCode` 解析 golden 语料的期望意图，但 `fromCode` 对无法识别的值**回退 FALLBACK**。若评测集里手误写错意图名，会被静默当成「期望 FALLBACK」，污染准确率。**解法**：新增 [parseExpected](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/observability/IntentEvalService.java#L123-L134) 做**严格校验**——只接受合法 `IntentType` 名，非法返回 null，由调用方**跳过该条并告警**，绝不静默降级。

### 5.4 中文 token 被严重低估，上下文超限

**现象**：多轮长对话偶发模型报上下文超长，但按「字符数/2」估算的 token 明明没到上限。

**根因**：早期 `approxTokens` 用「字符数 ÷ 2」粗估 token。这个公式对英文大致成立（英文约 4 字符/token，除 2 反而偏高），但对**中文严重低估**——主流分词器里 1 个 CJK 字符往往≈1~2 个 token，而「字符数/2」把 2 个汉字算成 1 个 token，导致裁剪阈值失效、实际塞进去的 token 远超预算。

**解法**：改成 **CJK 感知的近似估算**（见 [ProfileAgentService.approxTokens](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/core/ProfileAgentService.java)）：逐字符区分，CJK 字符按 ~1 token 计，其它字符按 `other / 3.5` 计，公式 `(int) Math.ceil(cjk + other / 3.5) + 1`。`trimToTokenBudget` 据此从旧到新裁剪历史，保住最近上下文。

### 5.5 权限注解被灰度开关「默认放行」

**现象**：给运营端点加了 `@RequiresPermission`，自测时未授权用户却能正常访问，一度以为注解没生效。

**根因**：`@RequiresPermission(code, name)` 的拦截受全局灰度开关 `profile.permission.enabled` 控制，**默认 false（放行所有）**。这是平台为了平滑灰度权限体系而设的总开关——关闭时注解不拦截，方便存量接口逐步接入。

**解法/结论**：这不是 bug，是**有意的灰度设计**。理解它有两层意义：① 自测权限必须先把 `profile.permission.enabled=true` 打开，否则测的是「放行路径」；② 加注解本身仍有价值——一旦平台整体开启权限，这些端点自动纳管，无需回头补。**教训**：看到「加了权限却能访问」，先查灰度开关，别急着怀疑注解失效。

### 5.6 计划预览名称与落库名称不一致

**现象**：计划卡片预览显示的人群名，与审批后实际落库的人群名对不上（预览是「高价值女性用户」，落库却带了后缀或不同）。

**根因**：`buildPlan` 阶段做 dry-run 预估时，若名称需要规整/去重/补全，规整结果只写进了预估逻辑，没回写到将要持久化的槽位，导致「预览看到的」与「执行用的」是两份数据。

**解法**：在 [GroupWorkflowAgent.buildPlan](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/workflow/GroupWorkflowAgent.java) 里把规整后的名称**回写 `resolvedSlots`**（`rs.put(...)`），让预览与落库**共享同一份 resolved_slots**。原则：**预览即契约**——用户批准的是他看到的那份数据，执行必须严格照此，不能二次加工。dry-run 预估失败也**不阻断**计划生成（预估只是参考，不该因预估服务抖动挡住正常圈选）。

### 5.7 模型厂商原始报错直接暴露给用户

**现象**：模型服务返回 400 时，对话气泡里直接渲染出一大段红色技术 dump：`HTTP request failed with status 400 | id:1 event:error :HTTP_STATUS/400 data:{"code":"InvalidParameter","message":"url error...","request_id":"..."}`——既吓到用户，又泄露内部实现（厂商、状态码、request_id、帮助链接）。

**根因**：`AgentChatController` 订阅的 `err` 回调里 `sendError(emitter, StringUtils.defaultIfBlank(err.getMessage(), ...))` 把 AgentScope 包装的厂商异常 message **原样跨越信任边界**下发；前端 `case 'error'` 又原样拼进气泡 content。异常 message 是写给开发者看的，不是写给用户看的。

**解法**：业界通行做法（OWASP 错误处理规范 / 云厂商错误码设计）是「**原始错误不出信任边界**」：新增 [AgentErrorMapper](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/support/AgentErrorMapper.java) 在边界处做 sanitization——① 业务友好文案（含中文且无技术标记）透传；② 技术错误沿 cause 链聚合关键词归类（429/限流、401/403/认证、400/参数、内容安全、timeout、HTTP/2/连接、5xx）映射为**可行动**友好文案（告知用户下一步做什么）；③ 附 8 位反馈码供用户报障，服务端 `log.error` 同值记录反馈码 + 分类 + 完整堆栈（correlation id 思路）。前端再加 `sanitizeError` 正则兜底（纵深防御）。**教训**：任何 `e.getMessage()` 直达 UI 的链路都是泄露点，错误文案必须「分类化、可行动、可追溯」三件套。

### 5.8 模型吐出括号不匹配的畸形 JSON，日志只剩无上下文堆栈

**现象**：日志突然出现一条 ERROR 级完整堆栈 `JsonParseException: Unexpected close marker ']': expected '}'`，源头是模型输出的槽位 JSON 括号不匹配（截断/多吐闭括号）；当轮降级澄清，但排查时只看到共享工具里一句无上下文的 `parse object exception!`，既不知道哪个会话、也看不到模型原始输出。

**根因**：LLM 结构化输出不是可靠的 JSON 生成器——低温度下仍可能截断或多吐闭括号；而 [SlotExtractor.parseJsonObject](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/router/SlotExtractor.java) 原先只做 `indexOf('{')..lastIndexOf('}')` 的朴素截取，救不回括号错配；`JSONUtils.parseNode` 失败时打 ERROR 堆栈但不带 sessionId/raw，定位成本高。

**解法**：① 新增 `repairBrackets`：逐字符扫描（识别字符串字面量与转义），缺失的闭括号自动补齐、根层孤立闭括号丢弃——实测截断、多 `]`、缺 `}` 三类常见畸形均可救回为合法 JSON，避免一次括号错配就丢掉整轮槽位（降级 ReAct 烧更多 token）；② 修复/失败时日志记录 before/after 与原始输出（截断 800 字符），均带 sessionId；③ `AGENT_MONITOR` 监控日志（见 §3.14）的 `slot_extract.status=parse_failed` 可直接聚合畸形输出占比。**教训**：LLM 结构化输出必须假设会畸形，「宽容解析 + 修复 + 可观测降级」比重试更省成本（重试多烧一轮 token 与时延，且大概率再次畸形）。

---

## 六、架构现状与 Roadmap

### 6.1 现状：五个写意图全部跑通确定性槽位链路

必须如实说明当前版本的成熟度分层：

- **五个写意图（GROUP_CREATE / GROUP_EXECUTE / GROUP_ANALYZE / GROUP_EXPORT / LABEL_CREATE）**：全部走完「意图路由 → 槽位抽取 → 确定性解析 → 澄清 → 计划预览 → 审批 → 幂等执行 → 审计」全链路。其中 GROUP_CREATE 是 Phase 1 首个样板（唯一含 dry-run 预估），其余四意图为 Phase 2 按同一模式推广（各自一份 schema + 解析/计划/执行分支）。
- **META_QUERY / FALLBACK**：走只读 `metaQaAgent`（仅语义工具），稳定。
- **COMPOSITE**：暂无独立规划器分解，仍落 `default` 走通用 `profileReActAgent`（全工具 + 提示词约束「执行前复述确认」），可靠性依赖模型自觉，是下一步演进方向。
- **死 Bean 已清理**：Phase 1→2 残留的 `groupReActAgent` / `groupToolkit` 未被引用 Bean 已在 Phase 2 删除（见 §2.3 ✅）。

### 6.2 Roadmap

1. **COMPOSITE 监督者规划分解**：把复合写意图分解为多个槽位流水线计划的串联执行，摆脱对全工具 ReAct 提示词自觉的依赖（当前唯一仍走路径 B 的意图，见 §2.1.1）。
2. **segments 真正合并**：当前「叠加已有人群二次圈选」仅在计划展示、执行时不合并（见 §1.2），需补全执行侧的集合运算。
3. **嵌套条件放开**：受平台固定 5 层规则模型限制，当前仅「顶层 AND + 单层分组」两层（见 §3 规则树映射），需在平台侧支持更深嵌套后同步放开。
4. **评测集扩充与自动化**：当前 26 条 golden 语料偏少，且需手动触发；应扩充语料（含 Phase 2 四个新写意图的槽位抽取/解析用例）并接入 CI，作为提示词/模型变更的自动回归门。

---

## 附录：关键配置项

Agent 行为由 [AgentProperties](file:///Users/smartsi/学习/Code/profile-platform/profile-web/src/main/java/com/data/profile/web/agent/config/AgentProperties.java)（前缀 `agent`）统一配置：

| 配置项 | 默认值 | 含义 | 关联章节 |
|--------|:-----:|------|---------|
| `agent.enabled` | `true` | 是否启用 AI 助手总开关 | — |
| `agent.api-key` | 空 | DashScope API Key，缺省回退环境变量 `DASHSCOPE_API_KEY` | §2.3 |
| `agent.model-name` | `qwen3.8-max-0902` | 模型名（兜底默认，实际以 yml / `DASHSCOPE_MODEL_NAME` 为准） | §2.3 |
| `agent.stream` | `true` | 是否开启流式输出 | §3.1 |
| `agent.enable-thinking` | `true` | 对话 Agent 思考模式（DashScope `enable_thinking`），仅作用于 thinking 模型 Bean；关闭后回退无思考的原有行为 | §2.3 / §4.3 |
| `agent.max-iters` | `10` | ReAct 最大迭代轮次 | §2.3 |
| `agent.router-live-enabled` | `true` | 路由是否 live 分发（false 时走 Phase 0 影子分类，不改行为） | §3.2 |
| `agent.router-shadow-enabled` | `true` | 是否开启影子分类（仅 live 关闭时生效） | §3.2 |
| `agent.router-confidence-threshold` | `0.6` | 路由置信度阈值，低于该值判 lowConfidence 走澄清/兜底 | §3.4 |
| `agent.max-history-messages` | `40` | 加载历史消息的最大条数 | §3.2 |
| `agent.max-context-tokens` | `12000` | 上下文 token 预算，超出从旧到新裁剪（<=0 不裁） | §3.2 / §5.4 |
| `agent.max-write-executions-per-day` | `50` | 每用户每意图 24h 内 executed 配额上限（<=0 不限） | §3.13 / §5.3 |

> **构建须知**：本项目**必须用 JDK 17** 编译。命令行构建前先 `export JAVA_HOME=$(/usr/libexec/java_home -v 17)`，再 `mvn -pl profile-web -am compile`；前端在 `profile-ui` 下 `npm run build`。
