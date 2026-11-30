# AI 随心搭 Agent 自动决策工具调用改造方案

> 文档版本：v1.0
> 创建日期：2026-07-31
> 适用项目：ZMall AI 随心搭（ai-outfit）
> 改造目标：将"规则驱动的工具调用"升级为"LLM 自主决策的工具调用"，提升系统智能性与成本效率

> **状态说明（2026-08-06）**：本文为**前瞻性改造方案，文中所列改造点均未实施**。以下项均未实现：
> `judge_fashion_trend_needed`（改造点 1）、`react_select_outfits`（改造点 2）、`_is_major_style_change` / 反馈轮走 IntentAgent（改造点 3）、`react_reflect_outfits`（改造点 4）、`FASHION_TREND_JUDGE_PROMPT`、
> `select_outfit_tool_executor.py` / `reflect_tool_executor.py`（新建文件）、`tool_trace_logger.py` / `/admin/tool-traces` / `daily_budget` / `tool_memory`（优化项）。
> 当前代码仍为"规则驱动 + 局部 LLM 决策"（已实现：`react_decision` / `decision_tool_executor.py`），本文档仅为后续实施参考。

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

### 4.2 优化 2：工具调用成本控制

**当前**：无成本控制机制
**优化**：每日 API 调用预算 + 超限降级

```
每日预算：
  - AnySearch API: 100 次/天
  - LLM 调用: 1000 次/天

超限降级：
  - AnySearch 超限 → 关闭 fashion_trend，LLM 纯推理
  - LLM 超限 → 降级为硬编码流程
```

**实现要点**：
- `config.py` 新增 `daily_budget` 配置
- Redis 记录每日调用计数
- `call_with_check` 增加预算检查

**复杂度**：低
**收益**：高（防止成本失控）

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
3. **成本控制**：每日 LLM 调用预算，超限降级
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
