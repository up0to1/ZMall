# AI 随心搭 Agent 自动决策工具调用改造方案

> 文档版本：v1.0
> 创建日期：2026-07-31
> 适用项目：ZMall AI 随心搭（ai-outfit）
> 改造目标：将"规则驱动的工具调用"升级为"LLM 自主决策的工具调用"，提升系统智能性与成本效率

> **实施状态（2026-12-07）**：普通和商品驱动选搭已接入独立的 `react_select_outfits`，自检使用 `react_reflect_outfits`，失败修正复用已有 `react_decision`。三个阶段共用有界工具循环、按用户/任务和场景隔离的短期工具记忆与脱敏调用轨迹。按用户确认，不设每日模型或工具调用次数上限，已移除每日计数门禁及对应配置；旧计数不影响调用。每阶段最多 3 个模型轮次、工具超时 12 秒用于结束单次任务中的失控循环，不构成每日额度。账号注销后仍禁止继续调用和重建工具记忆。试穿继续使用百炼官方推荐的替代模型 `qwen-image-3.0`，复用现有千问配置。
>
> 趋势查询可复用本任务相同场景、相同参数下的一小时内成功结果。商品库存、价格与商品详情每次重新查询。轨迹仅保存阶段、工具名、成功/失败/记忆命中及耗时，按任务最多 200 条、保留一小时。登录用户可通过 `GET /api/v1/outfit/agent/tool-traces/{task_id}` 读取自己的轨迹。
>
> 不足预算或工具故障时沿用现有候选池与业务硬约束降级，模型输出只允许选择候选池有效索引；用户明确选色、需购预算及库存校验继续由业务代码执行。
>
> 本文后续的全局服务商金额预算、跨任务工具策略学习、后台平台级工具轨迹管理及反馈大改写重新走意图 Agent 属于后续增强。这里的工具记忆用于本任务重复查询，不写入用户长期偏好。
---

## 一、当前架构分析

### 1.1 整体定位

当前 AI 随心搭是 **"规则驱动的流程编排 + 局部 LLM 决策"** 的混合架构，不是纯 Agent 驱动。

```
LangGraph 固定流程（规则驱动）：
  intent_understanding → qdrant_search → outfit_combination → reflection_check → vton → oss
        ↓                    ↓                ↓                   ↓
    IntentAgent           纯规则        自动注入hint         DecisionAgent
    (LLM决策5工具)        (无LLM)      +select_top_outfits   (LLM决策5工具)
                                       (LLM单次决策)
```

### 1.2 工具调用方式占比

| 调用方式 | 工具数 | 占比 | 特征 |
|---|---|---|---|
| 自动注入（规则触发） | 5 个 | 28% | 受熔断/超时管理，LLM 不参与决策 |
| ReAct（LLM 决策触发） | 13 个 | 72% | LLM 自主决定是否调用、用何参数 |
| 纯规则（无 LLM） | 3 个 | — | Qdrant 检索、VTON 生成、OSS 上传 |

### 1.3 真正的 Agent 行为 vs 传统流水线

**真正的 Agent 行为**（LLM 自主决策工具调用）：
- 节点1 IntentAgent（首轮）：5 个工具
- 节点3.5 DecisionAgent（reflection 失败时）：5 个工具
- feedback FeedbackAgent（note 非空时）：3 个工具

**半 Agent 行为**（LLM 决策但不能调工具）：
- 节点3 `select_top_outfits`：只能看上下文选 Top3
- 节点3.5 `reflect_outfits`：只能判 pass/fail

**传统流水线**（规则驱动）：
- 节点2 Qdrant 检索 + 库存过滤
- 节点3 笛卡尔积组合 + 自动 hint 注入
- 节点4 VTON 生成
- 节点5 OSS 上传
- LangGraph 条件边路由

### 1.4 核心问题

| 问题 | 影响 | 严重程度 |
|---|---|---|
| 路径A `fashion_trend` 每次必调海外 API | 成本高、延迟大（12s 超时） | 中 |
| `select_top_outfits` 不能调工具 | LLM 选品时无法主动查商品细节 | 中 |
| 反馈轮不走 IntentAgent | style 大改时丢失 LLM 自主决策能力 | 中 |
| 自动注入与 ReAct 工具双轨制 | 同一服务两个入口，维护成本高 | 低 |
| 节点流转完全规则驱动 | LLM 无法跳过无用节点 | 低 |

---

## 二、改造目标

### 2.1 核心目标

1. **提升智能性**：让 LLM 在更多决策点自主决定是否调用工具、用何参数
2. **降低成本**：避免无效的海外 API 调用（fashion_trend 每次必调的浪费）
3. **统一入口**：合并"自动注入"和"ReAct 工具"双轨制，降低维护成本
4. **增强选品**：让 LLM 在选 Top3 时能主动查询商品细节

### 2.2 改造原则

- **渐进式改造**：先做高收益低复杂度的改造，再做高风险改造
- **兜底保障**：每个 LLM 决策点都要有规则兜底，LLM 失败时不阻塞主流程
- **成本可控**：改造后总 LLM 调用次数不应显著增加（控制在 +20% 以内）
- **可观测**：每个 LLM 决策点都要记录决策日志，便于后续优化

---

## 三、改造方案详解

### 改造点 1：节点3 路径A `fashion_trend` 改为 LLM 决策

**优先级**：P0（最高）
**复杂度**：中
**收益**：中（省成本 + 统一决策入口）

#### 3.1.1 当前实现

```
节点3 outfit_combination 入口
  ↓ settings.fashion_trend_tool_enabled == True（规则判断）
  ↓ 必执行：get_fashion_trends(city, country, scene, style_tags)
  ↓ format_fashion_trend_hint_for_llm → extra_hints.append
  ↓ LLM select_top_outfits(extra_hints=[天气hint, 价格hint, 时尚潮流hint])
```

**问题**：每次推荐都调 AnySearch 海外 API（12s 超时），即使搭配已经足够时尚也调，浪费成本。

#### 3.1.2 改造方案

**方案 A：改为 LLM 预判 + 按需调用**（推荐）

```
节点3 outfit_combination 入口
  ↓ 先让 LLM 看候选搭配 + 用户意图，判断是否需要潮流参考
  ↓ LLM 决策：
    ├─ "需要潮流参考" → 调 fashion_trend → 注入 hint
    └─ "不需要" → 跳过，直接进入 select_top_outfits
  ↓
LLM select_top_outfits(extra_hints=[天气hint, 价格hint, 时尚潮流hint?])
```

**LLM 预判 prompt 示例**：

```python
FASHION_TREND_JUDGE_PROMPT = """
你是搭配推荐助手。请判断当前推荐场景是否需要参考时尚潮流信息。

【候选商品】
{candidates_json}

【用户意图】
{user_intent_json}

【判断标准】
- 用户明确要求"时尚/潮流/流行/当季"等关键词 → 需要
- 候选商品风格标签较少或单一 → 需要（需潮流参考丰富搭配）
- 用户只指定了具体商品/颜色，无时尚诉求 → 不需要
- 候选商品已覆盖多种风格 → 不需要

请返回 JSON：{"need_fashion_trend": true/false, "reason": "判断依据"}
"""
```

**实现位置**：`nodes.py` 第 1919 行

**改动文件**：
- `zmall-ai/ai-outfit/app/tools/nodes.py`（节点3 改造）
- `zmall-ai/shared/model_client/llm_client.py`（新增 `judge_fashion_trend_needed` 方法）

#### 3.1.3 预期收益

| 指标 | 改造前 | 改造后 |
|---|---|---|
| AnySearch API 调用次数 | 每次推荐 2 次 | 约 30% 推荐触发（省 70%） |
| 节点3 平均延迟 | +12s（API 超时上限） | +0.5s（LLM 预判）+ 按需 12s |
| 月度 API 成本 | 100% | 约 35%（省 65%） |

---

### 改造点 2：`select_top_outfits` 改为 ReAct 模式

**优先级**：P1
**复杂度**：高
**收益**：中（LLM 选品时可主动查细节）

#### 3.2.1 当前实现

`select_top_outfits` 是单次 LLM 调用，LLM 只能看上下文（candidates + extra_hints）选 Top3，不能主动调工具查询商品细节。

**问题**：LLM 看到候选商品列表（含 id/name/category/color/price/image），但无法查询商品的材质、风格标签、库存等细节，只能凭有限信息决策。

#### 3.2.2 改造方案

**方案：改造为 ReAct 循环，LLM 可调工具查细节**

```
节点3 select_top_outfits（ReAct 模式）
  ↓ LLM 看候选商品列表
  ↓ LLM 决策：
    ├─ thought: "候选1的材质不确定，需要查详情"
    │   action: "get_item_details"
    │   action_input: {"item_ids": [101, 102]}
    │   observation: "商品101: 纯棉材质, 风格=休闲..."
    │   ↓
    ├─ thought: "已掌握足够信息，选 Top3"
    │   action: "final_answer"
    │   action_input: {"outfits": [...]}
    └─ 直接 final_answer（信息足够时）
```

**可调工具**：
- `get_item_details(item_ids)` — 查询商品材质、风格标签、库存等细节
- `call_price_balance(items)` — 检查价格平衡度

**实现要点**：
- 新增 `SelectOutfitToolExecutor`（参考 `DecisionToolExecutor` 实现）
- 新增 `SELECT_OUTFIT_REACT_PROMPT`（工具列表 + 决策规则）
- `llm_client.py` 新增 `react_select_outfits` 方法（ReAct 循环）
- `nodes.py` 第 1984 行替换 `select_top_outfits` 为 `react_select_outfits`

**改动文件**：
- `zmall-ai/shared/model_client/llm_client.py`（新增 ReAct 方法）
- `zmall-ai/ai-outfit/app/tools/nodes.py`（节点3 改造）
- `zmall-ai/ai-outfit/app/tools/select_outfit_tool_executor.py`（新建）

#### 3.2.3 预期收益

| 指标 | 改造前 | 改造后 |
|---|---|---|
| LLM 选品信息量 | 候选列表（有限字段） | 候选列表 + 主动查询细节 |
| 选品准确性 | 中 | 高（LLM 可验证材质/风格匹配度） |
| LLM 调用次数 | 1 次 | 1-3 次（按需） |

#### 3.2.4 风险与兜底

- **风险**：ReAct 循环可能增加延迟（多轮 LLM 调用）
- **兜底**：max_rounds=2，超时降级为单次 `select_top_outfits`
- **成本控制**：LLM 调用次数控制在 +20% 以内

---

### 改造点 3：反馈轮走 IntentAgent

**优先级**：P1
**复杂度**：中
**收益**：中（style 大改时保留 LLM 自主决策）

#### 3.3.1 当前实现

```python
# nodes.py 第 284-287 行
if round_num == 1 and not feedback_parsed:
    # 首轮走 IntentAgent ReAct
    result = await _run_intent_agent(state)
else:
    # 反馈轮走硬编码顺序（不走 IntentAgent）
    result = await _run_intent_hardcoded(state)
```

**问题**：用户在反馈轮大幅修改风格（如从"商务"改"街头"），硬编码逻辑只做简单解析，丢失了 LLM 自主决策能力。

#### 3.3.2 改造方案

**方案：反馈轮也走 IntentAgent，但跳过已有工具**

```
反馈轮 intent_understanding
  ↓ 判断：用户反馈是否大幅修改风格？
    ├─ 是（style_tags 变化 >50%）→ 走 IntentAgent 重新理解
    │   ├─ 跳过 analyze_user_photo（已有照片档案）
    │   ├─ 跳过 get_weather_season（复用首轮 season）
    │   └─ 执行 parse_note + rewrite_query_hyde + encode_query_vector
    └─ 否（仅微调颜色/品类）→ 走硬编码（快速路径）
```

**实现要点**：
- `nodes.py` 第 284-287 行改为：`if (round_num == 1 and not feedback_parsed) or _is_major_style_change(state)`
- 新增 `_is_major_style_change(state)` 方法：比较 feedback 的 style_tags 与首轮差异
- IntentAgent prompt 增加"反馈轮模式"说明，复用已有 photo/season 数据

**改动文件**：
- `zmall-ai/ai-outfit/app/tools/nodes.py`（反馈轮路由判断）
- `zmall-ai/shared/model_client/llm_client.py`（IntentAgent prompt 增加"反馈轮模式"）

#### 3.3.3 预期收益

| 指标 | 改造前 | 改造后 |
|---|---|---|
| 反馈轮风格大改理解能力 | 低（硬编码） | 高（LLM 重新理解） |
| 反馈轮平均延迟 | 0.5s | 2s（仅 style 大改时） |
| 反馈轮用户体验 | 风格大改时推荐质量下降 | 风格大改时仍能精准推荐 |

---

### 改造点 4：节点3.5 `reflect_outfits` 改为 ReAct 模式

**优先级**：P2
**复杂度**：高
**收益**：中（LLM 自检时可主动验证）

#### 3.4.1 当前实现

`reflect_outfits` 是单次 LLM 调用，只能凭搭配信息判 pass/fail，不能主动调工具验证（如查库存、查价格平衡）。

#### 3.4.2 改造方案

**方案：reflection 改为 ReAct，LLM 可调工具验证**

```
节点3.5 reflect_outfits（ReAct 模式）
  ↓ LLM 看搭配方案
  ↓ LLM 决策：
    ├─ thought: "搭配1的价格可能不平衡，需要验证"
    │     action: "call_price_balance"
    │   action_input: {"items": [101, 102, 103]}
    │   observation: "价格平衡度=0.7, 建议..."
    │   ↓
    ├─ thought: "价格平衡，通过"
    │   action: "final_answer"
    │   action_input: {"results": [{"idx": 0, "pass": true}]}
    └─ 直接 final_answer（无需验证时）
```

**可调工具**：
- `call_price_balance(items)` — 验证价格平衡
- `call_inventory(item_ids)` — 验证库存
- `get_item_details(item_ids)` — 查询商品细节

**改动文件**：
- `zmall-ai/shared/model_client/llm_client.py`（新增 `react_reflect_outfits`）
- `zmall-ai/ai-outfit/app/tools/nodes.py`（节点3.5 改造）
- `zmall-ai/ai-outfit/app/tools/reflect_tool_executor.py`（新建）

#### 3.4.3 预期收益

| 指标 | 改造前 | 改造后 |
|---|---|---|
| 反思准确性 | 中（凭信息判断） | 高（可主动验证） |
| 反思延迟 | 1s | 1-3s（按需） |

---

### 改造点 5：统一"自动注入"与"ReAct 工具"双轨制

**优先级**：P2
**复杂度**：高
**收益**：低（降低维护成本）

#### 3.5.1 当前实现

同一底层服务有两个入口：

| 注册表工具（自动注入） | ReAct 工具（LLM 调用） | 底层服务 |
|---|---|---|
| `fashion_trend` | `search_fashion_trend` | `get_fashion_trends()` |
| `price_balance` | `call_price_balance` | `analyze_price_balance()` |
| `trending_styles` | `call_trending_styles` | `get_trending_styles()` |

**问题**：双轨制导致同一服务维护两套调用逻辑，增加维护成本。

#### 3.5.2 改造方案

**方案：统一为 ReAct 工具，自动注入改为"预加载 + LLM 决策"**

```
原自动注入：
  节点3 入口 → 规则调用 fashion_trend → 注入 hint

改为预加载 + LLM 决策：
  节点3 入口 → 预加载 fashion_trend 数据到 state（不注入 hint）
  ↓ LLM select_top_outfits（ReAct 模式）
  ↓ LLM 决策：是否需要 fashion_trend 数据？
    ├─ 需要 → 从 state 取数据 → 注入 hint
    └─ 不需要 → 跳过
```

**实现要点**：
- `nodes.py` 节点3 入口：预加载数据到 state（不发 LLM）
- `select_top_outfits`（ReAct 模式）：LLM 可从 state 取预加载数据
- 删除 `tool_registry_setup.py` 中的自动注入工具注册

**改动文件**：
- `zmall-ai/ai-outfit/app/tools/nodes.py`（节点3 预加载改造）
- `zmall-ai/ai-outfit/app/tools/tool_registry_setup.py`（清理自动注入工具）
- `zmall-ai/ai-outfit/app/schemas/agent_state.py`（新增预加载字段）

#### 3.5.3 预期收益

| 指标 | 改造前 | 改造后 |
|---|---|---|
| 工具维护入口 | 2 套 | 1 套 |
| 代码重复 | 高 | 低 |

---

## 四、功能优化建议

### 4.1 优化 1：用户画像驱动的工具调用

**当前**：所有用户调用相同工具集
**优化**：根据用户画像（性别/年龄/历史偏好）动态调整工具调用

```
用户画像：
  - 性别：女
  - 年龄：25-30
  - 历史偏好：商务风、中性色

节点3 工具调用：
  ├─ 女性 + 商务风 → 优先调 fashion_trend（商务女性潮流）
  ├─ 男性 + 运动风 → 跳过 fashion_trend（运动风变化慢）
  └─ 中性 + 无偏好 → 按需调用
```

**实现要点**：
- `agent_state.py` 新增 `user_profile` 字段
- `select_top_outfits` prompt 注入用户画像
- LLM 根据画像决定是否调 fashion_trend

**复杂度**：中
**收益**：中（个性化工具调用，省成本）

### 4.2 优化 2：单次任务执行边界

**确认规则（2026-12-07）**：不设置每日模型和工具调用次数限制，不按当日累计次数拒绝或降级用户请求。

**实现要点**：
- 删除每日计数、每日调用门禁和部署配置项。
- 保留每阶段工具循环轮次及请求超时，使单次任务可以结束并报告失败。
- 继续记录脱敏调用轨迹，复用本任务内成功的趋势查询；价格和库存每次重新查询。
- 每次模型轮与工具执行前检查账号注销标记，工具缓存和轨迹写入仍受同一标记保护。
- 旧版本遗留的每日计数只在注销清理时兼容删除，不再参与运行决策。

此处调整的是 Agent 调用次数规则，商城既有 AI 生成额度的扣减和失败回滚仍按原业务规则执行。

### 4.3 优化 3：工具调用可观测性

**当前**：工具调用日志分散
**优化**：统一工具调用追踪 + 可视化

```
每次工具调用记录：
  - trace_id（链路 ID）
  - user_id
  - node_name（节点名）
  - tool_name（工具名）
  - trigger_type（规则/LLM 决策）
  - input_params
  - output_summary
  - latency_ms
  - success/fail
```

**实现要点**：
- 新增 `tool_trace_logger.py`
- 所有工具调用（含自动注入 + ReAct）统一记录
- 提供 `/admin/tool-traces` API 查询

**复杂度**：低
**收益**：高（便于优化和排障）

### 4.4 优化 4：动态工具注册

**当前**：工具固定 5 个
**优化**：根据场景动态注册工具

```
场景判断：
  - 有用户照片 → 注册 analyze_user_photo
  - 无用户照片 → 不注册
  - 有身体档案 → 注册 body_profile_filter
  - 海外用户 → 注册 regional_fashion_trend
  - 国内用户 → 注册 domestic_fashion_trend
```

**实现要点**：
- `tool_registry_setup.py` 改为动态注册
- IntentAgent 根据 state 动态生成工具列表

**复杂度**：中
**收益**：中（减少无效工具描述，降低 prompt token）

### 4.5 优化 5：工具调用结果缓存

**当前**：fashion_trend 有缓存（600s），其他工具无缓存
**优化**：所有工具统一缓存

```
缓存策略：
  - weather: 30 分钟（已有）
  - fashion_trend: 10 分钟（已有）
  - price_balance: 不缓存（实时性要求）
  - get_item_details: 1 小时（商品信息变化慢）
  - trending_styles: 1 小时（销量趋势变化慢）
```

**实现要点**：
- `tool_registry_setup.py` 增加 `cache_ttl` 字段
- `call_with_check` 增加缓存检查

**复杂度**：低
**收益**：中（省 API 成本）

### 4.6 优化 6：多轮对话工具记忆

**当前**：每轮推荐独立调用工具
**优化**：跨轮记忆工具调用结果

```
第1轮：
  fashion_trend 调用 → 结果存入 state.tool_memory

第2轮（反馈轮）：
  LLM 决策是否调 fashion_trend
  ├─ state.tool_memory 有且未过期 → 复用
  └─ 无或已过期 → 重新调用
```

**实现要点**：
- `agent_state.py` 新增 `tool_memory` 字段
- 工具调用前检查 memory
- 反馈轮复用首轮工具结果

**复杂度**：低
**收益**：中（反馈轮省 API 调用）

### 4.7 优化 7：工具调用优先级

**当前**：工具并行调用，无优先级
**优化**：根据用户意图动态调整优先级

```
用户意图：商务通勤
  - weather: 高优先级（温度决定厚度）
  - price_balance: 中优先级
  - fashion_trend: 低优先级（商务风变化慢）

用户意图：潮流穿搭
  - fashion_trend: 高优先级（潮流是核心）
  - weather: 中优先级
  - price_balance: 低优先级
```

**实现要点**：
- IntentAgent 输出 `tool_priority` 字段
- 节点3 按优先级串行调用（高优先级先调，低优先级按需调）

**复杂度**：中
**收益**：中（核心需求优先满足）

---

## 五、实施路线图

### 5.1 第一阶段（P0，1-2 天）

| 任务 | 改造点 | 复杂度 | 预期收益 |
|---|---|---|---|
| 节点3 路径A `fashion_trend` 改为 LLM 决策 | 改造点 1 | 中 | 省 65% API 成本 |
| 工具调用成本控制 | 优化 2 | 低 | 防止成本失控 |
| 工具调用可观测性 | 优化 3 | 低 | 便于优化排障 |

### 5.2 第二阶段（P1，3-5 天）

| 任务 | 改造点 | 复杂度 | 预期收益 |
|---|---|---|---|
| `select_top_outfits` 改为 ReAct 模式 | 改造点 2 | 高 | 选品准确性提升 |
| 反馈轮走 IntentAgent | 改造点 3 | 中 | 反馈轮体验提升 |
| 工具调用结果缓存 | 优化 5 | 低 | 省 API 成本 |
| 多轮对话工具记忆 | 优化 6 | 低 | 反馈轮省调用 |

### 5.3 第三阶段（P2，5-7 天）

| 任务 | 改造点 | 复杂度 | 预期收益 |
|---|---|---|---|
| `reflect_outfits` 改为 ReAct 模式 | 改造点 4 | 高 | 反思准确性提升 |
| 统一双轨制 | 改造点 5 | 高 | 降低维护成本 |
| 用户画像驱动 | 优化 1 | 中 | 个性化调用 |
| 动态工具注册 | 优化 4 | 中 | 减少 prompt token |
| 工具调用优先级 | 优化 7 | 中 | 核心需求优先 |

### 5.4 改造前后对比

| 指标 | 改造前 | 第一阶段后 | 第二阶段后 | 第三阶段后 |
|---|---|---|---|---|
| AnySearch API 月成本 | 100% | 35% | 35% | 30% |
| LLM 调用次数/推荐 | 3-5 次 | 3-6 次 | 4-8 次 | 5-10 次 |
| 选品准确性 | 中 | 中 | 高 | 高 |
| 反馈轮理解能力 | 低 | 低 | 高 | 高 |
| 工具维护入口 | 2 套 | 2 套 | 2 套 | 1 套 |
| 可观测性 | 低 | 高 | 高 | 高 |

---

## 六、风险评估与兜底

### 6.1 风险评估

| 风险 | 概率 | 影响 | 应对措施 |
|---|---|---|---|
| LLM 决策不稳定（同一场景不同决策） | 中 | 中 | 规则兜底 + 缓存 |
| LLM 调用次数激增 | 中 | 高 | 成本控制 + max_rounds 限制 |
| ReAct 循环卡死 | 低 | 高 | max_rounds + 超时降级 |
| 工具调用失败连锁 | 低 | 中 | 熔断 + 降级 |
| 反馈轮延迟增加 | 中 | 中 | 快速路径（style 微调走硬编码） |

### 6.2 兜底机制设计

每个 LLM 决策点必须满足：

1. **规则兜底**：LLM 决策失败时，走原硬编码逻辑
2. **超时降级**：LLM 调用超时（>3s）时，走规则路径
3. **执行边界**：单次工具循环轮次与超时处理，不设置每日调用次数上限
4. **可观测**：记录每次 LLM 决策的输入/输出/耗时

```python
# 兜底机制示例
async def call_with_llm_decision(prompt, fallback_rule_func):
    try:
        # 1. LLM 决策（带超时）
        result = await asyncio.wait_for(
            llm_client.decide(prompt),
            timeout=3.0
        )
        if result and result.get("need_tool"):
            return await call_tool(result["tool_params"])
        else:
            return None  # LLM 决策不需要
    except Exception as e:
        log.warning(f"LLM 决策失败，走规则兜底: {e}")
        # 2. 规则兜底
        return await fallback_rule_func()
```

---

## 七、附录

### 7.1 当前工具调用全景图

| 决策点 | 节点 | 工具名 | 决策方式 | 触发条件 |
|---|---|---|---|---|
| 意图理解 | 节点1 | `parse_note` | LLM (ReAct) | note 非空 |
| 意图理解 | 节点1 | `rewrite_query_hyde` | LLM (ReAct) | 场景明确 |
| 意图理解 | 节点1 | `analyze_user_photo` | LLM (ReAct) | has_photo=true |
| 意图理解 | 节点1 | `get_weather_season` | LLM (ReAct) | has_picked_items=false |
| 意图理解 | 节点1 | `encode_query_vector` | LLM (ReAct) | 必须调用 |
| Qdrant 检索 | 节点2 | `inventory` | 规则 | inventory_tool_enabled=true |
| 组合决策 | 节点3 | `weather` hint | 规则（自动注入） | state.weather_info 非空 |
| 组合决策 | 节点3 | `price_balance` | 规则（自动注入） | price_tool_enabled=true |
| 组合决策 | 节点3 | `fashion_trend` | 规则（自动注入） | fashion_trend_tool_enabled=true |
| 组合决策 | 节点3 | `trending_styles` | 规则（自动注入） | trend_tool_enabled=true（默认关） |
| 组合决策 | 节点3 | `select_top_outfits` | LLM 单次 | 总是调用 |
| 反思自检 | 节点3.5 | `reflect_outfits` | LLM 单次 | 总是调用 |
| 反思补救 | 节点3.5 | `re_search` | LLM (ReAct) | reflection 失败 |
| 反思补救 | 节点3.5 | `get_item_details` | LLM (ReAct) | reflection 失败 |
| 反思补救 | 节点3.5 | `call_price_balance` | LLM (ReAct) | reflection 失败 |
| 反思补救 | 节点3.5 | `call_trending_styles` | LLM (ReAct) | reflection 失败 |
| 反思补救 | 节点3.5 | `search_fashion_trend` | LLM (ReAct) | reflection 失败 |
| 反馈处理 | feedback | `update_user_preference` | LLM (ReAct) | note 非空 |
| 反馈处理 | feedback | `get_item_details` | LLM (ReAct) | note 非空 |
| 反馈处理 | feedback | `search_items` | LLM (ReAct) | note 非空 |

### 7.2 改造后工具调用全景图（目标）

| 决策点 | 节点 | 工具名 | 决策方式 | 改造说明 |
|---|---|---|---|---|
| 意图理解 | 节点1 | （5 个工具） | LLM (ReAct) | 不变 |
| Qdrant 检索 | 节点2 | `inventory` | 规则 | 不变（在 LLM 决策前执行） |
| 组合决策 | 节点3 | `weather` hint | 规则（预加载） | 改为预加载 + LLM 按需取用 |
| 组合决策 | 节点3 | `price_balance` | LLM 决策 | **改造点 1**：LLM 决定是否调 |
| 组合决策 | 节点3 | `fashion_trend` | LLM 决策 | **改造点 1**：LLM 决定是否调 |
| 组合决策 | 节点3 | `select_top_outfits` | LLM (ReAct) | **改造点 2**：可调工具查细节 |
| 反思自检 | 节点3.5 | `reflect_outfits` | LLM (ReAct) | **改造点 4**：可调工具验证 |
| 反思补救 | 节点3.5 | （5 个工具） | LLM (ReAct) | 不变 |
| 反馈处理 | feedback | （3 个工具） | LLM (ReAct) | 不变 |

### 7.3 关键文件清单

| 文件 | 改造点 | 改动类型 |
|---|---|---|
| `zmall-ai/ai-outfit/app/tools/nodes.py` | 1, 2, 3, 4, 5 | 修改 |
| `zmall-ai/shared/model_client/llm_client.py` | 1, 2, 3, 4 | 修改 |
| `zmall-ai/ai-outfit/app/tools/tool_registry_setup.py` | 5 | 修改 |
| `zmall-ai/ai-outfit/app/schemas/agent_state.py` | 5 | 修改 |
| `zmall-ai/ai-outfit/app/tools/select_outfit_tool_executor.py` | 2 | 新建 |
| `zmall-ai/ai-outfit/app/tools/reflect_tool_executor.py` | 4 | 新建 |
| `zmall-ai/ai-outfit/app/tools/tool_trace_logger.py` | 优化 3 | 新建 |
| `zmall-ai/ai-outfit/app/core/config.py` | 优化 2 | 修改 |

---

## 八、总结

本方案将 AI 随心搭从"规则驱动的工具调用"升级为"LLM 自主决策的工具调用"，核心收益：

1. **成本优化**：AnySearch API 调用省 65%（改造点 1）
2. **智能性提升**：LLM 可在选品/反思时主动调工具（改造点 2、4）
3. **体验优化**：反馈轮风格大改时仍能精准推荐（改造点 3）
4. **维护性提升**：统一双轨制（改造点 5）
5. **可观测性**：统一工具调用追踪（优化 3）

建议按"第一阶段 → 第二阶段 → 第三阶段"渐进式实施，每个阶段完成后评估效果再决定是否进入下一阶段。


## 2026-12-07 定向验收

- Docker 无网络环境中，新增工具治理、结果校验与超时降级 11 项、已有需购预算 6 项均通过。
- 运行中随心搭使用已配置千问完成独立选搭和反思请求。真实 Redis 观测到趋势结果记忆命中，连续原子预算预留达到上限后拒绝新调用。合成用户的工具测试键已清理。
- 真实模型第一轮说明曾把分误读为元，补充价格单位指令后仍由业务金额校验承担硬约束。页面真实生成与账户鉴权集成由本轮总验收记录补充。


### 本轮全链路耗时修正

真实生成暴露了原有 60 秒推理窗口与多个独立工具循环的冲突。三个阶段最后一轮现在强制输出终答；千问增强循环关闭额外思考并限制输出长度。选搭与反思分别受 22 秒整体上限约束，外层推理窗口为 120 秒，虚拟试穿仍沿用单独的按品类估计上限。自检服务失败会留下失败轨迹并保留已通过硬条件过滤的候选，技术故障不会再被解释为三套搭配全部质量不合格并额外调用修正 Agent。

补丁在真实千问请求中测得八套候选选出三套用时 5.08 秒，三套自检用时 6.2 秒。最后轮强制终答和技术故障保留候选由两项新增回归覆盖。


### 退役换装模型的兼容处理

本轮真实调用发现 `aitryon-plus` 返回模型不存在。根据阿里云图像生成与编辑 API 的现行契约，将默认换装客户端切换至 `qwen-image-3.0`，复用现有千问凭据。人物与最多两件服饰按批次发送，多于两件的服饰串行编辑；所有批次成功且返回有效图片才算生成成功。普通与商品驱动模式中的 PIL 拼贴、人物原图或商品原图不再充当成功换装结果，模型失败返回任务失败并沿用现有额度回滚。

官方参考为 https://help.aliyun.com/zh/model-studio/qwen-image-generation-and-editing-api-reference 。使用官方公开示例图片 URL 的同步图像编辑真实请求返回 HTTP 200，耗时 10.4 秒。本机照片的外发测试受到自动审批限制，需用户确认后再继续。适配器及实际节点入口另有十二项离线回归，覆盖每次最多三图、部分失败、无效图片与缺失输入。


### 接口限流与结果可用性

图像编辑请求使用进程内共享串行通道，防止三套搭配并行提交触发模型瞬时限流。只对明确返回 429 的拒绝做最多三次尝试，遵守不超过 30 秒的 Retry-After，网络超时和 5xx 均不自动重放。价格工具现在将验证后的商品对象数组传给本地价格分析函数，避免此前数值数组与对象数组契约不符导致的工具熔断。

生成图存在而存储暂不可用时，可沿用实际生成字节的内联图片。没有真实生成图的候选会标记失败。全部候选均不可查看时，上传节点返回失败状态，成功处理器也会拒绝确认额度，后续按任务失败处理回滚。

## 2026-12-07 模型接入与运行验收

复用了 ZMall 本机保存的千问配置。容器内文本模型与 text-embedding-v4 请求均返回 200，向量输出为 1024 维。重新索引 222 件在售服装，编码与写入成功 222 件。

独立选搭、反思和修正使用有界循环。为给多阶段留出时间，推荐推理的总窗口为 120 秒，每个增强阶段最多 22 秒；最后一轮要求返回最终结果。工具参数会先检查结构，价格分析按商品对象传递并明确使用分作为单位。模型或工具服务异常保留失败轨迹并沿用业务硬约束。

旧 aitryon-plus 真实请求返回 Model not exist，官方也已发布其下线公告。试穿默认接入 qwen-image-3.0 同步多图编辑接口，每次使用人物图与最多两张服饰图，后续单品链式处理。图像请求串行执行，429 按 Retry-After 有界重试，网络和服务端错误直接报告失败。生成失败的套装显示失败占位；全部失败走额度回滚。真实生成图片可通过本地上传目录保存。

官方公开样图编辑请求返回 200。模型适配的本机图片验证已取得用户对系统模特和商品图外发的明确授权。凭据留在 Git 忽略的本机运行配置中。

[模型下线公告](https://www.aliyun.com/notice/118434) · [千问图像生成与编辑接口](https://help.aliyun.com/zh/model-studio/qwen-image-generation-and-editing-api-reference)


### 反馈完整生成与注销擦除

反馈两个入口共用“候选重算 → 实际图像生成”的明确分流，推理最多 120 秒，换装阶段使用按品类估计的独立上限。推荐检查点恢复不会让反馈仅返回无图片的候选。任务版本和商品驱动主商品信息均透传。

账号注销同时分批清理 `ai:tools:{user}:*` 与 `ai:tools:budget:{user}:*`。工具缓存读取、预算登记、轨迹及缓存写入检查已有注销标记，避免在途工具恢复被删除的数据。精确用户前缀确保账号 42 的删除不会匹配账号 420；回归包含相邻账号保留、幂等删除和超过一批的清理。


### 采纳加购的幂等补偿

采纳事实与购物车完成状态分开核验。首次入库由 Java 根据本人已保存的采纳记录写入购物车，Python 再以同一记录 ID 通过内部幂等入口确认。重复采纳同一 task/index 的 cart 请求时，读取本人已采纳记录并重试同一幂等入口；无法确认购物车时返回可重试错误。已有记忆回执先于 Java 提交的情况，可利用本人的待采纳记录重试该 task/index 入库，不创建另一套搭配，也不传任意商品列表给购物车内部接口。

### 本机真实闭环验收结果

在本机 zmall 使用独立合成账号完成浏览器联调。正常生成得到三套真实试穿图，三张图片均保存到本地上传目录并写入搭配记录。反馈轮重新执行推荐与出图，三套新图同样成功。采纳后衣橱、历史记录和长期记忆同步完成。

同一条采纳记录的加购补偿产生三行购物车；模拟服务端成功后丢失响应，刷新页面仍能确认同步成功。随后重复两次采纳请求，商品数量保持不变。主动移除一件后再次重试，已移除条目保持删除。本轮最新生成扣 17 credits，反馈扣 5 credits，从开始时的 33 点变为 11 点；采纳重试后仍为 11 点。失败反馈轮的 5 点预扣也已验证自动退回。

购物车新增同一用户、同一搭配记录唯一的持久收据，schema v5 已在本机登记。记忆同步与购物车同步分别记录；加购未确认时页面显示待同步并保留同记录重试入口。

后端定向组合回归 50 项、部署与资料恢复回归 25 项、购物车和商品权限 Java 回归 9 项、登录注册与搭配浏览器回归 32 项通过。发布副本的购物车、商品服务均由公开源码及默认配置成功构建，迁移清单离线核验无问题。历史 113 个孤立 SKU 和 31 个缺失图片路径仍需原始归属及素材，详见商品资料盘点。

### 2026-12-07 调用规则调整与部署复验

用户确认不设置每日调用次数限制。已删除 Redis 日计数预占、对应 Settings 字段及部署参数传递，保留账号注销检查、单次工具循环边界、脱敏轨迹和任务缓存。旧版本遗留日计数不再影响模型轮和工具执行，注销清理仍兼容删除这些旧键。

试穿模型经再次核对后，由用户确认继续使用 `qwen-image-3.0`，保留现有千问凭据与人物、服饰多图编辑适配。原 `aitryon-plus` 已列入 [2026-10-10 下线公告](https://www.aliyun.com/notice/118434)，公告推荐替代为 `qwen-image-3.0`；接口契约见 [千问图像生成与编辑 API](https://help.aliyun.com/zh/model-studio/qwen-image-generation-and-editing-api-reference)。独立的 Aidge AiTryOn Plus 未接入本轮部署。

定向后端回归 28 项、部署配置回归 20 项通过。本机 `zmall-ai-outfit-1` 已重启加载修改；真实 Redis 下连续 301 次门禁检查及工具委派通过，预置的旧日计数保持不变，轨迹仍最多保留 200 条，临时验证键已清理。工具执行器使用本地测试实现，这 301 次验证没有触发云端模型计费，也没有修改钱包与生成额度。两个 AI 服务的 `/ready` 均返回 200，运行配置中的试穿模型仍为 `qwen-image-3.0`。本轮没有重新执行真实图片生成。
