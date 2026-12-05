# 人群圈选 DSL 设计技术方案

> 本方案完全以当前仓库源码为准整理，覆盖「前端可视化配置 → 服务端规则模型 → SQL 翻译执行 → AI 自然语言槽位」四条链路上的同一套 DSL 契约。
> 涉及的核心实现：
> - 表示层模型：`profile-web/src/main/java/com/data/profile/web/model/GroupRule.java`、`Rule*.java`
> - 执行层翻译：`profile-web/src/main/java/com/data/profile/web/utils/RuleToSqlTranslator.java`
> - 执行编排：`profile-web/src/main/java/com/data/profile/web/task/GroupTask.java`
> - AI 槽位 DSL：`profile-web/src/main/resources/agent/slot-schema/group_create.slots.json`
> - AST 与映射：`agent/rule/ConditionNode.java`、`agent/router/SlotResolver.java`、`agent/tool/GroupTools.java`

---

## 1. 需求分析：圈选为什么必须有一门 DSL

人群圈选的业务本质是一句话：**在某个实体（用户 / 设备 / 会员）上，用一组布尔条件筛出实体 ID 集合，并把结果物化成一张可复用的人群表**。

平台提供三种创建方式（`GroupType`，`profile-common/.../enums/GroupType.java`）：

| 枚举 | code | type 字符串 | 规则载体 |
|---|---|---|---|
| RULE | 1 | `rule` | `RuleExpression`（结构化 DSL，本方案主体） |
| UPLOAD | 2 | `upload` | `uuidFileKey` / `fileList`（不走 DSL） |
| SQL | 3 | `sql` | `sqlText`（裸 SQL 旁路） |

`GroupRule` 是一个「三合一信封」：同一个 JSON 字段 `group_rule` 里用 `type` 区分到底装的是规则树、文件键还是 SQL 文本。真正需要 DSL 的只有 `type=rule`。

圈选 DSL 需要同时服务四类消费者，且它们的诉求互相冲突：

| 消费者 | 诉求 | 冲突点 |
|---|---|---|
| 可视化配置页 | 类型强、层级浅、能双向回显 | 用户想嵌套，UI 不想做递归编辑器 |
| 元数据库 | 可序列化、可迁移、结构稳定 | JSON schema 一旦落库就不能随意破坏兼容 |
| 分析引擎（ClickHouse） | 必须能翻译成集合代数 | 任意布尔表达式（含 NOT、差集）翻译代价高 |
| AI 助手（LLM） | 输出空间要小、要能拒答 | 模型会幻觉 ID / 算子 / 无限嵌套 |

于是设计上收敛成一句话：**用一层"固定层级的规则树"作为唯一权威表示，前端和 AI 各自用自己的交互 DSL 向它做单向投影，最后由一个纯函数翻译器投影到 SQL。**

---

## 2. 架构设计：三层 DSL + 一次翻译

```
             ┌──────────────────────────────────────────────────────────┐
  交互层 A   │  前端可视化 DSL  ruleGroups[]{inner_logic, rules[]}      │
  (人工配置) │  GroupRuleConfig.vue: convertToBackendRule / parseBackend│
             └───────────────────────────┬──────────────────────────────┘
                                         │ 单向投影（REST，snake_case）
             ┌──────────────────────────────────────────────────────────┐
  交互层 B   │  AI 槽位 DSL     JSON Schema draft-07（递归 condition_node）│
  (自然语言) │  SlotExtractor(enum 注入) → SlotResolver(确定性解析)      │
             │  产出运行时 AST：ConditionNode(leaf|group)                │
             └───────────────────────────┬──────────────────────────────┘
                                         │ GroupTools.buildNestedRule
             ┌──────────────────────────────────────────────────────────┐
  表示层     │  权威 DSL（唯一落库结构，固定 5 层）                      │
  (存储/契约)│  GroupRule → RuleExpression → RuleGroup → Rule            │
             │             → RuleFilterExpression → RuleFilterGroup → RuleFilter │
             │  落库：profile_meta_group.group_rule（Gson TypeHandler）  │
             └───────────────────────────┬──────────────────────────────┘
                                         │ RuleToSqlTranslator.translate
             ┌──────────────────────────────────────────────────────────┐
  执行层     │  ClickHouse SQL：AND→INTERSECT / OR→UNION + WHERE 谓词    │
             │  GroupTask：tmp 表写入 → atomicSwap → COUNT 回写          │
             └──────────────────────────────────────────────────────────┘
```

三条关键设计决定：

1. **权威表示只有一份**。无论人工配置还是 AI 生成，最终都收敛到 `GroupRule`，因此执行引擎、血缘、权限、审计只需要理解一种结构。
2. **交互层 DSL 与权威 DSL 不同构**。AI 侧是「递归布尔树」（表达力优先），权威侧是「固定 5 层」（可翻译性优先），二者之间显式存在一个**能力降级映射**（见第 7 节）。
3. **翻译是纯函数**。`RuleToSqlTranslator` 是静态工具类、非 Spring Bean，无状态、不查库；所有元数据通过 `MetadataContext` 参数注入，便于单测与预估复用。

---

## 3. 表示层 DSL：GroupRule 规范

### 3.1 五层结构与七个类

`profile-web/.../model/` 下的规则模型共 7 个类，构成固定层级（不是递归结构）：

```
GroupRule (type=rule)
└── expression : RuleExpression          ← 第 1 层：logic 决定顶层各规则组之间怎么并/交
    └── rule_groups : [RuleGroup]        ← 第 2 层：logic 决定组内规则之间怎么并/交
        └── rules : [Rule]               ← 第 3 层：type 区分标签/群组/事件/行为序列
            └── filter_expression : RuleFilterExpression   ← 第 4 层：logic 决定过滤器组之间
                └── filter_groups : [RuleFilterGroup]      ← 第 5 层：logic 决定组内谓词 AND/OR
                    └── filters : [RuleFilter]             ← 叶子：id + op + values
```

字段规格（严格按源码）：

| 类 | 字段 | 类型 | 语义 | 备注 |
|---|---|---|---|---|
| `GroupRule` | `type` | String | `rule` / `upload` / `sql` | 信封判别字段 |
| | `expression` | RuleExpression | 规则树主体 | `type=rule` 时有效 |
| | `uuidFileKey` / `fileList` | String / List | 上传人群文件 | `type=upload` |
| | `sqlText` | String | 裸 SQL | `type=sql` |
| `RuleExpression` | `logic` | String | `AND` / `OR` | 序列化 `rule_groups`（`@SerializedName`） |
| `RuleGroup` | `logic` / `rules` | String / List | 组内组合逻辑 + 规则列表 | |
| `Rule` | `type` | String | `1`标签 `2`群组 `3`事件 `4`行为序列 | 三个互斥载体字段 |
| | `filterExpression` | RuleFilterExpression | 标签/群组规则用 | `@SerializedName("filter_expression")` |
| | `event` | RuleEvent | 事件规则用 | |
| | `events` | List&lt;RuleSequence&gt; | 行为序列规则用 | `@JsonProperty("events")` |
| `RuleFilterExpression` | `logic` / `filterGroups` | | 序列化 `filter_groups` | |
| `RuleFilterGroup` | `logic` / `filters` | | `filters` 的 `@SerializedName` 冗余 | |
| `RuleFilter` | `type` | int | `1`标签 `2`群组 `3`事件属性 | 叶子种类 |
| | `id` / `name` | String | label_id / group_id；name 仅展示 | |
| | `op` / `values` | String / List | 算子与取值（统一字符串数组） | |
| | `supportOps` | List | 序列化 `support_ops` | 目前**只写不读**，见 12.4 |

`Rule` 的 `event` / `events` 与 `filterExpression` 是互斥的三选一（按 `Rule.type` 决定），这是 DSL 为「事件圈选 / 行为序列圈选」预留的扩展位，但执行层尚未实现（`translateRule` 对 type=3/4 直接 `throw UnsupportedOperationException`）。

### 3.2 关键设计：`logic` 字段在五层里被重新解释

这是整套 DSL 最容易读错、也最精妙的一点：**同名的 `logic` 在不同层面对应完全不同的运算域**。

| 层级 | `logic` 的运算对象 | 翻译产物 |
|---|---|---|
| `RuleExpression` | 若干条**独立人群子查询** | `INTERSECT` / `UNION`（集合运算） |
| `RuleGroup` | 若干条**独立人群子查询** | `INTERSECT` / `UNION`（集合运算） |
| `RuleFilterExpression` | 若干条**独立人群子查询** | `INTERSECT` / `UNION`（集合运算） |
| `RuleFilterGroup` | 同一张表上的若干**谓词表达式** | SQL 里 `WHERE a AND b` / `WHERE a OR b`（谓词运算） |

也就是说：第 5 层是「行内布尔」，第 1~4 层是「行间集合布尔」。整套 DSL 因此**不需要 ANY / ALL / EXISTS 这类相关子查询语义**——所有布尔组合都被集合运算吸收了。这在数学上等价，因为人群本身就是 ID 集合：

```
条件 A ∧ 条件 B   ≡   set(A) ∩ set(B)
条件 A ∨ 条件 B   ≡   set(A) ∪ set(B)
```

代价是 SQL 体积随条件数线性增长（每层组合都要包一层括号），换来的是翻译器只需 300 行、且支持任意标签跨数据集组合而不用推导 JOIN 条件。

### 3.3 命名与序列化：双通道都保持 snake_case

DSL 有两套序列化器，必须保证键名一致，否则「前端提交的 JSON」和「落库的 JSON」会分叉：

- **REST 通道**：`profile-web/src/main/resources/config/prod/application.yml` 配置 `spring.jackson.property-naming-strategy: SNAKE_CASE`，全局把 `filterExpression` 映射成 `filter_expression`。
- **持久化通道**：`GroupRuleHandler extends GsonTypeHandler<GroupRule>`，用 Gson 序列化，靠字段上的 `@SerializedName` 保证 snake_case。

因此 `Rule.events` 上用的是 `@JsonProperty` 而不是 `@SerializedName`——因为它的 Java 名与 snake_case 结果相同（`events`），Gson 默认行为刚好正确，属于「碰巧无害」而非「有意设计」，后续如果新增 `sequenceEvents` 这类字段就必须补 `@SerializedName`（见 12.4）。

另外注意：AI 会话的 SSE 事件走 `JSONUtils`（camelCase），与 REST 的 snake_case 命名不同，前端 `profile-ui/src/api/agent.ts` 中已用注释显式声明这一差异，避免混淆。

### 3.4 持久化

```
profile_meta_group.group_rule  (VARCHAR(500) 声明，实际以 LONGVARCHAR 传输)
        ↑
GroupMapper.xml: <result column="group_rule" property="groupRule"
                  typeHandler="com.data.profile.web.handler.GroupRuleHandler"/>
```

`GsonTypeHandler` 通过反射拿子类泛型参数完成反序列化，所以 `GroupRuleHandler` 是个空壳类。这里有一个隐含风险：建表语句声明的是 `VARCHAR(500)`，而规则树稍大就会超限（见 12.1）。

---

## 4. 执行层：DSL → ClickHouse SQL

### 4.1 翻译入口

```java
public static String translate(RuleExpression expression, MetadataContext context)
```

`MetadataContext` 是翻译器唯一的「外部世界」入口，包含两张表：

- `labelMetaMap: labelId → {datasetId, fieldName, entityField}`，表名按约定 `"profile_dataset_" + datasetId`
- `groupTableMap: groupId → 结果表名`，缺省回退 `"profile_group_" + groupId`

由 `GroupService.buildMetadataContext(expression)` 遍历规则树按需收集（`collectMetadata` 只对 `filter.type==1/2` 解析），即**懒收集、只查规则里真正引用到的标签**，避免全量元数据加载。

### 4.2 逐层拆解

**顶层 `translate`**：把 `RuleExpression.logic` 转成连接符 `" INTERSECT "` 或 `" UNION "`，对每个 `RuleGroup` 递归求 SQL；**若只有一组则直接返回，不加括号**（`groupSqls.size() == 1` 短路）——这个短路在每一层都存在，是 SQL 可读性的关键。

**`translateRuleGroup`**：结构与 `translate` 完全对称（组内规则同样做集合运算）。之所以重复实现一遍而不是复用，是因为泛型不同（`RuleGroup` vs `RuleExpression`），项目选择了显式复制而非抽象。

**`translateRule`**：按 `Rule.type` 分派。`"1"` 走 `translateLabelRule`，`"2"` 走 `translateGroupRule`，`"3"/"4"` 明确抛 `UnsupportedOperationException`——**DSL 先占位、执行器后补齐**，让「未实现」在运行期显式暴露而不是静默降级成错误的人群。

**`translateLabelRule` → `translateFilterGroup`** 是最值得细看的一环：

```java
// 按 datasetId 分桶，同一数据集的 filter 合并到一条 SQL
Map<String, List<RuleFilter>> filtersByDataset = new LinkedHashMap<>();
for (RuleFilter filter : filterGroup.getFilters()) {
    if (filter.getType() == 1) {
        LabelMeta meta = context.resolveLabelMeta(filter.getId());
        filtersByDataset.computeIfAbsent(meta.getDatasetId(), k -> new ArrayList<>()).add(filter);
    } else if (filter.getType() == 2) {
        filtersByDataset.computeIfAbsent("__group__" + filter.getId(), k -> new ArrayList<>()).add(filter);
    }
}
```

这里做了两件重要的事：

1. **同数据集谓词合并**。同一个 `RuleFilterGroup` 里的多个标签，如果底层来自同一张 `profile_dataset_{id}`，就合并进一条 `SELECT DISTINCT {entityField} FROM 表 WHERE c1 AND c2`，而不是各查一次再 `INTERSECT`。这是整条链路上最有效的性能优化：一次标签规则从 N 次扫描 + N-1 次集合运算，降到 1 次扫描。
2. **用 `"__group__"` 魔法前缀给群组过滤器占桶**，让群组过滤天然独占一桶（不被合并进任何标签查询）。因为群组的结果表结构与数据集不同（只有 `entity_id`），不能被塞进同一个 WHERE。前缀是内部实现细节，不会泄漏到 SQL。

分桶之后，桶间仍按 `logic` 做 `INTERSECT` / `UNION`——注意此处复用了同一个 `logic` 变量同时决定「桶内 WHERE 连接符」与「桶间集合连接符」，语义上一致（AND 时两处都缩小集合，OR 时两处都扩大集合），但这是**一个隐式约定而非显式校验**（见 12.3）。

**生成的所有子查询统一以 `AS entity_id` 输出**（标签侧 `SELECT DISTINCT {entityField} AS entity_id`，群组侧 `SELECT DISTINCT entity_id FROM profile_group_x`）。这是 `INTERSECT` / `UNION` 能在 ClickHouse 里成立的前提——集合运算要求两侧列名与列数一致，`AS entity_id` 就是这套 DSL 的「统一输出 schema」。

### 4.3 谓词构造与注入防护

`buildCondition(fieldName, op, values)` 是 DSL 叶子到 SQL 片段的唯一映射点，12 个算子全部穷举，`default` 分支抛异常（白名单式，未知算子绝不下发到引擎）：

| op | SQL | 取值约定 |
|---|---|---|
| `eq` / `ne` | `f = 'v'` / `f != 'v'` | 取 `values[0]` |
| `gt` / `gte` / `lt` / `lte` | `f > / >= / < / <= 'v'` | 取 `values[0]` |
| `contains` / `not_contains` | `f LIKE '%v%'` / `NOT LIKE '%v%'` | 需额外转义通配符 |
| `is_null` / `is_not_null` | `f IS NULL` / `IS NOT NULL` | 无取值 |
| `in` / `not_in` | `f IN ('a', 'b')` | 多值 |

防护是三层递进的字符串替换，**顺序不可颠倒**：

```java
private static String escape(String value) {
    // 先转义反斜杠，再转义单引号，顺序不可颠倒
    return value.replace("\\", "\\\\").replace("'", "\\'");
}
private static String escapeLike(String value) {
    return escape(value).replace("%", "\\%").replace("_", "\\_");
}
```

先 `\` 后 `'`：若反过来，`\'` 里的反斜杠会被二次转义成 `\\'`，导致闭合引号被吃掉，直接构成注入点。`escapeLike` 在此基础上再转义 `%` 与 `_`，防止用户输入的 `%` 被当成通配符扫全表。

需要指出的残留风险：这套防护是**手工转义而非参数化查询**。所有值一律加引号（`quote()`），数值条件也会生成 `amount > '1000'` 这样的字符串字面量比较，依赖 ClickHouse 的隐式类型转换——功能上正确，但可能影响分区裁剪与索引选择（见 12.2）。

### 4.4 预估 vs 正式执行

同一个 `translate` 产物被两个场景复用，只是外层包装不同：

```
预估（GroupService.estimateRuleGroupCount）
  SELECT COUNT(DISTINCT entity_id) FROM ( <subQuery> )
正式（GroupTask.run）
  DROP tmp → CREATE tmp → INSERT INTO tmp SELECT DISTINCT entity_id FROM (<subQuery>)
  → swapTables(result, tmp) → DROP tmp → SELECT COUNT(*) FROM result → updateGroupCount
```

`GroupTask` 的「写临时表 + 原子交换」是圈选结果发布的关键：交换前所有读者看到的仍是上一版完整人群，不会出现「先 TRUNCATE 再慢慢 INSERT」导致的中间空窗。

执行前还有两道**引用完整性防御**（`GroupTask` L74-L93）：

1. **自引用检测**：`collectReferencedGroupIds(expression)` 收集所有 `type=2` 引用的 groupId，若包含自身则拒绝（否则 SQL 会自读自写）。
2. **被引用群组结果表存在性校验**：走 `analysisEngineService.tableExists("profile_group_" + refId)`，未跑过的直接提示「请先执行该群组」，把「查不到表」这种底层报错转成用户能执行的指引。

### 4.5 裸 SQL 旁路

`type=sql` 不进 DSL，`GroupTask` 直接取 `sqlText` 当子查询。它的守卫在 `GroupService.create`（L192-L215）：

```java
String[] forbidden = {"DROP ", "DELETE ", "ALTER ", "TRUNCATE ", "INSERT ", "UPDATE ", "CREATE "};
// 命中关键字 → 拒绝
String dryRunSql = "SELECT entity_id FROM (" + sqlText + ") LIMIT 0";
analysisEngineService.executeStatement(dryRunSql);   // 语法 + 输出列名校验
```

关键字黑名单带尾空格（避免误伤名为 `create_time` 的列），`LIMIT 0` dry-run 既验证语法、又强制子查询必须产出 `entity_id` 列（与 DSL 的 `AS entity_id` 契约对齐）。这是「旁路」而非「替代」：灵活但不结构化、无法血缘分析，所以 DSL 仍是主路径。

---

## 5. 交互层 DSL（A）：可视化配置契约

前端 `profile-ui/src/views/group/components/GroupRuleConfig.vue` 维护的是一个**扁平两层的交互模型**，与后端 5 层 DSL 不同构：

```ts
interface GroupRule {                 // 单条规则（前端视角）
  rule_type: 'tag' | 'group' | 'event' | 'sequence'
  tag_id?; tag_data_type?; operator?; value?          // 标签
  group_id?; relation?                                // 群组（in / not_in）
  event_code?; happen_type?; time_range?; metric?     // 事件
  sequence_events?: SequenceEvent[]                   // 行为序列
}
interface RuleGroup {
  inner_logic: 'AND' | 'OR'   // 组内规则之间的逻辑  → 后端 RuleGroup.logic
  logic: 'AND' | 'OR'         // 与其他规则组的逻辑  → 后端 RuleExpression.logic（实际由 groupsLogic 统一提供）
  rules: GroupRule[]
}
```

正向投影 `getGroupRule()`（L813-L824）：

```js
{ type: 'rule',
  expression: {
    logic: groupsLogic.value,                        // 全局统一的组间逻辑
    rule_groups: ruleGroups.map(g => ({
      logic: g.inner_logic,
      rules: g.rules.map(convertToBackendRule) })) } }
```

`convertToBackendRule` 按 `rule_type` 分派，每条前端规则都被展开成「一个 Rule + 一个 filter_expression + 一个 filter_group + 一个 filter」的四重单元素嵌套——因为后端模型要求 `Rule` 内部必须有 `RuleFilterExpression`，而 UI 在这一层不提供布尔组合能力。

- `tag`：`filter.type=1`，`op` 直接透传后端算子码（`mapOperatorToBackend` 就是 `op || 'eq'`，不做符号转换），`value` 单值化成 `[String(value)]`
- `group`：`filter.type=2`，把 UI 的 `relation` 翻译成 `op = '=' / '!='`、`values = ['是']`
- `event`：`Rule.type=3`，`event` 节点装 `{event:{eventId,eventName}, measure:{name,type,op,values}, period:{type:2,...}}`，`filter_groups` 留空
- `sequence`：`Rule.type=4`，只填 `events[]`

**回显是有损的**。`parseBackendRule`（L910+）对 tag/group 只读 `filter_expression.filter_groups[0].filters[0]`——即**只还原每层第一个元素**。所以通过 AI 或 API 写入的多过滤器规则组，在前端编辑页打开时会被截断显示。这是交互 DSL 与权威 DSL 不同构带来的必然代价，也是「AI 生成的规则建议用只读预览 + 复制重建而非直接编辑」的产品理由。

---

## 6. 交互层 DSL（B）：AI 槽位 DSL（JSON Schema v2）

### 6.1 核心认知：准确率是输出空间设计问题

早期做法是让 LLM 直接调工具、写自然语言标签名，再由服务端 fuzzy 纠偏——问题在于「输出空间没有边界」，模型必然幻觉。v2 槽位 DSL 的出发点是**把合法输出空间在请求模型之前就构造好**，让模型只能从合法值里选。

`group_create.slots.json` 的 `description` 里把这条原则写成了文档级约定：

> 核心认知：准确率是输出空间设计问题——圈选规则本质是一棵 WHERE 式过滤 AST。enum 为运行时占位（形如 `<...>` 的字符串），由 SlotResolver 按 entity + 权限 + 相关性召回 Top-N 候选后注入，模型直接选合法值；enum 外口语名回退 fuzzy resolve。核心槽绝不放顶层 required，以保住 clarification_needed 逃逸口。

五条落地原则：

1. **enum 运行时注入**：实体 / 标签 / 算子 / 已有人群四类候选按「权限 + 相关性」召回后灌入 enum 占位。
2. **递归过滤树**：`condition_node = condition_leaf | condition_group`，用 `anyOf` + `$ref` 自引用表达任意深度（嵌套开关由 `items` 指向决定）。
3. **算子按数据类型受限**：字符串标签不给 `gt/lt`，结构层就拦住非法组合。
4. **`clarification_needed` 逃逸口**：顶层 `anyOf` 二选一，允许模型「拒答」而不是硬编。
5. **`segments` 受治理快捷过滤**：已有人群作为整体参与 AND，对齐「二次圈选」产品语义。

### 6.2 Schema 结构逐段拆解

```jsonc
{
  "$schema": "http://json-schema.org/draft-07/schema#",
  "type": "object",
  "additionalProperties": false,          // ① 关闭扩展：模型不能自造字段
  "properties": {
    "entity":            { "enum": ["<可圈选实体，按权限注入>"] },
    "group_name":        { "type": ["string", "null"] },   // ② 可空而非 required
    "group_desc":        { "type": ["string", "null"] },
    "segments":          { "type": "array", "items": { "enum": ["<已有人群…>"] } },
    "condition_filter":  { "type": "array", "items": { "$ref": "#/definitions/condition_node" } },
    "clarification_needed": { "type": "string" }
  },
  "definitions": {
    "condition_leaf":  { "required": ["label", "operator"], "additionalProperties": false,
                         "properties": { "label": {…enum}, "operator": {…enum}, "values": {…} } },
    "condition_group": { "minProperties": 1, "additionalProperties": false,
                         "properties": { "and": {"items":{"$ref":"#/definitions/condition_node"}},
                                         "or":  {"items":{"$ref":"#/definitions/condition_node"}} } },
    "condition_node":  { "anyOf": [ {"$ref":"#/definitions/condition_leaf"},
                                   {"$ref":"#/definitions/condition_group"} ] }
  },
  "anyOf": [ { "required": ["entity", "condition_filter"] },   // ③ 正常路径
             { "required": ["clarification_needed"] } ]        //    或 澄清路径
}
```

逐点说明设计意图：

- **① `additionalProperties: false`** 出现在根、leaf、group 三处。叶子层尤其重要：模型一旦自作主张加 `and`/`or` 之外的键（如 `condition`、`type`），服务端就能直接判定结构非法。
- **② `group_name` 可空**：用户没说名字时，服务端 `GroupWorkflowAgent` 自动命名并在计划 `warnings` 里明示「未指定人群名称，已自动命名为《…》」，而不是逼模型编一个名字。**能由服务端确定性推导的东西，绝不让模型产出**。
- **③ 顶层 `anyOf` 二选一**：这是整套槽位 DSL 里最反直觉但最关键的一条。如果把 `entity` / `condition_filter` 写进顶层 `required`，模型在信息不足时会被 schema 逼着臆造条件，`clarification_needed` 这个逃生门就废了。正确做法是「要么给全套核心槽，要么只给澄清语」，用 `anyOf` 表达互斥。
- **`condition_group.minProperties: 1`** 而非 `required`：因为 `and` 和 `or` 二选一，无法用 `required` 表达，退而约束「至少有一个键」，真正的互斥由服务端 `resolveGroup` 判定（同时含 `and` 和 `or` → INVALID）。
- **`values` 统一 string 数组**：避免模型在 `number` / `string` 之间摇摆导致 schema 校验失败，数值规范化交给服务端（`coerceValue`）。

### 6.3 enum 运行时注入

`SlotExtractor.injectGroupCreateEnums` 用 JSON Pointer 精确覆写 4 处占位：

```java
setEnum(root, "/properties/entity", entityNames(ctx));                       // 上限 20
setEnum(root, "/properties/segments/items", groupNames(ctx));                // 上限 20
setEnum(root, "/definitions/condition_leaf/properties/label", labelNames);   // 上限 30，按关键词相关性召回
setEnum(root, "/definitions/condition_leaf/properties/operator", ALL_OPERATORS);  // 注入全集
```

三个值得注意的实现细节：

- **标签 enum 按用户消息做相关性召回排序**。`SemanticCatalog.recallLabels(keyword, 30, ctx)` 按「完全相等 &gt; 前缀 &gt; 包含」三档分桶后拼接，并带 **500 条资源安全阀**（遍历所有实体在线标签时超过即 break），避免超大目录全量加载拖垮抽取延迟。
- **算子注入的是全集，不是按类型子集**。因为抽取阶段标签还没确定，无法先算合法算子；类型受限推迟到 `SlotResolver` 用 `operatorsForDataType(dataType)` 二次校验。这是「事前约束」做不到的地方的合理退让，并在 `SemanticCatalog` 里以 `DATA_TYPE_TEXT=1 / NUMBER=2 / DATE=3` 三个常量固化。
- **注入后的 schema 直接进 prompt**，不做二次封装：`buildPrompt` 把 `schemaWithEnums.toString()` 原样拼进【JSON Schema】段。因此这份 JSON Schema 同时是「模型输出约束」和「服务端入参契约」的**单一事实源**——改一处两边同时生效。

### 6.4 抽取调用与畸形输出修复

```java
dashScopeChatModel.stream(msgs, emptyList(), GenerateOptions.builder()
        .temperature(0.0).maxTokens(1000).build())
```

`temperature=0.0` 是硬性要求：槽位抽取是结构化映射任务，任何随机性都会让同一句话产出不同人群。

模型输出常见畸形（截断少 `}`、多吐 `]`、字符串里带未闭合引号），朴素的首尾截取 `raw.substring(indexOf('{'), lastIndexOf('}')+1)` 救不回来。`repairBrackets` 用**带字符串状态机的括号栈**做宽容修复：

```java
} else if (c == '}' || c == ']') {
    while (!stack.isEmpty() && !matches(stack.peek(), c)) {
        out.append(closerFor(stack.pop()));   // 栈顶不匹配 → 先补齐缺失的闭括号
    }
    if (stack.isEmpty()) { continue; }        // 根层孤立闭括号 → 丢弃
    stack.pop(); out.append(c);
}
```

`inString` / `escape` 两个标志位保证字符串字面量内部的 `{` `}` 不被当成结构括号。这个函数能救回「`[{...},{...}]` 少一个 `}`」这类高频畸形，省掉一次昂贵的 ReAct 降级。

### 6.5 运行时 AST：ConditionNode

`agent/rule/ConditionNode.java` 是槽位 DSL 解析后的中间表示，字段设计直接对应 schema：

```java
public static final String LEAF = "leaf";
public static final String GROUP = "group";
private String nodeType; private String logic; private List<ConditionNode> children;
private String labelId;  // 已解析为真实 label_id，不是名字
private String labelName; private String op; private List<String> values;
```

注意它是**类型标记式（tagged union）**而非子类继承：`nodeType` + 可空字段。这是刻意的——`DeterministicExecutor` 要把 `resolvedSlots` 里的 JSON 直接 `JSONUtils.toList(cf.toString(), ConditionNode.class)` 反序列化回来，继承结构会带来多态反序列化配置成本。

### 6.6 确定性解析与四态澄清状态机

`SlotResolver` 全程不调 LLM、不抛异常，把任何不确定转成结构化澄清。每个槽位落一个状态：

```
RESOLVED  → 一切正常
MISSING   → 该槽完全没给（如 condition_filter 为空数组）
AMBIGUOUS → 名字匹配到多个候选（如「城市」命中 3 个标签）→ 附候选列表让用户点选
INVALID   → 给了但非法（算子不支持、数值格式错、超过两层嵌套）
```

递归入口 `resolveNode` 按「有无 and/or 键」分派到 `resolveGroup` 或 `resolveLeaf`；`ResolveCtx` 内部类收集 `tree`（成功的节点）、`slotStates`、`clarifications`。

**批量澄清**是这里的关键体验设计：解析不会因为第一个失败就中断，而是继续解析其余槽位，最后把所有缺/歧义/非法项一次性聚合给用户（每条带最多 15 个可点候选，`CANDIDATE_LIMIT`）。对比「一次问一个」的模式，能显著减少对话轮次。

叶子解析（`resolveLeaf`）串起三道确定性校验：标签名→ID（`matchLabel`，先 label_id 精确再名称 exact 再 fuzzy）、算子归一（`normalizeOperator`）+ 类型合法（`isValidOperator`）、取值类型强转（`coerceValue`）：

```java
if (dataType == DATA_TYPE_NUMBER) {
    String normalized = v.startsWith("+") ? v.substring(1) : v;   // 剥掉 "+42"
    if (!normalized.matches("-?\\d+(\\.\\d+)?")) { rc.invalid(...); return null; }
    return normalized;                                            // 挡住 "1千"
}
```

### 6.7 算子字典与别名归一

权威算子字典共 12 个（`SemanticCatalog.ALL_OPERATORS`），与 `GroupController.getLabelConfig()`（REST `/group/config/label`）以及 `SemanticTools.get_label_operators` 工具三处对齐：

| 数据类型 | 合法算子 |
|---|---|
| 1 文本 | `eq` `ne` `contains` `not_contains` `is_null` `is_not_null` |
| 2 数值 / 3 时间 | `eq` `ne` `gt` `gte` `lt` `lte` `in` `not_in` |

`buildOperatorAliases` 维护中英符号混合别名表（`"≥"→gte`、`"超过"→gt`、`"不小于"→gte`、`"不含"→not_contains`、`"有值"→is_not_null`、`"介于"→in` …），归一时先 `trim().toLowerCase().replaceAll("\\s+","")` 再查表。这使得「消费金额超过1千」这种口语在结构层被 enum 挡住（`超过` 不在 enum 里），若模型仍写出则由归一表救回成 `gt`，最后由 `coerceValue` 把 `1千` 判 INVALID 并给出改正示例。

---

## 7. 映射层：AST → 表示层 DSL 的能力降级

AI 侧做得到递归无限嵌套，平台侧执行器只吃固定 5 层。`GroupTools.buildNestedRule` 是这条鸿沟的**唯一映射实现**：

```
AI 条件树（递归）              平台规则模型（固定层级）
──────────────────────────────────────────────────────────────
顶层数组（隐式 AND）      →   RuleExpression(logic=AND)
  ├─ leaf                 →   RuleGroup(logic=AND) → 1 个 Rule → 单 filter
  └─ group(and/or)        →   RuleGroup(logic=AND/OR) → N 个 Rule
```

三段实现各司其职：

- `buildNestedRule(List<ConditionNode>)`：每个顶层节点产出一个 `RuleGroup`，顶层恒定 `logic="AND"`。
- `toRuleGroup(ConditionNode)`：叶子 → 单规则 AND 组；分组 → 按 `normalizeLogic(logic)` 产出 AND/OR 组，且**遇到子节点不是叶子就抛 `IllegalArgumentException("暂不支持超过两层的嵌套条件")`**。
- `toRule(leaf)`：复刻前端 `convertToBackendRule` 的四重单元素嵌套，`supportOps` 填当前 op 单元素。

**约束前移**是这里最重要的工程判断：`buildNestedRule` 的异常只是最后防线，真正拦住三层嵌套的是解析期的 `SlotResolver.resolveGroup`：

```java
if (child != null && (child.has("and") || child.has("or"))) {
    rc.invalid(cpath, "暂不支持超过两层的嵌套条件（分组内不能再嵌套分组），请简化为最多两层", emptyList());
    continue;
}
```

区别在于用户体验：解析期拦截会把「请简化为两层」作为**自然语言澄清**返回给用户，在计划预览之前就完成纠偏；若拖到执行器才抛异常，用户看到的只是一条内部错误。**能在规划期表达的产品约束，不要留到执行期报错。**

旧版扁平工具 `buildRule(labelIds, operators, values, labelNames, logic)` 完整保留，与新 `buildNestedRule` 双轨共存：前者服务 ReAct 兜底路径下的 `estimate_group` / `create_group` 工具（三个平行数组 + 单一 logic），后者服务确定性槽位流水线。**不为统一而合并**，因为两条链路的输入形状来自不同的输出空间设计。

---

## 8. 端到端示例：一次圈选的四次形变

用户输入：**「建一个高价值用户人群：最近30天消费金额大于1000，且常驻城市是北京或上海」**

**① LLM 槽位输出**（enum 已注入真实标签名，`temperature=0.0`）

```json
{
  "entity": "用户ID",
  "group_name": "高价值用户",
  "condition_filter": [
    { "label": "最近30天消费金额", "operator": "大于", "values": ["1000"] },
    { "or": [
      { "label": "常驻城市", "operator": "eq", "values": ["北京"] },
      { "label": "常驻城市", "operator": "eq", "values": ["上海"] }
    ]}
  ]
}
```

**② SlotResolver 产出的 ConditionNode 树**（`大于`→`gt` 归一；标签名→真实 label_id）

```
[0] leaf  labelId=LBL_AMT_30D  op=gt         values=[1000]
[1] group logic=OR
     ├─ leaf labelId=LBL_CITY op=eq values=[北京]
     └─ leaf labelId=LBL_CITY op=eq values=[上海]
```

**③ buildNestedRule → 权威 DSL**（省略 `support_ops` 等冗余字段）

```json
{ "type": "rule",
  "expression": { "logic": "AND", "rule_groups": [
    { "logic": "AND", "rules": [ { "type": "1", "filter_expression": { "logic": "AND",
        "filter_groups": [ { "logic": "AND", "filters": [
          { "type": 1, "id": "LBL_AMT_30D", "op": "gt", "values": ["1000"] } ] } ] } } ] },
    { "logic": "OR", "rules": [
        { "type": "1", "filter_expression": { "logic": "AND", "filter_groups": [
          { "logic": "AND", "filters": [ { "type": 1, "id": "LBL_CITY", "op": "eq", "values": ["北京"] } ] } ] } },
        { "type": "1", "filter_expression": { "logic": "AND", "filter_groups": [
          { "logic": "AND", "filters": [ { "type": 1, "id": "LBL_CITY", "op": "eq", "values": ["上海"] } ] } ] } }
    ] } ] } }
```

**④ RuleToSqlTranslator 产物**（`expression` 只有一个组时会省掉最外层括号）

```sql
(SELECT DISTINCT user_id AS entity_id FROM profile_dataset_d001 WHERE amount_30d > '1000')
INTERSECT
((SELECT DISTINCT user_id AS entity_id FROM profile_dataset_d002 WHERE city = '北京')
 UNION
 (SELECT DISTINCT user_id AS entity_id FROM profile_dataset_d002 WHERE city = '上海'))
```

预估时外层包 `SELECT COUNT(DISTINCT entity_id FROM (...) )`；正式执行时 `INSERT INTO profile_group_gXXX_tmp SELECT DISTINCT entity_id FROM (...)` 再原子交换。

同时在计划预览里，`GroupWorkflowAgent.renderTree` 会把 AST 反向渲染成人话（**这是给用户核对的唯一入口，比看 JSON 重要**）：

```
最近30天消费金额 大于 1000 且 （常驻城市 等于 北京 或 常驻城市 等于 上海）
```

---

## 9. 校验体系与安全边界

DSL 的合法性由四道闸门顺序把关，每道闸门的失败代价与处理策略完全不同：

| 闸门 | 位置 | 检查内容 | 失败处理 |
|---|---|---|---|
| G1 结构层 | slot schema（模型侧 + Jackson 反序列化） | enum 合法、`additionalProperties:false`、`anyOf` 二选一 | 输出无法解析 → `repairBrackets` → 仍失败则降级 ReAct / 触发澄清 |
| G2 语义层 | `SlotResolver` 四态机 | 名称能否唯一解析、算子与类型是否匹配、取值格式、嵌套深度 | 批量澄清（带可点候选），**不进入计划生成** |
| G3 计划层 | `GroupWorkflowAgent.buildPlan` + `DeterministicExecutor` | dry-run 预估、人数为 0 告警、segments 未合并告警 | 计划照出，`warnings` 明示风险，交人类审批 |
| G4 执行层 | `RuleToSqlTranslator` / `GroupTask` | 未知算子、未知规则类型、元数据缺失、自引用、引用表不存在 | 抛异常 → 错误分类映射（不暴露原始堆栈给用户） |

权限与审计边界：

- 候选召回与所有 Service 调用都在 `AgentUserContextSupport.runAs(ctx, ...)` 内执行，「注入给模型的 enum」天然是**该用户有权看到的资源**，从源头杜绝越权 ID。
- REST 侧敏感端点显式标注 `@RequiresPermission`（如 `group:edit` / `group:delete` / `group:execute`）。
- 写意图必须经「计划预览 → 人类批准」才落地，`DeterministicExecutor` 的 GROUP_CREATE 分支在 `planId` 维度幂等（幂等键 = sha256(intent + canonical(resolvedSlots) + userId)）。

---

## 10. 设计决策记录（ADR）

**ADR-1：权威 DSL 用固定 5 层，不做通用表达式树**
- 背景：布尔树天然适合递归，`Rule` 却只能嵌到第 5 层。
- 决策：保持固定层级模型，AI 侧的递归树在映射期降级为两层。
- 理由：第 4/5 层（`RuleFilterExpression` / `RuleFilterGroup`）承担的是「同数据集谓词合并」的物理优化职责，与布尔表达力无关；把它开放成递归会让翻译器需要处理跨层混合布尔 + 跨表 JOIN 推导，收益不明确。
- 代价：`parseBackendRule` 回显有损；AI 无法表达 `(A∧B)∨(C∧D)` 之外的组合。

**ADR-2：集合运算（INTERSECT/UNION）而非 JOIN / GROUP BY HAVING**
- 备选：`SELECT id FROM ... GROUP BY id HAVING cond1 AND cond2`，或按数据集 JOIN。
- 选择集合运算：跨数据集无需推导连接键，翻译器与元数据耦合最小，正确性最容易推理。
- 代价：SQL 长度与条件数成正比；依赖 `AS entity_id` 统一输出契约。

**ADR-3：绝不让 LLM 直接生成 GroupRule JSON**
- 5 层 20 余字段的结构，模型漏一层或多写一个键就会落库脏数据。
- 改为「模型只出 AST，Java 出结构」：`ConditionNode` 是模型能力的边界，`buildNestedRule` 是确定性的边界。
- 这正是本 DSL 分层的根本动因：**DSL 的分层不是美学，是信任边界。**

**ADR-4：JSON Schema 同时作为模型约束与服务端契约**
- 单一事实源，避免 prompt 与校验代码漂移。
- 代价：schema 里混入了面向模型的 `description` 话术，需要靠 `<...>` 占位约定区分「待注入」与「已注入」。

**ADR-5：约束在解析期表达，而非执行期报错**
- 见第 7 节。产品表现是「请简化为两层」的引导，而不是 500 错误。

**ADR-6：`segments` 当前只展示不合并**
- `buildPlan` 里显式加 warning：「叠加已有人群（segments）当前版本仅展示，执行时暂不合并（后续版本支持）」。
- 决策依据：与其静默忽略用户意图（更糟），不如明确降级并告知。槽位、解析、渲染、warning 四段已全部就位，只差 `buildNestedRule` 里把 group_id 转成 `Rule(type=2)` 的最后一步。

---

## 11. 已知局限与 Roadmap

| 现状 | 影响 | 演进方向 |
|---|---|---|
| 仅支持两层嵌套（顶层 AND + 单层 OR/AND） | 无法表达 `A∧(B∨C)∧(D∨E)` 之外的形态 | schema 里把 `condition_group.items` 指向 `condition_node`（已是），同步放开 `SlotResolver` 深度判定与 `buildNestedRule`；翻译层需支持多 RuleGroup 组合 |
| `Rule.type=3/4` 执行层未实现 | 事件圈选 / 行为序列圈选只能前端配、无法跑 | 在 translator 中补 `translateEventRule`（`RuleEvent.measure` + `period` → `HAVING count()/uniqExact()`）与 `translateSequenceRule`（ClickHouse `windowFunnel`） |
| 不支持 NOT / 差集 | 「排除已购人群」只能用 `relation=not_in` 变通 | DSL 需引入 `exclude_groups`，SQL 侧 `EXCEPT`（但 `RuleFilter.op='!='` 目前的群组语义并不等价于集合差） |
| 时间窗不是 DSL 一等公民 | 「最近30天」被压成标签名的一部分（`最近30天消费金额`） | 把 `RuleTimePeriod` 从事件规则专用提升为叶子级 `time_window`，避免为每个时间窗建一个标签 |
| 数值也加引号 `> '1000'` | 依赖 CH 隐式转换，可能影响索引 | `buildCondition` 按标签数据类型决定是否加引号 |
| 手工转义非参数化 | 防护依赖转义正确性 | 迁移到 JDBC 参数绑定（需 translator 返回 SQL + params 二元组） |
| `group_rule` 列声明 `VARCHAR(500)` | 复杂规则截断风险 | 提升为 `TEXT` / `LONGTEXT` |
| `parseBackendRule` 只读首个 filter | 编辑页回显有损 | 前端交互模型升级为真正的递归编辑器 |

---

## 12. 踩坑复盘

**12.1 `group_rule` 列长度与 Gson 静默丢字段**
建表声明 `VARCHAR(500)` 而 DSL 极易超宽：5 层结构 + 每层数组，十条条件就能写到上千字符。MySQL 严格模式会报错、非严格模式**静默截断**，截断后的 JSON 反序列化直接失败，症状表现为「人群能建不能跑」。同理要警惕 `GsonTypeHandler` 的行为：Gson 对未知字段和缺失字段都宽容，模型侧新增字段而 Java 侧忘加，落库读回后该字段无声消失，不会有任何异常。因此**新增 DSL 字段必须同步改模型类**，并在集成测试里断言「写入 JSON → 读回 → 再序列化」的等价性。

**12.2 `quote()` 一刀切带来的隐式转换**
`buildCondition` 里 `eq/gt/...` 全部走 `quote(value)`，数值标签最终生成 `amount > '1000'`。ClickHouse 能把字符串常量隐式转成数值，结果正确，但在 MergeTree 上这类比较对分区裁剪与主键索引不如字面量数字友好。这是「翻译器不需要理解数据类型」这一简洁性选择付出的性能代价，标签量大时会显现。

**12.3 同一 `logic` 变量在两处复用**
`translateFilterGroup` 里同一个 `logic` 既当 WHERE 连接符又当桶间集合连接符。目前所有产出路径（前端 `convertToBackendRule`、`buildRule`、`buildNestedRule`）在这一层填的都是常量 `"AND"`，所以看不出问题。但如果未来放开第 5 层的 OR，跨数据集场景会产生「`(表A WHERE a) UNION (表B WHERE b)`」这种语义正确但**与用户直觉（同一行同时满足 a、b）不符**的结果。扩展前必须显式拆分这两个用途，或补充校验。

**12.4 `support_ops` 是只写不读的僵尸字段**
全仓搜索 `support_ops` / `supportOps` 只有 4 处命中，全在 Java 侧写入（`GroupTools` 两处填 `singletonList(op)`）与模型声明，前端与翻译器均不消费。它原本的设计意图应该是「回显时告诉前端这个标签支持哪些算子」，但前端实际是动态调 `/group/config/label` 按 `tag_data_type` 过滤算子的，两套机制并存。风险在于：新读者会以为它参与校验，甚至在扩展时误改它。建议要么接入使用、要么从 DSL 中删除。同类问题还有 `Rule.events` 上混用 `@JsonProperty` 而非 `@SerializedName`——当前靠 Jackson 全局 SNAKE_CASE 策略碰巧对齐，一旦某个链路改用裸 Gson 序列化 `Rule`，键名就会分叉成 `events`（此字段没问题）而兄弟字段 `filterExpression` 会退回驼峰，导致落库 JSON 与前端提交 JSON 结构不一致。

**12.5 AI 槽位三层嵌套的报错位置**
最初三层嵌套只在 `GroupTools.buildNestedRule` 抛 `IllegalArgumentException`，结果用户是在批准计划之后、执行阶段看到「人群创建失败：暂不支持超过两层的嵌套条件」——已经浪费了审批动作与一次 LLM 往返。修复就是把同一判定复制到 `SlotResolver.resolveGroup`（解析期 INVALID + 自然语言引导），并在 schema 的 `condition_group.description` 里提前写明「初期建议受结构开关限制为扁平/两层」，形成「提示 → 校验 → 兜底」三层。教训：**执行期异常是产品缺陷，不是工程完备。**

**12.6 `clarification_needed` 与核心槽共存的剥离时机**
若模型同时输出 `clarification_needed` 和臆测的 `condition_filter`（这在 temperature 不为 0 时很常见），早期实现会先解析条件树再判澄清，导致用户既看到澄清问题又看到一份可疑计划。现在 `clarifyEscape` 被提到每个 `resolveXxx` 分支的**第一行**，一旦 `clarification_needed` 非空立即短路返回，且 schema 的顶层 `anyOf` 也在结构层抑制共存。顺序在这里就是正确性。

**12.7 enum 注入的规模失控**
标签 enum 注入曾经把某实体下全部在线标签灌进 schema，一次 prompt 上万 token，抽取延迟翻倍并把模型输出挤到截断（表现为括号畸形）。收敛为 `LABEL_ENUM_LIMIT=30` + 按用户消息相关性召回 + `recallLabels` 内部 500 条遍历安全阀三重约束。教训：**给模型的候选集，上限本身是设计的一部分，而不是性能优化项。**
