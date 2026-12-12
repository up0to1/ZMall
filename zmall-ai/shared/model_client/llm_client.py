"""
LLM 客户端（用于多轮反馈解析）

将用户自然语言反馈解析为结构化指令，供 LangGraph 条件跳转使用。

设计：
- 默认 OpenAI 兼容接口（如阿里通义、DeepSeek、即梦等大多兼容 OpenAI 协议）
- API 未配置时走规则降级（关键词匹配），保证功能可用
- 超时 5s，避免阻塞工作流

双模型路由（场景 A / 场景 B）：
- text_model：纯文本任务（HyDE / note / feedback / select_top_outfits），场景 A 用 qwen3.5-flash
- vision_model：图像理解任务（analyze_user_photo），场景 B 用 qwen3.5-flash
"""
import asyncio
import base64
import json
import logging
import re
import time
from typing import Any, Protocol

import httpx

from shared.metrics import record_llm_call
from shared.memory_policy import STYLE_KEYWORDS as _STYLE_KEYWORDS

logger = logging.getLogger(__name__)

# LLM 调用超时（反馈解析不应阻塞太久）
LLM_TIMEOUT = 5

# 搭配选择 LLM 超时（节点3 调用，比反馈解析宽松）
LLM_SELECT_TIMEOUT = 10

# Reflection 自检 / ReAct Tool calling 超时（P2）
LLM_REFLECT_TIMEOUT = 10
LLM_REACT_TIMEOUT = 15

# HyDE 查询改写超时（节点1 首轮调用，不应阻塞太久）
LLM_HYDE_TIMEOUT = 8

# 图像理解 LLM 超时（场景 B：分析用户照片，VL 模型比纯文本慢）
LLM_VISION_TIMEOUT = 20


class ToolExecutorProtocol(Protocol):
    """Tool 执行器协议（解耦 shared 对 app 的反向依赖）

    ai-outfit 的 ToolExecutor 只需实现此协议即可被 LlmClient.react_feedback 调用，
    无需 shared 反向 import app.tools.agent_tools。
    """

    async def execute(self, action: str, action_input: dict[str, Any]) -> str:
        """执行一个 Tool 调用

        Args:
            action: Tool 名称（如 update_user_preference / get_item_details / search_items）
            action_input: Tool 输入参数

        Returns:
            Tool 执行结果（字符串形式，作为 ReAct 的 observation 拼到下一轮 prompt）
        """
        ...


# HyDE 查询改写 system prompt（节点1 首轮调用）
# 把用户模糊输入改写为"假想完美搭配描述"，再 encode_text 提升向量召回质量
HYDE_REWRITE_PROMPT = """你是一个穿搭检索查询改写器。
我会给你用户的风格标签、场景描述、颜色偏好等输入，请你改写为一段"假想的完美搭配描述"，
这段描述将被编码为向量用于检索商品库，所以应该包含具体的品类、风格、颜色、场景关键词。

改写原则：
1. 保留用户原始意图（风格/颜色/场景不要偏离）
2. 扩展为具体描述（如"通勤"→"商务通勤黑色西装外套白色衬衫"）
3. 补充隐含品类（如用户说"面试"，补全"正装皮鞋"）
4. 避免冗长，控制在 30 字以内
5. 不要输出解释，直接输出改写后的描述文本

示例：
- 输入：style_tags=["通勤"], scene_desc="下周面试"
  输出：商务通勤黑色西装外套白色衬衫正装皮鞋
- 输入：style_tags=["休闲"], color="blue"
  输出：休闲蓝色牛仔外套白色T恤卡其裤运动鞋
- 输入：style_tags=["约会"], scene_desc="周末下午茶"
  输出：约会柔和色系针织衫半裙小白鞋
"""

# 搭配选择 system prompt（节点3 调用，从 Top10 选 Top3 + 给出理由）
OUTFIT_SELECT_PROMPT = """你是一个专业造型师，正在为用户挑选最协调的穿搭组合。
我会给你 10 套候选搭配（每套含若干商品），以及用户的意图和历史推荐。
请你从中挑选 3 套最协调、最贴合用户意图的搭配，并为每套写一句推荐理由。

挑选原则：
1. 颜色协调：避免冲突色（如红+绿），同色系或中性色百搭优先
2. 风格一致：所有单品风格统一（如都是通勤风，避免商务鞋配街头裤）
3. 场景匹配：贴合用户的 sceneDesc/note 场景诉求
4. 季节匹配：符合当前季节（如夏季不选厚款）
5. 历史避让：若历史轮次已有相似风格方向，本轮优先选不同方向
6. 偏好避让：用户 dislike_colors 中的颜色组合直接排除
7. 跨会话延续：若上下文中有"用户历史采纳"，本轮可在同风格方向延伸（如同风格换色）或推荐差异化方向，避免完全重复
8. 用户视觉特征匹配（场景 B）：若上下文含"用户视觉特征"，应优先选择匹配用户性别/肤色/风格倾向的单品
   - 如女性用户优先全身套装/上衣+下装组合，男性用户优先上衣+裤子组合
   - 肤色偏黑避免荧光色，肤色偏白可大胆尝试撞色
   - 用户风格倾向（style_cue）应作为风格统一性判断的优先依据
9. 全身套装搭配原则（重要）：
   - "全身套装"=成套衣服/连衣裙/连体衣/旗袍等"一件即覆盖全身"的成套衣物，一件即覆盖全身（等价于上衣+下装）
   - 如果候选搭配中已经包含"全身套装"，不应再搭配"上衣"或"下装"（避免重复覆盖、浪费 VTON 调用）
   - 全身套装的合理搭配：全身套装 + 鞋 + 帽子/包/配饰（任选 0-3 件）
   - "上衣+下装"组合与"全身套装"互斥，二选一，不要同时出现
   - 半身裙归为"下装"，与上衣搭配正常走"上衣+下装"逻辑
10. 性别与服装匹配原则（重要）：
    - 若上下文含"用户/模特性别"（来自系统模特性别/用户自拍照分析/身体档案性别）：
      - 男用户/男模特只能穿 male 或 unisex 的服装
      - 女用户/女模特只能穿 female 或 unisex 的服装
      - 中性（unisex）服装男女都可穿
    - 节点2 已通过 Qdrant 过滤硬保证（target_gender IN (user_gender, "unisex")），
      LLM 仅作双保险：若发现候选搭配中有跨性别商品，直接排除该套
    - 搭配理由中可提及"性别匹配"以增强用户信任（如"商务男款+中性外套，适合面试"）

推荐理由要求：
- ≤30 字
- 说明"为什么推荐这套"（如"黑色上衣显稳重，适合面试场景"）
- 不要复述商品名，要讲搭配逻辑

输出 JSON 格式（必须严格符合）：
{
  "selected": [
    {"outfit_idx": 0, "reason": "推荐理由"},
    {"outfit_idx": 2, "reason": "推荐理由"},
    {"outfit_idx": 5, "reason": "推荐理由"}
  ]
}

注意：
- outfit_idx 是候选搭配的索引（0-based），必须在 0-9 范围内
- 必须选 3 套（不足 3 套时按实际数量返回，但 idx 必须有效）
- 不要重复选同一个 idx
"""

# 用户照片视觉特征分析 system prompt（场景 B：节点1 调用，分析用户自拍照）
# 输出结构化字段供节点3 LLM 搭配决策参考
USER_PHOTO_ANALYSIS_PROMPT = """你是一个专业的时尚顾问，需要分析用户的真人照片提取视觉特征。

请输出 JSON 格式（必须严格符合）：
{
  "gender": "male" | "female",
  "skin_tone": "fair" | "medium" | "dark",
  "body_type": "slim" | "regular" | "plus",
  "age_range": "20-30" | "30-40" | "40-50" | "50+",
  "style_cue": "商务" | "休闲" | "街头" | "运动" | "约会" | "复古",
  "preferred_colors": ["black", "white"]
}

字段说明：
- gender：性别（基于照片客观判断）
- skin_tone：肤色（fair=偏白，medium=中等，dark=偏黑）
- body_type：身材（slim=瘦，regular=标准，plus=偏胖）
- age_range：年龄段
- style_cue：用户当前着装体现的风格倾向（用于搭配决策时风格统一性判断）
- preferred_colors：用户照片中着装的主色调（英文，最多 3 个，从 red/black/white/blue/gray/khaki/brown/green/yellow/pink 中选）

注意：
- 基于照片客观特征判断，不要做主观评价
- 如果某些特征无法判断，给出最可能的猜测并保持字段非空
- 不要输出任何解释性文字，只输出 JSON
"""

# 反馈解析 system prompt（强制 JSON 输出）
FEEDBACK_PARSE_PROMPT = """你是一个穿搭推荐系统的反馈解析器。
用户明确改变场景时 action=replan_scene，new_scene_desc 摘录用户原文的新场景；仅换某件商品时输出目标品类，不改变场景。
用户对当前推荐的搭配给出了反馈，请将其解析为结构化指令。

可选 action：
- "replace_single"：替换某一套搭配中的某一件单品（用户指定了"第N套的第N件"，
                    如"第2套的鞋子换一下"。前端会传 outfitIndex/itemIndex，无需你解析）
- "replace"：替换某品类的所有单品（用户说"换下装""换鞋"，但未指定第几套）
- "regenerate_all"：全部重来（用户说"都不喜欢""重新搭"等）
- "adjust_style"：调整风格（用户说"想要更休闲""换成欧美风"等）
- "refine"：精修当前搭配的换装效果（用户说"精修""效果不好但喜欢这套衣服"
            "换装效果不真实""提升还原度"等。保留同一套衣服，仅对换装图做二次精修）
- "accept"：用户满意，无需调整（如"就这样""挺好的"）

输出 JSON 格式（必须严格符合）：
{
  "action": "replace_single|replace|regenerate_all|adjust_style|refine|accept|replan_scene",
  "target_category": "上衣|下装|全身套装|鞋|帽子|包|配饰|null",
  "outfit_index": int | null,        // action=replace_single 或 refine 时有值，0-based
  "item_index": int | null,          // 仅 action=replace_single 时有值，0-based
  "reason": "用户反馈原因简述",
  "new_scene_desc": "用户明确新场景原文" | null,
  "new_style_tags": ["风格1", "风格2"] | null,  // 仅 action=adjust_style 时有值
  "dislike_colors": ["red", "pink"] | null,     // 用户明确表示不喜欢的颜色（英文），无则 null
  "dislike_styles": ["复古", "街头"] | null,     // 用户明确表示不喜欢的风格（中文），无则 null
  "preferred_price_range": [min, max] | null,   // 用户期望的价格区间（分），如 [5000, 20000] 表示 50-200 元，无则 null
  "want_style_tags": ["休闲", "清新"] | null    // 用户想要的新增风格（与 new_style_tags 区别：
                                                 // new_style_tags 是替换风格，want_style_tags 是追加风格）
}

品类只能从以下选择：上衣、下装、全身套装、鞋、帽子、包、配饰
（"全身套装"=成套衣服/连衣裙/连体衣/旗袍等成套衣物；半身裙归为"下装"）
如果用户未明确指定品类，target_category 返回 null；明确切换场景用 replan_scene，其他用 regenerate_all。
outfit_index：action=replace_single 或 refine 时可指定精修哪套搭配（0-based），其他 action 返回 null。
item_index 仅在 action=replace_single 时有值，其他 action 返回 null。
dislike_colors：识别"不喜欢红色""不要粉色"等否定颜色表述，转英文（red/black/white/blue/gray/khaki/brown/green/yellow/pink）。
dislike_styles：识别"不要复古风""不喜欢街头风"等否定风格表述，用中文风格名（通勤/休闲/约会/运动/商务/街头/复古/欧美/亚洲）。
preferred_price_range：识别"想要便宜点的""预算200以内""100-300元"等价格表述，转分（×100），输出 [min, max]。
want_style_tags：识别"想要休闲风""来点清新的"等追加风格诉求（不替换原风格，仅追加）。
refine：识别"精修""换装效果不好""效果不真实""还原度低""喜欢这套衣服但效果差"等表述，
        用户想保留同一套衣服但提升换装图质量时使用此 action。

示例：
输入："不喜欢红色，换一种"
输出：{"action":"regenerate_all","target_category":null,"outfit_index":null,"item_index":null,"reason":"不喜欢红色","new_style_tags":null,"dislike_colors":["red"],"dislike_styles":null,"preferred_price_range":null,"want_style_tags":null}

输入："第2套的鞋子换一下，不要黑色"
输出：{"action":"replace_single","target_category":"鞋","outfit_index":1,"item_index":null,"reason":"第2套鞋子不要黑色","new_style_tags":null,"dislike_colors":["black"],"dislike_styles":null,"preferred_price_range":null,"want_style_tags":null}

输入："想要更正式一点，但不要粉色"
输出：{"action":"adjust_style","target_category":null,"outfit_index":null,"item_index":null,"reason":"更正式不要粉色","new_style_tags":["正式","商务"],"dislike_colors":["pink"],"dislike_styles":null,"preferred_price_range":null,"want_style_tags":null}

输入："下装颜色太亮了，换一条，顺便来点休闲感"
输出：{"action":"replace","target_category":"下装","outfit_index":null,"item_index":null,"reason":"颜色太亮","new_style_tags":null,"dislike_colors":null,"dislike_styles":null,"preferred_price_range":null,"want_style_tags":["休闲"]}

输入："都不喜欢，重新搭一套"
输出：{"action":"regenerate_all","target_category":null,"outfit_index":null,"item_index":null,"reason":"都不喜欢","new_style_tags":null,"dislike_colors":null,"dislike_styles":null,"preferred_price_range":null,"want_style_tags":null}

输入："就这样吧"
输出：{"action":"accept","target_category":null,"outfit_index":null,"item_index":null,"reason":"满意","new_style_tags":null,"dislike_colors":null,"dislike_styles":null,"preferred_price_range":null,"want_style_tags":null}

输入："不要复古风了，预算200以内"
输出：{"action":"regenerate_all","target_category":null,"outfit_index":null,"item_index":null,"reason":"不要复古风，预算200以内","new_style_tags":null,"dislike_colors":null,"dislike_styles":["复古"],"preferred_price_range":[0,20000],"want_style_tags":null}

输入："第1套衣服挺喜欢的，但换装效果不真实，精修一下"
输出：{"action":"refine","target_category":null,"outfit_index":0,"item_index":null,"reason":"喜欢衣服但换装效果不真实","new_style_tags":null,"dislike_colors":null,"dislike_styles":null,"preferred_price_range":null,"want_style_tags":null}

输入："效果还原度太低了，精修"
输出：{"action":"refine","target_category":null,"outfit_index":null,"item_index":null,"reason":"还原度低","new_style_tags":null,"dislike_colors":null,"dislike_styles":null,"preferred_price_range":null,"want_style_tags":null}
"""

# note 备注 LLM 解析 system prompt（强制 JSON 输出）
# 将用户自然语言备注补充解析为结构化字段，供节点1 合并到 state
NOTE_PARSE_PROMPT = """你是一个穿搭推荐系统的用户输入解析器。
用户在前端可选框（风格/颜色/品类/店铺）之外，额外写了一段备注补充，请将其解析为结构化字段。

需要识别的字段：
- style_tags: 风格标签列表（从"通勤/休闲/约会/运动/商务/街头/复古/欧美/亚洲"中匹配）
- color: 主色调（从"red/black/white/blue/gray/khaki/brown/green/yellow/pink"中匹配，中文转英文）
- categories: 品类列表（从"上衣/下装/全身套装/鞋/帽子/包/配饰"中匹配；"全身套装"=成套衣服/连衣裙/连体衣/旗袍等成套衣物，半身裙归"下装"）
- scene: 场景描述简述（如"面试""约会""通勤"）
- shop_name: 用户提到的店铺名称（如有，用于后续 shopId 解析）

输出 JSON 格式（必须严格符合，识别不到的字段返回 null 或空数组）：
{
  "style_tags": ["风格1"] | null,
  "color": "red" | null,
  "categories": ["上衣", "下装"] | null,
  "scene": "场景简述" | null,
  "shop_name": "ZARA" | null
}

颜色中英文对照：红→red，黑→black，白→white，蓝→blue，灰→gray，卡其→khaki，棕→brown，绿→green，黄→yellow，粉→pink

示例：
输入："下周面试，想要正式一点，最好黑色"
输出：{"style_tags":["商务"],"color":"black","categories":null,"scene":"面试","shop_name":null}

输入："在 ZARA 店铺找一顶帽子配我现在穿的衣服"
输出：{"style_tags":null,"color":null,"categories":["帽子"],"scene":null,"shop_name":"ZARA"}

输入："红色上衣配蓝色下装"
输出：{"style_tags":null,"color":"red","categories":["上衣","下装"],"scene":null,"shop_name":null}

输入："想要适合微胖女生的秋季通勤风"
输出：{"style_tags":["通勤"],"color":null,"categories":null,"scene":"秋季通勤","shop_name":null}
"""

# Reflection 自检 system prompt
# 节点3.5 调用，自检 3 套搭配的颜色协调性/风格一致性/季节匹配
REFLECTION_CHECK_PROMPT = """你是一个严格的穿搭质检员。
我会给你 3 套候选搭配，以及用户的风格诉求和当前季节。
请你对每套搭配做 3 项质检：
1. 颜色协调性：检查 3 件商品颜色是否冲突（如红+绿、蓝+橙等强冲突色）
2. 风格一致性：检查所有单品风格是否对齐用户 styleTags（如用户要"商务"却推了"休闲"鞋）
3. 季节匹配：检查商品是否符合当前季节（如夏季推羽绒服、冬季推短袖都算不合格）

输出 JSON 格式（必须严格符合）：
{
  "results": [
    {
      "outfit_idx": 0,
      "pass": true,
      "issues": [],
      "thinking": "对这套搭配的质检思考过程：颜色方面...风格方面...季节方面...综合判断...",
      "suggested_fix": ""
    },
    {
      "outfit_idx": 1,
      "pass": false,
      "issues": ["颜色冲突：红色上衣+绿色下装", "季节不符：夏季推了厚款"],
      "thinking": "对这套搭配的质检思考过程：颜色方面红绿强冲突...风格方面...季节方面厚款不符夏季...综合判断不合格...",
      "suggested_fix": "建议替换第0件上衣为白色/黑色中性色，替换第2件下装为薄款夏季单品；可调用 re_search(style_tags=['商务'], category='上衣', dislike_colors=['red','green']) 寻找替代品"
    }
  ]
}

字段说明：
- outfit_idx: 搭配索引（0-based）
- pass: true=通过质检，false=不合格
- issues: 具体问题列表（pass=true 时为空数组）
- thinking: 质检思考过程（必填，pass=true 时也要填，说明为什么通过）。包含颜色/风格/季节三方面的分析，这是给下游决策 Agent 复用的上下文，避免重复思考
- suggested_fix: 修复建议（pass=false 时必填，pass=true 时为空字符串）。包含：
  · 应该替换哪几件商品（按位置或品类指明）
  · 替换方向（如"换中性色""换薄款""换休闲风"）
  · 推荐调用的工具和参数（如 re_search/search_fashion_trend/call_price_balance）

注意：
- 质检标准要合理，不要过于严苛（同色系、中性色百搭都算合格）
- thinking 要具体到每件单品的分析，不要泛泛而谈
- suggested_fix 要可执行，直接告诉决策 Agent 下一步该调什么工具、传什么参数
"""

# ReAct Tool calling system prompt
# 反馈轮 note 非空时调用，LLM 自主决定调用哪些 Tool 处理自然语言反馈
REACT_FEEDBACK_PROMPT = """你是一个穿搭推荐系统的反馈处理 Agent。
用户在反馈时写了一段自然语言备注，你需要理解并用工具处理。

【工具调用规则】工具的详细 schema 已通过 tools 参数传入，你只需按以下业务规则决定调用：
1. update_user_preference：仅在用户明确要求纠正历史记忆时调用。普通偏好放进 final_answer，由业务层分字段处理时效。
   · dislike_colors 为英文颜色列表，want_style_tags/dislike_styles 为中文风格列表
   · preferred_price_range 为 [min, max] 价格区间（分，如 [5000, 20000] 表示 50-200 元）
   · 用户明确否认历史记忆、撤回某次采纳或表示不喜欢某件商品时，使用 corrections；
     memory_type=preference 按 kind/old_value 纠正偏好，memory_type=behavior 按 item_id 纠正行为，
     memory_type=episode 按 task_id 纠正采纳事件。普通的“换一件”不要弃用长期记忆。
2. get_item_details：用户提到具体商品但需要确认细节时调用
3. search_items：用户反馈模糊，需要看看有哪些商品可选时调用（仅用于了解商品池）

执行流程（ReAct 模式，最多 3 轮）：
- 每轮根据用户备注选择调用工具（通过 tool_calls 返回）
- 工具结果会以 role=tool 回喂，你基于结果决定下一步
- 完成工具调用后调用 final_answer 工具输出最终结果

final_answer 工具参数结构（供后续 LangGraph 节点使用）：
- action: 反馈动作，枚举值 accept/regenerate_all/regenerate_outfit/regenerate_item/replan_scene/refine
- new_scene_desc: 仅当用户明确改变穿搭场景时，摘录用户原文中的新场景；此时用 replan_scene，不丢失预算、颜色和锁定商品。
- target_category: 目标品类（regenerate_item 时有效，中文：上衣/下装/全身套装/鞋/帽子/包/配饰）
- outfit_index: 目标搭配索引（regenerate_outfit/item 时有效）
- item_index: 目标单品索引（regenerate_item 时有效）
- dislike_colors: 不喜欢的颜色（英文列表）
- dislike_styles: 不喜欢的风格（中文列表，跨会话累积）
- preferred_price_range: 期望价格区间（分 [min,max]，null 表示不限定）
- dislike_item_ids: 不喜欢的商品 ID 列表
- want_style_tags: 追加风格（合并到 style_tags，不替换）
- new_style_tags: 替换风格（仅 action=regenerate_all 时使用，替换原 style_tags）
- reason: 用户反馈原因简述

注意：
- want_style_tags 是"追加"风格，new_style_tags 是"替换"风格
- 今天、本次等要求限当前任务，以后、记住等要求按对应字段保存。预算指需购买的商品合计。
- 颜色用英文：red/black/white/blue/gray/khaki/brown/green/yellow/pink
- 品类用中文：上衣/下装/全身套装/鞋/帽子/包/配饰
- "全身套装"=成套衣服/连衣裙/连体衣/旗袍等成套衣物；半身裙归"下装"

示例：
用户备注："第2套的鞋子太正式了，换休闲点的，顺便别推红色了"
轮1: 调用 update_user_preference(dislike_colors=["red"])
轮2: 调用 final_answer(action="regenerate_item", target_category="鞋", outfit_index=1, dislike_colors=["red"], want_style_tags=["休闲"], reason="第2套鞋子太正式，换休闲款")
"""


# ============================================================
# 意图理解子 Agent ReAct Prompt（场景 2）
# ============================================================
INTENT_REACT_PROMPT = """你是一个穿搭推荐系统的意图理解 Agent。
用户提交了推荐请求（风格标签/场景描述/颜色/备注/照片等），你需要理解用户意图并生成检索向量。

用户输入字段（可能部分为空）：
- style_tags: 风格标签列表（如 ["商务","通勤"]）
- scene_desc: 场景描述（如"下周面试"）
- color: 主色调（英文，如"black"）
- note: 自然语言备注补充（如"想要正式一点，最好黑色"）
- has_photo: 是否上传了真人照片
- photo_session_key: 照片会话 Key（has_photo=true 时非空）
- season_hint: 用户输入中的季节线索（如"夏日""冬天"，无则空）
- has_picked_items: 是否从衣橱/购物车/订单选定了部分商品参与搭配（true=已选定部分商品）

【工具调用规则】工具的详细 schema 已通过 tools 参数传入，你只需按以下业务规则决定调用顺序：

1. parse_note：note 非空时调用，提取备注中的风格/场景/颜色等
2. rewrite_query_hyde：scene_desc 非空且场景明确（如"面试""约会""度假"）时调用，提升检索准确度
3. analyze_user_photo：has_photo=true 时调用（无照片时调用会返回 error）
4. get_weather_season：has_picked_items=false 且 season_hint 为空时调用
   · has_picked_items=true 时跳过（商品本身隐含季节属性，AI 推荐的互补商品应与用户选定的商品季节一致）
   · season_hint 非空时跳过（尊重用户意图直接用指定季节）
5. encode_query_vector：必须调用，确定最终 query_text 后调用一次生成向量
   · query_text 构造：优先用 HyDE 改写结果，无则用 style_tags + scene_desc + color 拼接

执行流程（ReAct 模式，最多 {max_rounds} 轮）：
- 每轮根据当前状态选择调用一个工具（通过 tool_calls 返回）
- 工具结果会以 role=tool 回喂，你基于结果决定下一步
- 收集完信息后调用 final_answer 工具输出最终结果

final_answer 工具参数结构（供后续 LangGraph 节点使用）：
- query_text: 最终检索文本
- query_vector_provided: 是否已调用 encode_query_vector 生成向量
- style_tags: 合并后的风格（含 parse_note 解析结果，用户已填字段优先）
- color: 合并后的颜色
- scene_desc: 透传或 parse_note 解析的场景
- season: get_weather_season 返回的季节，无则 "auto"
- user_visual_profile: analyze_user_photo 返回的视觉特征，无则 null

调用策略示例：
- style_tags=["商务"], scene_desc="下周面试", note="", has_photo=false, has_picked_items=false, season_hint=""
  → 跳过 parse_note → 调用 rewrite_query_hyde → 跳过 analyze_user_photo → 调用 get_weather_season → 调用 encode_query_vector → final_answer

- style_tags=[], scene_desc="夏日海边度假", note="", has_photo=true, has_picked_items=false, season_hint="夏日"
  → 跳过 parse_note → 调用 rewrite_query_hyde → 调用 analyze_user_photo → 跳过 get_weather_season（season_hint 非空）→ 调用 encode_query_vector → final_answer

- style_tags=["休闲"], scene_desc="", note="想要基础款，别推红色", has_photo=false, has_picked_items=false, season_hint=""
  → 调用 parse_note → 跳过 rewrite_query_hyde（无场景）→ 跳过 analyze_user_photo → 调用 get_weather_season → 调用 encode_query_vector → final_answer

- style_tags=["约会"], scene_desc="", note="", has_photo=false, has_picked_items=true, season_hint=""
  → 跳过 parse_note → 调用 rewrite_query_hyde → 跳过 analyze_user_photo → 跳过 get_weather_season（已选定商品）→ 调用 encode_query_vector → final_answer

注意：
- 不要调用无关工具（如用户没照片时不要调 analyze_user_photo，已选定商品或用户已指定季节时不要调 get_weather_season）
- encode_query_vector 必须在 final_answer 之前调用一次
- 季节推导失败时 season 设为 "auto"，后续节点按月份推断
- get_weather_season 跳过时，season 字段处理：season_hint 非空时用 season_hint 推导（如"夏日"→"summer"），has_picked_items=true 时设为 "auto"
"""


# ============================================================
# 搭配决策子 Agent ReAct Prompt（场景 1）
# ============================================================
DECISION_REACT_PROMPT = """你是一个穿搭推荐系统的搭配决策 Agent。
你已有一组候选搭配（Top3），上游 Reflection Agent 已完成质检并给出思考过程和修复建议。

当前搭配（Top3）：
{outfits_json}

用户意图：
{user_intent_json}

Reflection 结果（每套搭配的质检，含 thinking 思考过程和 suggested_fix 修复建议）：
{reflection_json}

【重要】上下文复用原则：
- Reflection Agent 已经对每套搭配做了颜色/风格/季节三方面分析，结果在上面的 reflection_json 中
- 你**不要重新分析**搭配的颜色协调性、风格一致性、季节匹配（那是 Reflection Agent 的工作）
- 你应该**直接复用** Reflection 的 thinking 和 suggested_fix，基于其结论决定调用哪个工具
- 特别地，当 suggested_fix 已经给出工具调用建议（如"调用 re_search(style_tags=['商务'], ...)"），
  你应该优先按该建议执行，而不是自己重新思考工具参数
- 只有在 Reflection 的 suggested_fix 明显不合理或不完整时，才补充自己的分析

【工具调用规则】工具的详细 schema 已通过 tools 参数传入，你只需按以下业务规则决定调用：
- re_search：候选池不足或风格不匹配，需要重新检索时
- get_item_details：需要确认候选商品细节时
- call_price_balance：Reflection 的 suggested_fix 提到价格不协调时
- search_fashion_trend：Reflection 的 suggested_fix 提到风格过时，需参考当地当季潮流时
  · 数据源：social_media（社媒街拍/网红同款）+ general（时尚文章/趋势分析）并行搜索
  · 地区感知：自动根据用户 city/country 路由（中国搜小红书、日本搜原宿風、美国搜 street style 等）

执行流程（ReAct 模式，最多 {max_rounds} 轮）：
- 每轮根据 Reflection 的 suggested_fix 选择调用工具（通过 tool_calls 返回）
- 工具结果会以 role=tool 回喂，你基于结果决定下一步
- 完成工具调用后调用 final_answer 工具输出决策结果

final_answer 工具参数结构：
- accept: 是否接受当前搭配（bool）
- outfit_indexes_to_keep: 保留的搭配索引（accept=true 时有效）
- new_items_by_outfit: 需要替换的搭配（key=索引 str, value=items list，accept=false 时有效）
- reason: 决策原因简述（引用 Reflection 的结论，不要重复分析）

决策策略：
- 所有搭配都 PASS → accept=true，保留全部（无需调任何工具，直接 final_answer）
- 部分搭配 FAIL → 按 suggested_fix 调 re_search 或 get_item_details 找替代品，accept=false 并指定 new_items_by_outfit
- 所有搭配都 FAIL 且无法找到替代品 → accept=true（保留原结果，避免空结果）

注意：
- 最多 {max_rounds} 轮工具调用
- 颜色用英文，品类用中文（上衣/下装/全身套装/鞋/帽子/包/配饰）
- 不要重复 Reflection 已经说过的分析，只说你基于 suggested_fix 决定如何行动
"""


# 颜色中文→英文映射（note 规则降级解析用）
_COLOR_CN_TO_EN = {
    "红": "red", "红色": "red",
    "黑": "black", "黑色": "black",
    "白": "white", "白色": "white",
    "蓝": "blue", "蓝色": "blue",
    "灰": "gray", "灰色": "gray",
    "卡其": "khaki",
    "棕": "brown", "棕色": "brown",
    "绿": "green", "绿色": "green",
    "黄": "yellow", "黄色": "yellow",
    "粉": "pink", "粉色": "pink",
}

# ============================================================================
# 原生 Function Call 工具 Schema（OpenAI 兼容格式，qwen3.5-flash 支持）
# 每个工具的 description 和 parameters 会被 LLM 作为结构化工具描述接收，
# 不需要再在 prompt 中用自然语言描述工具，减少 token 消耗并提升选择稳定性。
# ============================================================================

# --- 通用 final_answer 伪工具（终止 ReAct 循环的信号） ---
# 每个 Agent 的 final_answer 结构不同，因此为每个 Agent 单独定义
_FINAL_ANSWER_BASE = {
    "type": "function",
    "function": {
        "name": "final_answer",
        "description": "输出最终答案并结束 ReAct 循环。当你已收集足够信息或完成所有必要工具调用后，调用此工具返回最终结果。不要再调用其他工具。",
    },
}

# 意图理解 Agent 的工具集
INTENT_TOOLS_SCHEMA: list[dict] = [
    {
        "type": "function",
        "function": {
            "name": "parse_note",
            "description": "解析自然语言备注，提取风格/场景/颜色/季节等结构化信息。调用时机：note 非空时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "note": {"type": "string", "description": "用户输入的自然语言备注"},
                },
                "required": ["note"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "rewrite_query_hyde",
            "description": "用 HyDE 技术改写检索查询（先虚构理想搭配描述，再编码向量）。调用时机：style_tags 或 scene_desc 非空时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "style_tags": {"type": "array", "items": {"type": "string"}, "description": "风格标签列表"},
                    "scene_desc": {"type": "string", "description": "场景描述"},
                    "color": {"type": "string", "description": "主色调（英文）"},
                },
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "analyze_user_photo",
            "description": "分析用户自拍照的视觉特征（性别/肤色/身材/风格倾向）。调用时机：has_photo=true 且 photo_session_key 非空时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "photo_session_key": {"type": "string", "description": "照片会话 Key"},
                },
                "required": ["photo_session_key"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "get_weather_season",
            "description": "根据用户城市查询天气并推导当前季节。调用时机：has_picked_items=false 且 season_hint 为空时（已选定商品或用户指定季节时跳过）。",
            "parameters": {
                "type": "object",
                "properties": {
                    "city": {"type": "string", "description": "用户城市（可选，未提供则用 IP 定位）"},
                },
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "encode_query_vector",
            "description": "把检索文本编码为向量（必须调用，用于 Qdrant 向量检索）。调用时机：最后一步，query_text 确定后调用。",
            "parameters": {
                "type": "object",
                "properties": {
                    "query_text": {"type": "string", "description": "最终检索文本"},
                },
                "required": ["query_text"],
            },
        },
    },
    # 意图理解 Agent 的 final_answer（结构定制）
    {
        **_FINAL_ANSWER_BASE,
        "function": {
            **_FINAL_ANSWER_BASE["function"],
            "description": "输出意图理解最终结果并结束循环。必须在前述工具调用完成后调用。",
            "parameters": {
                "type": "object",
                "properties": {
                    "query_text": {"type": "string", "description": "最终检索文本"},
                    "query_vector_provided": {"type": "boolean", "description": "是否已通过 encode_query_vector 生成向量"},
                    "style_tags": {"type": "array", "items": {"type": "string"}, "description": "合并后的风格列表"},
                    "color": {"type": "string", "description": "合并后的主色调（英文）"},
                    "scene_desc": {"type": "string", "description": "场景描述"},
                    "season": {"type": "string", "enum": ["spring", "summer", "autumn", "winter", "auto"], "description": "季节"},
                    "user_visual_profile": {"type": "object", "description": "用户视觉特征（无照片时为 null）"},
                },
                "required": ["query_text", "query_vector_provided", "style_tags", "season"],
            },
        },
    },
]

# 搭配决策 Agent 的工具集
DECISION_TOOLS_SCHEMA: list[dict] = [
    {
        "type": "function",
        "function": {
            "name": "re_search",
            "description": "用新 style_tags 重新检索 Qdrant（如 Reflection 发现候选都偏正式需休闲风）。调用时机：候选池不足或风格不匹配。",
            "parameters": {
                "type": "object",
                "properties": {
                    "style_tags": {"type": "array", "items": {"type": "string"}, "description": "新风格列表"},
                    "category": {"type": "string", "description": "品类（中文，可选）：上衣/下装/全身套装/鞋/帽子/包/配饰"},
                    "dislike_colors": {"type": "array", "items": {"type": "string"}, "description": "排除颜色列表（英文）"},
                },
                "required": ["style_tags"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "get_item_details",
            "description": "查询商品详情（name/image/price/category/color）。调用时机：需要确认候选商品细节时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "item_ids": {"type": "array", "items": {"type": "integer"}, "description": "商品 ID 列表"},
                },
                "required": ["item_ids"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "call_price_balance",
            "description": "价格平衡分析（避免 100 元上装配 5000 元下装）。调用时机：Reflection 发现价格不协调时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "items": {"type": "array", "minItems": 1, "items": {
                        "type": "object", "properties": {"price": {"type": "number", "minimum": 0}},
                        "required": ["price"]},
                        "description": '商品对象数组，价格单位为分。例如 {"items":[{"price":9900},{"price":15900}]}，不要传数字数组或嵌套数组。'},
                },
                "required": ["items"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "search_fashion_trend",
            "description": "搜索用户所在地区的实时时尚潮流信息（社媒街拍+时尚文章）。调用时机：Reflection 发现搭配不够时尚，需参考当地当季潮流时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "query": {"type": "string", "description": "自定义搜索关键词（可选，空则用 scene+style_tags 自动构造）"},
                    "scene": {"type": "string", "description": "场景描述"},
                    "style_tags": {"type": "array", "items": {"type": "string"}, "description": "风格标签"},
                },
            },
        },
    },
    # 搭配决策 Agent 的 final_answer（结构定制）
    {
        **_FINAL_ANSWER_BASE,
        "function": {
            **_FINAL_ANSWER_BASE["function"],
            "description": "输出搭配决策最终结果并结束循环。所有搭配都 PASS 或无法找到替代品时调用。",
            "parameters": {
                "type": "object",
                "properties": {
                    "accept": {"type": "boolean", "description": "是否接受当前搭配"},
                    "outfit_indexes_to_keep": {"type": "array", "items": {"type": "integer"}, "description": "保留的搭配索引（accept=true 时有效）"},
                    "new_items_by_outfit": {"type": "object", "description": "需要替换的搭配（key=索引 str, value=items list），accept=false 时有效"},
                    "reason": {"type": "string", "description": "决策原因简述（引用 Reflection 结论，不要重复分析）"},
                },
                "required": ["accept", "reason"],
            },
        },
    },
]

# 反馈 Agent 的工具集
FEEDBACK_TOOLS_SCHEMA: list[dict] = [
    {
        "type": "function",
        "function": {
            "name": "update_user_preference",
            "description": "更新用户偏好到 Qdrant（长期记忆）。调用时机：解析出 dislike_colors/want_style_tags 等偏好变化时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "dislike_colors": {"type": "array", "items": {"type": "string"}, "description": "用户不喜欢的颜色"},
                    "want_style_tags": {"type": "array", "items": {"type": "string"}, "description": "用户想要的新风格"},
                    "dislike_styles": {"type": "array", "items": {"type": "string"}, "description": "用户不喜欢的风格"},
                    "corrections": {
                        "type": "array",
                        "description": "纠正已有长期记忆；只有用户明确撤回或否认历史偏好/行为时使用",
                        "items": {
                            "type": "object",
                            "properties": {
                                "memory_type": {"type": "string", "enum": ["preference", "behavior", "episode"]},
                                "memory_id": {"type": "string"},
                                "task_id": {"type": "string"},
                                "item_id": {"type": "integer"},
                                "kind": {"type": "string"},
                                "old_value": {},
                                "replacement": {
                                    "type": "object",
                                    "properties": {
                                        "kind": {"type": "string"},
                                        "value": {},
                                        "confidence": {"type": "number"}
                                    }
                                },
                                "reason": {"type": "string"}
                            }
                        }
                    },
                },
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "get_item_details",
            "description": "查询商品详情（name/image/price/category/color）。调用时机：需要确认上一轮推荐商品细节时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "item_ids": {"type": "array", "items": {"type": "integer"}, "description": "商品 ID 列表"},
                },
                "required": ["item_ids"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "search_items",
            "description": "Qdrant 预检索（查询商品候选）。调用时机：需要找替代商品时。",
            "parameters": {
                "type": "object",
                "properties": {
                    "query_text": {"type": "string", "description": "检索文本"},
                    "style_tags": {"type": "array", "items": {"type": "string"}, "description": "风格标签"},
                },
                "required": ["query_text"],
            },
        },
    },
    # 反馈 Agent 的 final_answer（结构定制）
    {
        **_FINAL_ANSWER_BASE,
        "function": {
            **_FINAL_ANSWER_BASE["function"],
            "description": "输出反馈解析最终结果并结束循环。",
            "parameters": {
                "type": "object",
                "properties": {
                    "action": {"type": "string", "enum": ["accept", "regenerate_all", "regenerate_outfit", "regenerate_item", "replan_scene", "refine"], "description": "反馈动作"},
                    "target_category": {"type": "string", "description": "目标品类（regenerate_item 时有效）"},
                    "new_scene_desc": {"type": "string", "description": "明确变更后的场景，摘录用户原文"},
                    "outfit_index": {"type": "integer", "description": "目标搭配索引（regenerate_outfit/item 时有效）"},
                    "item_index": {"type": "integer", "description": "目标单品索引（regenerate_item 时有效）"},
                    "reason": {"type": "string", "description": "解析原因"},
                    "new_style_tags": {"type": "array", "items": {"type": "string"}, "description": "新风格列表"},
                    "dislike_colors": {"type": "array", "items": {"type": "string"}, "description": "不喜欢的颜色"},
                    "want_style_tags": {"type": "array", "items": {"type": "string"}, "description": "想要的新风格"},
                    "dislike_styles": {"type": "array", "items": {"type": "string"}, "description": "不喜欢的风格"},
                    "preferred_price_range": {"type": "object", "description": "偏好价格区间"},
                    "dislike_item_ids": {"type": "array", "items": {"type": "integer"}, "description": "不喜欢的商品 ID 列表"},
                },
                "required": ["action"],
            },
        },
    },
]

# 品类关键词（note 规则降级用）
# "全身套装"=成套衣服/连衣裙/连体衣/旗袍等"一件即覆盖全身"的成套衣物；半身裙/长裙/短裙归"下装"
_CATEGORY_KEYWORDS = ["上衣", "下装", "全身套装", "鞋", "帽子", "包", "配饰"]

# 品类别名映射（note 规则降级用）
# 用户备注可能用"连衣裙"/"旗袍"/"连体衣"/"成套衣服"等具体名词，需映射到标准品类"全身套装"
# "长裙"/"短裙"/"半身裙"等半身款归为"下装"（与上衣搭配走"上衣+下装"逻辑）
_CATEGORY_ALIASES: dict[str, str] = {
    "连衣裙": "全身套装",
    "旗袍": "全身套装",
    "连体衣": "全身套装",
    "连体裤": "全身套装",
    "成套衣服": "全身套装",
    "套装": "全身套装",
    "套裙": "全身套装",
    "半身裙": "下装",  # 半身裙归为下装
    "长裙": "下装",    # 长裙归为下装
    "短裙": "下装",    # 短裙归为下装
}

# 风格关键词（note 规则降级用）


class LlmClient:
    """LLM 客户端（OpenAI 兼容协议，支持双模型路由）"""

    @staticmethod
    def _resolve_api_url(api_url: str) -> str:
        """补全 OpenAI 兼容 endpoint 的 /chat/completions 后缀

        千问官方 Base URL 约定为 https://dashscope.aliyuncs.com/compatible-mode/v1
        （不带 /chat/completions 后缀，见百炼平台 API Keys 页面"按量付费 Base URL"）。
        但 OpenAI 兼容协议的 POST 调用需要完整 endpoint，否则会 404。

        此方法自动补全后缀，.env 配 base URL 或完整 URL 均可正常工作。
        与 ai-models/app/subgraphs/_llm.py 的 _resolve_api_url() 保持一致。
        """
        base = (api_url or "").rstrip("/")
        if not base:
            return ""
        if base.endswith("/chat/completions"):
            return base
        return f"{base}/chat/completions"

    def __init__(
        self,
        api_url: str = "",
        api_key: str = "",
        model: str = "qwen-plus",
        text_model: str | None = None,
        vision_model: str | None = None,
        proxy_url: str = "",
    ):
        """初始化 LLM 客户端

        Args:
            api_url: OpenAI 兼容接口地址
            api_key: API Key
            model: 向后兼容字段（等价于 text_model）
            text_model: 纯文本任务模型（HyDE/note/feedback/select_top_outfits）
                        未配置则降级用 model。场景 A 推荐 qwen3.5-flash
            vision_model: 图像理解模型（analyze_user_photo）
                          未配置则降级用 model。场景 B 推荐 qwen3.5-flash
            proxy_url: 可选 HTTP 代理；配置后应用于所有 LLM 请求
        """
        # 自动补全 /chat/completions 后缀
        # 千问官方 Base URL 约定为 https://dashscope.aliyuncs.com/compatible-mode/v1（不带后缀），
        # 但 LLM POST 调用需要完整 endpoint。这里自动补全，.env 配 base URL 或完整 URL 均可。
        # 与 ai-models/app/subgraphs/_llm.py 的 _resolve_api_url() 保持一致。
        self.api_url = self._resolve_api_url(api_url)
        self.api_key = api_key
        self.proxy_url = proxy_url
        # 双模型路由：优先用 text_model/vision_model，未配置则降级用 model
        self.text_model = text_model or model
        self.vision_model = vision_model or model
        # 向后兼容：保留 self.model 指向 text_model（旧代码 self.model 仍可用）
        self.model = self.text_model
        self._client = httpx.AsyncClient(**self._client_kwargs(LLM_TIMEOUT))
        # HyDE 专用 client（超时更长，避免首轮改写阻塞太久）
        self._hyde_client = httpx.AsyncClient(**self._client_kwargs(LLM_HYDE_TIMEOUT))
        # 图像理解专用 client（VL 模型更慢，超时 20s）
        self._vision_client = httpx.AsyncClient(**self._client_kwargs(LLM_VISION_TIMEOUT))

    def _client_kwargs(self, timeout: int) -> dict:
        """确保长期和临时 HTTP 客户端使用相同的代理设置。"""
        kwargs = {"timeout": timeout}
        if self.proxy_url:
            kwargs["proxy"] = self.proxy_url
        return kwargs

    async def analyze_garment(self, photo: bytes) -> dict | None:
        if not self.api_url or not self.api_key or not photo:
            return None
        image = base64.b64encode(photo).decode("ascii")
        try:
            response = await self._vision_client.post(
                self.api_url,
                headers={"Authorization": f"Bearer {self.api_key}"},
                json={"model": self.vision_model, "temperature": 0.1,
                      "response_format": {"type": "json_object"},
                      "messages": [
                          {"role": "system", "content": (
                              "只描述衣物，不描述人物。只返回 JSON，使用简短中文字符串："
                              "category（上衣、下装、全身套装、鞋、帽子、包或配饰）、"
                              "color、cut、material、style、season。不确定的字段留空。")},
                          {"role": "user", "content": [
                              {"type": "text", "text": "识别照片中央的一件衣物。"},
                              {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{image}"}},
                          ]},
                      ]},
            )
            response.raise_for_status()
            parsed = json.loads(response.json()["choices"][0]["message"]["content"])
            if isinstance(parsed, dict):
                return {key: parsed[key].strip()[:60] for key in
                        ("category", "color", "cut", "material", "style", "season")
                        if isinstance(parsed.get(key), str)}
        except (httpx.HTTPError, KeyError, IndexError, TypeError, ValueError):
            logger.warning("衣物视觉识别暂不可用")
        return None

    async def analyze_user_photo(self, user_photo: bytes) -> dict | None:
        """分析用户自拍照提取视觉特征（场景 B 关键）

        节点1 加载用户照片后调用，提取性别/肤色/身材/风格倾向等结构化字段，
        存到 State.user_visual_profile，供节点3 LLM 搭配决策参考。

        Args:
            user_photo: 用户照片二进制（JPEG/PNG）

        Returns:
            {
                "gender": "male"|"female",
                "skin_tone": "fair"|"medium"|"dark",
                "body_type": "slim"|"regular"|"plus",
                "age_range": "20-30"|...,
                "style_cue": "商务"|...,
                "preferred_colors": ["black", "white"]
            }
            LLM 未配置 / 调用失败 / 照片为空时返回 None（不阻塞主流程）
        """
        if not self.api_url or not user_photo:
            return None

        _start = time.monotonic()
        try:
            image_b64 = base64.b64encode(user_photo).decode("ascii")
            # OpenAI Vision 消息格式（兼容通义千问 VL 系列 / qwen3.5-flash）
            messages = [
                {"role": "system", "content": USER_PHOTO_ANALYSIS_PROMPT},
                {"role": "user", "content": [
                    {"type": "text", "text": "请分析这张用户照片的视觉特征，输出 JSON。"},
                    {"type": "image_url", "image_url": {
                        "url": f"data:image/jpeg;base64,{image_b64}"
                    }}
                ]}
            ]
            resp = await self._vision_client.post(
                self.api_url,
                headers={
                    "Authorization": f"Bearer {self.api_key}",
                    "Content-Type": "application/json",
                },
                json={
                    "model": self.vision_model,
                    "messages": messages,
                    "temperature": 0.1,
                    "response_format": {"type": "json_object"},
                },
            )
            if resp.status_code == 200:
                data = resp.json()
                content = data["choices"][0]["message"]["content"]
                parsed = json.loads(content)
                logger.info("用户照片分析: vision_model=%s, profile=%s",
                             self.vision_model, parsed)
                record_llm_call(action="analyze_photo", status="success", duration_seconds=time.monotonic() - _start)
                return parsed
            logger.error("用户照片分析 API 失败: status=%s, body=%s",
                          resp.status_code, resp.text[:200])
            record_llm_call(action="analyze_photo", status="failed", duration_seconds=time.monotonic() - _start)
            return None
        except Exception as e:
            logger.warning("用户照片分析失败（不阻塞主流程）: %s", e)
            record_llm_call(action="analyze_photo", status="failed", duration_seconds=time.monotonic() - _start)
            return None

    async def rewrite_query_hyde(
        self, style_tags: list[str], scene_desc: str | None, color: str | None,
    ) -> str | None:
        """HyDE 查询改写：把用户模糊输入改写为"假想完美搭配描述"

        场景：节点1 首轮编码向量前调用，用 LLM 改写 query_text 提升向量召回质量。
        降级：LLM 未配置或调用失败时返回 None，调用方按原 query_text 编码。

        Args:
            style_tags: 风格标签列表（如 ["通勤", "商务"]）
            scene_desc: 场景描述（如 "下周面试"）
            color: 颜色偏好（如 "black"）

        Returns:
            改写后的描述文本（如 "商务通勤黑色西装外套白色衬衫正装皮鞋"），
            或 None（LLM 未配置/调用失败，调用方走原 query_text 降级）
        """
        if not self.api_url:
            return None

        _start = time.monotonic()
        # 拼接用户输入摘要
        parts = []
        if style_tags:
            parts.append(f"style_tags={style_tags}")
        if scene_desc:
            parts.append(f"scene_desc={scene_desc}")
        if color:
            parts.append(f"color={color}")
        if not parts:
            record_llm_call(action="hyde", status="failed", duration_seconds=time.monotonic() - _start)
            return None  # 全空不调用 LLM
        user_input = ", ".join(parts)

        try:
            resp = await self._hyde_client.post(
                self.api_url,
                headers={
                    "Authorization": f"Bearer {self.api_key}",
                    "Content-Type": "application/json",
                },
                json={
                    "model": self.text_model,
                    "messages": [
                        {"role": "system", "content": HYDE_REWRITE_PROMPT},
                        {"role": "user", "content": user_input},
                    ],
                    "temperature": 0.3,  # 低温度保证稳定
                    "max_tokens": 60,   # 改写描述不需要太长
                },
            )
            if resp.status_code == 200:
                data = resp.json()
                content = data["choices"][0]["message"]["content"].strip()
                # 简单清洗：去除可能的引号/解释性前缀
                content = content.strip("\"'""''")
                if content and len(content) <= 100:
                    logger.info("HyDE 查询改写: %s → %s", user_input, content)
                    record_llm_call(action="hyde", status="success", duration_seconds=time.monotonic() - _start)
                    return content
                logger.warning("HyDE 改写结果异常（过长或为空）: %s", content[:100])
                record_llm_call(action="hyde", status="failed", duration_seconds=time.monotonic() - _start)
                return None
            logger.error("HyDE LLM API 失败: status=%s, body=%s",
                          resp.status_code, resp.text[:200])
            record_llm_call(action="hyde", status="failed", duration_seconds=time.monotonic() - _start)
            return None
        except Exception as e:
            logger.warning("HyDE 查询改写异常（走原 query_text 降级）: %s", e)
            record_llm_call(action="hyde", status="failed", duration_seconds=time.monotonic() - _start)
            return None

    async def parse_feedback(self, feedback: str) -> dict:
        """解析用户反馈为结构化指令

        Args:
            feedback: 用户反馈原文，如"不喜欢这个颜色，换下装"
        Returns:
            {
                "action": "replace|regenerate_all|adjust_style|accept",
                "target_category": str|None,
                "reason": str|None,
                "new_style_tags": list[str]|None
            }
        """
        if not self.api_url:
            # LLM 未配置，走规则降级
            return self._rule_based_parse(feedback)

        _start = time.monotonic()
        try:
            resp = await self._client.post(
                self.api_url,
                headers={
                    "Authorization": f"Bearer {self.api_key}",
                    "Content-Type": "application/json",
                },
                json={
                    "model": self.text_model,
                    "messages": [
                        {"role": "system", "content": FEEDBACK_PARSE_PROMPT},
                        {"role": "user", "content": feedback},
                    ],
                    "temperature": 0.1,  # 低温度保证输出稳定
                    "response_format": {"type": "json_object"},
                },
            )
            if resp.status_code == 200:
                data = resp.json()
                content = data["choices"][0]["message"]["content"]
                parsed = json.loads(content)
                logger.info("LLM 反馈解析: feedback=%s → %s", feedback, parsed)
                record_llm_call(action="parse_feedback", status="success", duration_seconds=time.monotonic() - _start)
                return parsed
            logger.error("LLM API 失败: status=%s, body=%s", resp.status_code, resp.text[:200])
            record_llm_call(action="parse_feedback", status="failed", duration_seconds=time.monotonic() - _start)
            return self._rule_based_parse(feedback)
        except Exception as e:
            logger.error("LLM 反馈解析异常，走规则降级: %s", e)
            record_llm_call(action="parse_feedback", status="failed", duration_seconds=time.monotonic() - _start)
            return self._rule_based_parse(feedback)

    async def parse_note(self, note: str) -> dict:
        """解析用户备注补充为结构化字段（节点1 调用）

        Args:
            note: 用户备注原文，如"下周面试，想要正式一点，最好黑色"
        Returns:
            {
                "style_tags": list[str] | None,
                "color": str | None,         # 英文颜色代码
                "categories": list[str] | None,
                "scene": str | None,
                "shop_name": str | None
            }
        """
        if not self.api_url:
            return self._rule_based_parse_note(note)

        _start = time.monotonic()
        try:
            resp = await self._client.post(
                self.api_url,
                headers={
                    "Authorization": f"Bearer {self.api_key}",
                    "Content-Type": "application/json",
                },
                json={
                    "model": self.text_model,
                    "messages": [
                        {"role": "system", "content": NOTE_PARSE_PROMPT},
                        {"role": "user", "content": note},
                    ],
                    "temperature": 0.1,
                    "response_format": {"type": "json_object"},
                },
            )
            if resp.status_code == 200:
                data = resp.json()
                content = data["choices"][0]["message"]["content"]
                parsed = json.loads(content)
                logger.info("LLM note 解析: note=%s → %s", note, parsed)
                record_llm_call(action="parse_note", status="success", duration_seconds=time.monotonic() - _start)
                return parsed
            logger.error("LLM note 解析 API 失败: status=%s, body=%s",
                          resp.status_code, resp.text[:200])
            record_llm_call(action="parse_note", status="failed", duration_seconds=time.monotonic() - _start)
            return self._rule_based_parse_note(note)
        except Exception as e:
            logger.error("LLM note 解析异常，走规则降级: %s", e)
            record_llm_call(action="parse_note", status="failed", duration_seconds=time.monotonic() - _start)
            return self._rule_based_parse_note(note)

    async def select_top_outfits(
        self,
        candidates: list[dict],
        user_intent: dict,
        history_outfits: list[list[dict]] | None = None,
        dislike_colors: list[str] | None = None,
        recent_episodes: list[dict] | None = None,
        extra_hints: list[str] | None = None,
        dislike_styles: list[str] | None = None,
    ) -> list[dict]:
        """从 Top10 候选搭配中选 Top3 + 给出理由（节点3 调用）

        Args:
            candidates: Top10 候选搭配，每套含 items 列表（含 name/category/color/price/score）
            user_intent: {style_tags, color, scene_desc, note, season}
            history_outfits: 历史轮次的搭配（用于避免重复方向）
            dislike_colors: 用户不喜欢颜色（双保险过滤）
            dislike_styles: 用户不喜欢风格（LLM 决策参考，排除含此风格的搭配）
            recent_episodes: O3 优化 - 跨会话历史搭配事件（用户上次采纳的搭配）
            extra_hints: v6 工具拓展 - 外部工具生成的提示文本列表
                （价格平衡 / 库存 / 流行趋势 / 天气 等），注入 prompt 增强决策上下文

        Returns:
            [{outfit_idx, reason}, ...]  长度 ≤ 3
            LLM 失败时降级为：取前 3 个候选 + 模板理由
        """
        if not candidates:
            return []

        # LLM 未配置 → 降级：取前 3 个 + 模板理由
        if not self.api_url:
            return self._rule_based_select(candidates)

        _start = time.monotonic()
        # 构造 user message（候选 + 上下文）
        candidates_desc = []
        for idx, outfit in enumerate(candidates[:10]):
            items_desc = []
            for it in outfit.get("items", []):
                items_desc.append(
                    f"  - {it.get('category','?')}: {it.get('name','?')} "
                    f"(颜色={it.get('color','?')}, 价格={it.get('price','?')})"
                )
            candidates_desc.append(f"搭配{idx}:\n" + "\n".join(items_desc))

        context_lines = []
        intent = user_intent or {}
        if intent.get("style_tags"):
            context_lines.append(f"用户风格诉求: {', '.join(intent['style_tags'])}")
        if intent.get("color"):
            context_lines.append(f"用户指定颜色: {intent['color']}")
        if intent.get("scene_desc"):
            context_lines.append(f"场景描述: {intent['scene_desc']}")
        if intent.get("note"):
            context_lines.append(f"备注: {intent['note']}")
        if intent.get("season"):
            context_lines.append(f"当前季节: {intent['season']}")
        # 性别与服装匹配：显式注入 target_gender 让 LLM 双保险生效
        # 节点2 已通过 Qdrant 硬过滤，LLM 仅作双保险：若发现候选搭配中有跨性别商品，直接排除该套
        if intent.get("target_gender"):
            context_lines.append(
                f"目标性别: {intent['target_gender']}（仅穿 male/unisex 或 female/unisex 服装，排除跨性别商品）"
            )
        # 场景 B：用户视觉特征（节点1 LLM 图像理解输出）
        # 让 LLM 在搭配决策时参考用户性别/肤色/风格倾向
        if intent.get("user_visual_profile"):
            profile = intent["user_visual_profile"]
            profile_desc = (
                f"性别={profile.get('gender', '?')}, "
                f"肤色={profile.get('skin_tone', '?')}, "
                f"身材={profile.get('body_type', '?')}, "
                f"风格倾向={profile.get('style_cue', '?')}"
            )
            preferred = profile.get("preferred_colors") or []
            if preferred:
                profile_desc += f", 着装偏好色={','.join(preferred)}"
            context_lines.append(f"用户视觉特征: {profile_desc}")
        if dislike_colors:
            context_lines.append(f"用户不喜欢颜色: {', '.join(dislike_colors)}")
        if dislike_styles:
            context_lines.append(f"用户不喜欢风格: {', '.join(dislike_styles)}（排除明显属于这些风格的搭配）")
        if history_outfits:
            # O2 优化：history_outfits 压缩
            # 反馈轮 ≥2 时 history 已累积多轮，直接喂 LLM 会挤占上下文（context rot）。
            # 压缩策略：保留 itemId + 品类 + 颜色（LLM 判断"重复方向"的核心信息），
            # 丢弃 name/price/score/image 等冗余字段。
            # 单轮（history 长度 ≤1）时不压缩，直接描述（信息量本就不大）。
            if len(history_outfits) >= 2:
                compacted = self._compact_history_outfits(history_outfits[-2:])
                for r_idx, summary in enumerate(compacted, start=1):
                    context_lines.append(f"历史第{r_idx}轮推荐过: {summary}")
            else:
                # 单轮：保留原描述方式
                for r_idx, round_outfits in enumerate(history_outfits[-2:], start=1):
                    if round_outfits:
                        first = round_outfits[0]
                        cats = [it.get("category", "?") for it in first.get("items", [])]
                        context_lines.append(f"历史第{r_idx}轮推荐过: {','.join(cats)} 等")

        # O3 优化：EpisodicMemory - 跨会话历史搭配事件
        # 业务价值：LLM 看到"用户上次采纳了黑灰通勤搭配"，本轮可推荐差异化方向或同方向延伸款
        # 压缩策略：取最近 3 条事件，每条只保留"采纳的品类+颜色+风格"
        if recent_episodes:
            episode_summaries = []
            for ep in recent_episodes[:3]:
                items = ep.get("accepted_items", [])
                style_tags = ep.get("style_tags", [])
                # 摘要：风格 + 品类+颜色（如"通勤: 上衣(黑)+下装(灰)+鞋(白)"）
                item_desc = "+".join(
                    f"{it.get('category','?')}({it.get('color','?')})"
                    for it in items[:4]  # 最多取 4 件
                )
                style_str = "/".join(style_tags[:2]) if style_tags else "?"
                episode_summaries.append(f"[{style_str}] {item_desc}")
            if episode_summaries:
                context_lines.append(f"用户历史采纳: {'; '.join(episode_summaries)}")

        # v6 工具拓展：将外部工具生成的提示（价格平衡/库存/趋势/天气）拼接到上下文
        # 每条 hint 已由 format_*_hint_for_llm 函数格式化为简短文本（≤200字）
        hints_block = ""
        if extra_hints:
            valid_hints = [h.strip() for h in extra_hints if h and h.strip()]
            if valid_hints:
                hints_block = "\n\n外部工具参考（事实性约束，优先遵守）：\n" + "\n\n".join(valid_hints)

        user_msg = (
            f"上下文：\n{chr(10).join(context_lines)}\n\n"
            f"候选搭配（共 {len(candidates[:10])} 套）：\n"
            f"{chr(10).join(candidates_desc)}\n\n"
            f"请挑选 3 套并给出理由。"
            f"{hints_block}"
        )

        try:
            # 用独立 client 调用（更宽松的超时）
            async with httpx.AsyncClient(**self._client_kwargs(LLM_SELECT_TIMEOUT)) as client:
                resp = await client.post(
                    self.api_url,
                    headers={
                        "Authorization": f"Bearer {self.api_key}",
                        "Content-Type": "application/json",
                    },
                    json={
                        "model": self.text_model,
                        "messages": [
                            {"role": "system", "content": OUTFIT_SELECT_PROMPT},
                            {"role": "user", "content": user_msg},
                        ],
                        "temperature": 0.3,  # 略高温度让理由更自然
                        "response_format": {"type": "json_object"},
                    },
                )
            if resp.status_code == 200:
                data = resp.json()
                content = data["choices"][0]["message"]["content"]
                parsed = json.loads(content)
                selected = parsed.get("selected", [])
                # 校验 idx 合法性
                valid = []
                seen_idx = set()
                for sel in selected[:3]:
                    idx = sel.get("outfit_idx")
                    if (isinstance(idx, int) and 0 <= idx < len(candidates)
                            and idx not in seen_idx):
                        valid.append({
                            "outfit_idx": idx,
                            "reason": (sel.get("reason") or "")[:50],
                        })
                        seen_idx.add(idx)
                if valid:
                    logger.info("LLM 搭配选择: 选中 %s", [v["outfit_idx"] for v in valid])
                    record_llm_call(action="select_outfits", status="success", duration_seconds=time.monotonic() - _start)
                    return valid
                logger.warning("LLM 搭配选择输出无有效 idx，降级")
                record_llm_call(action="select_outfits", status="failed", duration_seconds=time.monotonic() - _start)
                return self._rule_based_select(candidates)
            logger.error("LLM 搭配选择 API 失败: status=%s, body=%s",
                          resp.status_code, resp.text[:200])
            record_llm_call(action="select_outfits", status="failed", duration_seconds=time.monotonic() - _start)
            return self._rule_based_select(candidates)
        except Exception as e:
            logger.error("LLM 搭配选择异常，走规则降级: %s", e)
            record_llm_call(action="select_outfits", status="failed", duration_seconds=time.monotonic() - _start)
            return self._rule_based_select(candidates)

    @staticmethod
    def _rule_based_select(candidates: list[dict]) -> list[dict]:
        """搭配选择规则降级：取前 3 个 + 模板理由（LLM 不可用时使用）"""
        result = []
        for idx, outfit in enumerate(candidates[:3]):
            items = outfit.get("items", [])
            cats = [it.get("category", "?") for it in items]
            reason = f"综合相似度较高的{'+'.join(cats)}组合"
            result.append({"outfit_idx": idx, "reason": reason})
        return result

    @staticmethod
    def _compact_history_outfits(history_outfits: list[list[dict]]) -> list[str]:
        """O2 优化：压缩 history_outfits 为简洁摘要列表

        业务价值：反馈轮 ≥2 时 history 累积多套搭配详情，直接喂 LLM 会挤占上下文
        导致 Top3 选择质量下降（context rot）。压缩后保留 LLM 判断"重复方向"的
        核心信息（itemId + 品类 + 颜色），丢弃 name/price/score/image 等冗余字段。

        Args:
            history_outfits: 最近 1-2 轮的搭配列表，每个元素是一轮的 outfits

        Returns:
            每轮一个摘要字符串，如 ["上衣#123(黑)+下装#456(蓝)+鞋#789(白)"]
        """
        summaries: list[str] = []
        for round_outfits in history_outfits:
            if not round_outfits:
                summaries.append("(无推荐)")
                continue
            # 取每轮第一套搭配（用户看到的"主推"）
            first_outfit = round_outfits[0]
            items = first_outfit.get("items", [])
            parts = []
            for it in items:
                cat = it.get("category", "?")
                item_id = it.get("itemId") or it.get("item_id") or "?"
                color = it.get("color") or "?"
                parts.append(f"{cat}#{item_id}({color})")
            summaries.append("+".join(parts) if parts else "(空)")
        return summaries

    async def _react_loop_with_tools(
        self,
        system_prompt: str,
        user_msg: str,
        tools_schema: list[dict],
        tool_executor: ToolExecutorProtocol | None,
        max_rounds: int,
        fallback_result: dict,
        agent_name: str,
        record_action: str = "react",
    ) -> dict:
        """统一的 Function Call ReAct 循环（原生 tools 参数版本）

        相比 prompt-based ReAct 的改进：
        1. 工具 schema 通过 tools 参数结构化传递（不占 prompt token，且 LLM 按schema生成参数）
        2. LLM 返回 tool_calls 字段（结构化，无需 json.loads content 解析）
        3. 支持一轮多工具调用（tool_calls 数组）
        4. 工具结果以 role=tool 回喂（符合 OpenAI 协议，LLM 理解更准确）

        Args:
            system_prompt: 系统提示词（不再需要包含工具描述，工具已在 tools_schema 中）
            user_msg: 用户消息
            tools_schema: 工具 schema 列表（含 final_answer 伪工具）
            tool_executor: 工具执行器（None 时强制下一轮 final_answer）
            max_rounds: ReAct 最大轮次
            fallback_result: 降级返回值
            agent_name: 日志标识（如 "IntentAgent"）
            record_action: 监控记录的 action 名（如 "react_intent"）
        Returns:
            LLM 通过 final_answer 工具返回的结果 dict，或降级返回 fallback_result
        """
        if hasattr(tool_executor, "tool_priority"):
            names = [schema["function"]["name"] for schema in tools_schema]
            priority = await tool_executor.tool_priority(names)
            if isinstance(priority, list) and priority:
                # Retain final_answer and any unrelated tools in their original slots.
                ranked = {schema["function"]["name"]: schema for schema in tools_schema}
                ordered = iter(ranked[name] for name in priority)
                tools_schema = [next(ordered) if name in priority else schema
                                for name, schema in zip(names, tools_schema)]
                system_prompt += ("\n仅当多种工具都能解决当前问题时，按近一周有效返回与耗时优先选择："
                                  + "、".join(priority) + "。不得跳过必要核验或为此额外调用。")
        messages = [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_msg},
        ]

        _start = time.monotonic()
        try:
            async with httpx.AsyncClient(**self._client_kwargs(LLM_REACT_TIMEOUT)) as client:
                for round_num in range(1, max_rounds + 1):
                    if tool_executor is not None and hasattr(tool_executor, "before_round"):
                        if not await tool_executor.before_round():
                            return fallback_result
                    round_start = time.monotonic()
                    enhanced = tool_executor is not None and hasattr(tool_executor, "before_round")
                    payload = {
                        "model": self.text_model, "messages": messages,
                        "temperature": 0.2, "tools": tools_schema, "tool_choice": "auto",
                    }
                    if enhanced:
                        payload["max_tokens"] = 1400
                        if "qwen" in self.text_model.lower():
                            payload["enable_thinking"] = False
                        if round_num == max_rounds:
                            payload["tool_choice"] = {
                                "type": "function", "function": {"name": "final_answer"}}
                    data = {}
                    valid = False
                    try:
                        resp = await client.post(
                            self.api_url,
                            headers={
                                "Authorization": f"Bearer {self.api_key}",
                                "Content-Type": "application/json",
                            },
                            json=payload,
                        )
                        if resp.status_code == 200:
                            data = resp.json()
                            message = data["choices"][0]["message"]
                            valid = isinstance(message, dict)
                    finally:
                        if tool_executor is not None and hasattr(tool_executor, "after_round"):
                            await tool_executor.after_round(valid, time.monotonic() - round_start,
                                usage=data.get("usage") if isinstance(data, dict) else None)
                    if resp.status_code != 200:
                        logger.error("[%s] LLM API 失败(轮%d): status=%s, body=%s",
                                      agent_name, round_num, resp.status_code, resp.text[:200])
                        record_llm_call(action=record_action, status="failed",
                                        duration_seconds=time.monotonic() - _start)
                        return fallback_result

                    tool_calls = message.get("tool_calls") or []

                    # 无 tool_calls → finish_reason="stop"，尝试解析 content 为 final_answer（兼容降级）
                    if not tool_calls:
                        content = message.get("content") or ""
                        try:
                            parsed = json.loads(content)
                            # 兼容旧的 {action: "final_answer", final_answer: {...}} 格式
                            if parsed.get("action") == "final_answer":
                                logger.info("[%s] ReAct 完成(轮%d, 无tool_calls兼容解析): %s",
                                              agent_name, round_num, parsed.get("final_answer"))
                                record_llm_call(action=record_action, status="success",
                                                duration_seconds=time.monotonic() - _start)
                                return parsed.get("final_answer", parsed)
                            # 直接返回的 JSON
                            logger.info("[%s] ReAct 完成(轮%d, content直返): %s",
                                          agent_name, round_num, parsed)
                            record_llm_call(action=record_action, status="success",
                                            duration_seconds=time.monotonic() - _start)
                            return parsed
                        except (json.JSONDecodeError, TypeError):
                            # content 不是合法 JSON，强制下一轮
                            messages.append({"role": "assistant", "content": content})
                            messages.append({
                                "role": "user",
                                "content": "请调用 final_answer 工具输出最终结果，不要直接输出文本。",
                            })
                            continue

                    # 有 tool_calls → 把 assistant 消息（含 tool_calls）追加到 messages
                    # 注意：必须保留 tool_calls 字段，否则 LLM 无法关联 tool 结果
                    messages.append({
                        "role": "assistant",
                        "content": message.get("content") or "",
                        "tool_calls": tool_calls,
                    })

                    # 执行所有 tool_calls（支持一轮多工具）
                    for tc in tool_calls:
                        func = tc.get("function", {})
                        tool_name = func.get("name", "")
                        try:
                            args = json.loads(func.get("arguments") or "{}")
                        except json.JSONDecodeError:
                            args = {}

                        # final_answer → 返回
                        if tool_name == "final_answer":
                            logger.info("[%s] ReAct 完成(轮%d, final_answer): %s",
                                          agent_name, round_num, args)
                            record_llm_call(action=record_action, status="success",
                                            duration_seconds=time.monotonic() - _start)
                            return args

                        # 执行工具
                        if tool_executor is None:
                            observation = {"error": "Tool executor 不可用，请直接调用 final_answer"}
                        else:
                            try:
                                observation = await tool_executor.execute(tool_name, args)
                            except Exception as e:
                                observation = {"error": f"Tool {tool_name} 执行失败: {e}"}

                        # 回喂工具结果（role=tool，必须带 tool_call_id 关联）
                        messages.append({
                            "role": "tool",
                            "tool_call_id": tc.get("id", ""),
                            "content": json.dumps(observation, ensure_ascii=False, default=str),
                        })
                        logger.info("[%s] 轮%d: action=%s, observation=%s",
                                      agent_name, round_num, tool_name, str(observation)[:100])

            # 超过最大轮次仍无 final_answer → 降级
            logger.warning("[%s] 超过 %d 轮未调用 final_answer，降级返回",
                            agent_name, max_rounds)
            record_llm_call(action=record_action, status="failed",
                            duration_seconds=time.monotonic() - _start)
            return fallback_result
        except Exception as e:
            logger.error("[%s] ReAct 异常，走降级: %s", agent_name, e)
            record_llm_call(action=record_action, status="failed",
                            duration_seconds=time.monotonic() - _start)
            return fallback_result

    async def reflect_outfits(
        self,
        outfits: list[dict],
        user_intent: dict,
        season: str | None,
    ) -> list[dict]:
        """Reflection 自检：检查 3 套搭配的颜色协调性/风格一致性/季节匹配

        Args:
            outfits: 节点3 输出的 3 套搭配（含 items + reason）
            user_intent: {style_tags, color, scene_desc, note}
            season: 当前季节（spring/summer/autumn/winter）
        Returns:
            [{outfit_idx, pass, issues, thinking, suggested_fix}, ...]  长度 = len(outfits)
            - thinking: 质检思考过程（供下游决策 Agent 复用，避免重复分析）
            - suggested_fix: 修复建议（pass=false 时含工具调用建议）
            LLM 未配置或失败时降级为全部 pass（不阻塞主流程）
        """
        if not outfits:
            return []

        # LLM 未配置 → 降级：全部 pass
        if not self.api_url:
            return [
                {
                    "outfit_idx": i,
                    "pass": True,
                    "issues": [],
                    "thinking": "",
                    "suggested_fix": "",
                }
                for i in range(len(outfits))
            ]

        _start = time.monotonic()
        # 构造 user message
        outfits_desc = []
        for idx, outfit in enumerate(outfits):
            items_desc = []
            for it in outfit.get("items", []):
                items_desc.append(
                    f"  - {it.get('category','?')}: {it.get('name','?')} "
                    f"(颜色={it.get('color','?')}, 价格={it.get('price','?')})"
                )
            outfits_desc.append(f"搭配{idx}:\n" + "\n".join(items_desc))

        context_lines = []
        intent = user_intent or {}
        if intent.get("style_tags"):
            context_lines.append(f"用户风格诉求: {', '.join(intent['style_tags'])}")
        if intent.get("color"):
            context_lines.append(f"用户指定颜色: {intent['color']}")
        if intent.get("scene_desc"):
            context_lines.append(f"场景描述: {intent['scene_desc']}")
        if season:
            context_lines.append(f"当前季节: {season}")

        user_msg = (
            f"上下文：\n{chr(10).join(context_lines)}\n\n"
            f"候选搭配（共 {len(outfits)} 套）：\n"
            f"{chr(10).join(outfits_desc)}\n\n"
            f"请对每套搭配做 3 项质检。"
        )

        try:
            async with httpx.AsyncClient(**self._client_kwargs(LLM_REFLECT_TIMEOUT)) as client:
                resp = await client.post(
                    self.api_url,
                    headers={
                        "Authorization": f"Bearer {self.api_key}",
                        "Content-Type": "application/json",
                    },
                    json={
                        "model": self.text_model,
                        "messages": [
                            {"role": "system", "content": REFLECTION_CHECK_PROMPT},
                            {"role": "user", "content": user_msg},
                        ],
                        "temperature": 0.1,  # 低温度保证质检稳定
                        "response_format": {"type": "json_object"},
                    },
                )
            if resp.status_code == 200:
                data = resp.json()
                content = data["choices"][0]["message"]["content"]
                parsed = json.loads(content)
                results = parsed.get("results", [])
                # 校验 idx 合法性 + 补全缺失项（保留 thinking 和 suggested_fix 供决策 Agent 复用）
                valid_results = []
                for i in range(len(outfits)):
                    matched = next((r for r in results if r.get("outfit_idx") == i), None)
                    if matched:
                        valid_results.append({
                            "outfit_idx": i,
                            "pass": bool(matched.get("pass", True)),
                            "issues": list(matched.get("issues") or []),
                            # 保留质检思考过程和修复建议，供决策 Agent 直接复用
                            "thinking": str(matched.get("thinking") or ""),
                            "suggested_fix": str(matched.get("suggested_fix") or ""),
                        })
                    else:
                        valid_results.append({
                            "outfit_idx": i,
                            "pass": True,
                            "issues": [],
                            "thinking": "",
                            "suggested_fix": "",
                        })
                logger.info("Reflection 自检: %s",
                             [(r["outfit_idx"], r["pass"], bool(r.get("thinking"))) for r in valid_results])
                record_llm_call(action="reflect", status="success", duration_seconds=time.monotonic() - _start)
                return valid_results
            logger.error("Reflection 自检 API 失败: status=%s, body=%s",
                          resp.status_code, resp.text[:200])
            record_llm_call(action="reflect", status="failed", duration_seconds=time.monotonic() - _start)
            return self._rule_based_reflect(outfits)
        except Exception as e:
            logger.error("Reflection 自检异常，走规则降级: %s", e)
            record_llm_call(action="reflect", status="failed", duration_seconds=time.monotonic() - _start)
            return self._rule_based_reflect(outfits)

    @staticmethod
    def _rule_based_reflect(outfits: list[dict]) -> list[dict]:
        """Reflection 规则降级：全部 pass（LLM 不可用时不阻塞主流程）"""
        return [
            {
                "outfit_idx": i,
                "pass": True,
                "issues": [],
                "thinking": "",
                "suggested_fix": "",
            }
            for i in range(len(outfits))
        ]

    async def react_feedback(
        self,
        note: str,
        prev_state_summary: dict,
        tool_executor: ToolExecutorProtocol | None = None,
        max_rounds: int = 3,
    ) -> dict:
        """ReAct 模式处理反馈自然语言备注

        Args:
            note: 用户在 feedback 接口提交的自然语言备注
            prev_state_summary: 上一轮 state 摘要（style_tags/color/categories/shop_id/prev_outfits 等）
            tool_executor: Tool 执行器（实现 ToolExecutorProtocol，含 update_user_preference/get_item_details/search_items）
            max_rounds: ReAct 最大轮次（默认 3）
        Returns:
            结构化指令 dict（action/dislike_colors/want_style_tags/target_category 等）
            LLM 未配置或失败时降级为 parse_feedback 的规则解析
        """
        # LLM 未配置 → 降级走原 parse_feedback
        if not self.api_url:
            return self._rule_based_parse(note)

        # 构造上下文
        context_lines = []
        if prev_state_summary.get("style_tags"):
            context_lines.append(f"当前风格: {', '.join(prev_state_summary['style_tags'])}")
        if prev_state_summary.get("color"):
            context_lines.append(f"当前颜色: {prev_state_summary['color']}")
        if prev_state_summary.get("categories"):
            context_lines.append(f"当前品类: {', '.join(prev_state_summary['categories'])}")
        if prev_state_summary.get("shop_ids"):
            context_lines.append(f"当前店铺 ID: {prev_state_summary['shop_ids']}")
        if prev_state_summary.get("scene_desc"):
            context_lines.append(f"当前场景: {prev_state_summary['scene_desc']}")
        # 上一轮推荐的商品 ID 列表（供 LLM 决定是否调 get_item_details）
        prev_items = []
        for index, outfit in enumerate((prev_state_summary.get("prev_outfits") or [])[:3]):
            for it in outfit.get("items", []):
                iid = it.get("itemId") or it.get("item_id")
                if iid:
                    prev_items.append({"outfit_index": index, "itemId": iid, "category": it.get("category"), "name": it.get("name")})
        if prev_items:
            context_lines.append(f"上一轮推荐商品: {prev_items}")

        user_msg = (
            f"上下文：\n{chr(10).join(context_lines)}\n\n"
            f"用户备注：{note}\n\n"
            f"请用 ReAct 模式处理（最多 {max_rounds} 轮）。"
            f"根据用户备注自主决定调用哪些工具，最后调用 final_answer 输出解析结果。"
        )

        # 调用统一 Function Call ReAct 循环
        result = await self._react_loop_with_tools(
            system_prompt=REACT_FEEDBACK_PROMPT,
            user_msg=user_msg,
            tools_schema=FEEDBACK_TOOLS_SCHEMA,
            tool_executor=tool_executor,
            max_rounds=max_rounds,
            fallback_result=self._rule_based_parse(note),
            agent_name="FeedbackAgent",
            record_action="react_feedback",
        )

        # 补全缺失字段 new_style_tags / dislike_styles / preferred_price_range
        result.setdefault("action", "regenerate_all")
        result.setdefault("target_category", None)
        result.setdefault("outfit_index", None)
        result.setdefault("item_index", None)
        result.setdefault("dislike_colors", [])
        result.setdefault("dislike_styles", [])
        result.setdefault("preferred_price_range", None)
        result.setdefault("dislike_item_ids", [])
        result.setdefault("want_style_tags", [])
        result.setdefault("new_style_tags", [])
        result.setdefault("reason", note[:50])
        return result

    async def react_intent(
        self,
        user_input: dict,
        tool_executor: ToolExecutorProtocol | None = None,
        max_rounds: int = 5,
    ) -> dict:
        """意图理解子 Agent：用 ReAct 模式让 LLM 自主决定调用哪些意图理解工具（场景 2）

        LLM 根据用户输入语义自主决定调用顺序和次数：
        - note 非空 → 调 parse_note 解析备注
        - 场景明确 → 调 rewrite_query_hyde 改写查询
        - 有照片 → 调 analyze_user_photo 分析视觉特征
        - has_picked_items=false 且 season_hint 为空 → 调 get_weather_season 推导当前季节
          （项目逻辑"优先推荐当季商品"，风格标签如"商务""休闲"不携带季节信息，必须调天气推导）
        - has_picked_items=true 或 season_hint 非空 → 跳过 get_weather_season
          （已选定商品时商品本身隐含季节属性；用户指定季节时尊重用户意图直接用指定季节）
        - 最终必须调 encode_query_vector 生成向量

        Args:
            user_input: 用户原始输入，含字段：
                - style_tags: list[str] 风格标签
                - scene_desc: str | None 场景描述
                - color: str | None 主色调（英文）
                - note: str | None 自然语言备注
                - has_photo: bool 是否上传照片
                - photo_session_key: str | None 照片会话 Key
                - season_hint: str | None 季节线索（如"夏日""冬天"）；非空时跳过天气工具
                - has_picked_items: bool 是否从衣橱/购物车/订单选定了部分商品；true 时跳过天气工具
                - user_id: int | None 用户 ID
            tool_executor: IntentToolExecutor 实例（实现 ToolExecutorProtocol）
            max_rounds: ReAct 最大轮次（默认 5）
        Returns:
            意图理解结果 dict，含字段：
                - query_text: str 最终检索文本
                - query_vector: list[float] | None 向量（未生成时 None）
                - style_tags: list[str] 合并后的风格
                - color: str | None 合并后的颜色
                - scene_desc: str | None 透传或解析的场景
                - season: str 季节（spring/summer/autumn/winter/auto）
                - user_visual_profile: dict | None 视觉特征
            LLM 未配置或失败时降级返回 user_input 原始字段
        """
        # LLM 未配置 → 降级返回原始输入
        if not self.api_url:
            logger.info("[IntentAgent] LLM 未配置，降级返回原始 user_input")
            return self._fallback_intent_result(user_input)

        # 构造上下文
        style_tags = list(user_input.get("style_tags") or [])
        scene_desc = user_input.get("scene_desc")
        color = user_input.get("color")
        note = user_input.get("note")
        has_photo = bool(user_input.get("has_photo"))
        photo_session_key = user_input.get("photo_session_key")
        season_hint = user_input.get("season_hint")

        context_lines = [
            f"- style_tags: {style_tags}",
            f"- scene_desc: {scene_desc or ''}",
            f"- color: {color or ''}",
            f"- note: {note or ''}",
            f"- has_photo: {has_photo}",
            f"- photo_session_key: {photo_session_key or ''}",
            f"- season_hint: {season_hint or ''}",
            f"- has_picked_items: {bool(user_input.get('has_picked_items'))}",
        ]
        user_msg = (
            f"用户输入字段：\n{chr(10).join(context_lines)}\n\n"
            f"请用 ReAct 模式处理（最多 {max_rounds} 轮）。"
            f"根据用户输入语义自主决定调用哪些工具，最后必须调用 encode_query_vector 生成向量，"
            f"然后调用 final_answer 输出最终结果。"
        )

        # 用 format 填充 max_rounds 到 prompt
        system_prompt = INTENT_REACT_PROMPT.format(max_rounds=max_rounds)

        # 调用统一 Function Call ReAct 循环
        result = await self._react_loop_with_tools(
            system_prompt=system_prompt,
            user_msg=user_msg,
            tools_schema=INTENT_TOOLS_SCHEMA,
            tool_executor=tool_executor,
            max_rounds=max_rounds,
            fallback_result=self._fallback_intent_result(user_input),
            agent_name="IntentAgent",
            record_action="react_intent",
        )

        # 补全缺失字段（LLM 可能漏字段）
        result.setdefault("query_text", "")
        result.setdefault("query_vector_provided", False)
        result.setdefault("style_tags", style_tags)
        result.setdefault("color", color)
        result.setdefault("scene_desc", scene_desc)
        result.setdefault("season", "auto")
        result.setdefault("user_visual_profile", None)
        return result

    @staticmethod
    def _fallback_intent_result(user_input: dict) -> dict:
        """意图理解子 Agent 降级：拼 query_text + 不生成向量（让调用方自己编码）

        LLM 未配置/异常时调用，保证主流程不阻塞。
        """
        style_tags = list(user_input.get("style_tags") or [])
        # 扁平化 style_tags（LLM 可能返回嵌套 list 如 [['约会']]）
        flat_style_tags: list[str] = []
        for s in style_tags:
            if isinstance(s, list):
                flat_style_tags.extend(str(x) for x in s if x)
            elif s:
                flat_style_tags.append(str(s))
        style_tags = flat_style_tags

        scene_desc = user_input.get("scene_desc")
        color = user_input.get("color")
        # color 统一为 list[str]（用户输入可能是 list，LLM 可能返回 str 或嵌套 list）
        if isinstance(color, str):
            color_list = [color] if color else []
        elif isinstance(color, list):
            color_list = []
            for c in color:
                if isinstance(c, list):
                    color_list.extend(str(x) for x in c if x)
                elif c:
                    color_list.append(str(c))
        else:
            color_list = []

        # 拼 query_text（与原节点1 逻辑一致）
        parts = style_tags + ([scene_desc] if scene_desc else []) + color_list
        query_text = " ".join(p for p in parts if p) if parts else "休闲 日常"

        return {
            "query_text": query_text,
            "query_vector_provided": False,
            "style_tags": style_tags,
            "color": color_list if color_list else None,
            "scene_desc": scene_desc,
            "season": "auto",
            "user_visual_profile": None,
        }

    async def react_select_outfits(self, candidates, user_intent, tool_executor, **context):
        """Choose only existing candidate indexes after bounded read-only tool use."""
        fallback = {"choices": [{"outfit_idx": i, "reason": ""}
                                for i in range(min(3, len(candidates)))]}
        result = await self._outfit_tool_loop(
            {"candidates": candidates, "intent": user_intent, "context": context},
            tool_executor, "select", fallback,
            {"choices": {"type": "array", "items": {"type": "object", "properties": {
                "outfit_idx": {"type": "integer"}, "reason": {"type": "string"}},
                "required": ["outfit_idx", "reason"]}}},
            "选择最多三套已有候选，遵守用户颜色、风格和需购预算。禁止杜撰商品。")
        seen, choices = set(), []
        for choice in result.get("choices") or []:
            if not isinstance(choice, dict):
                continue
            idx = choice.get("outfit_idx")
            if type(idx) is int and 0 <= idx < len(candidates) and idx not in seen:
                seen.add(idx)
                choices.append({"outfit_idx": idx, "reason": str(choice.get("reason", ""))[:300]})
        return choices[:3] or fallback["choices"]

    async def react_reflect_outfits(self, outfits, user_intent, season, tool_executor):
        fallback = {"reviews": [{"outfit_idx": i, "pass": False, "issues": ["自检暂不可用"],
                                "suggested_fix": "按用户约束复核"} for i in range(len(outfits))]}
        result = await self._outfit_tool_loop(
            {"outfits": outfits, "intent": user_intent, "season": season},
            tool_executor, "reflect", fallback,
            {"reviews": {"type": "array", "items": {"type": "object", "properties": {
                "outfit_idx": {"type": "integer"}, "pass": {"type": "boolean"},
                "issues": {"type": "array", "items": {"type": "string"}},
                "suggested_fix": {"type": "string"}},
                "required": ["outfit_idx", "pass", "issues", "suggested_fix"]}}},
            "检查每套搭配的协调性、季节与用户明确要求。仅评价已有索引，证据不足应指出。")
        # Unavailable self-check is a technical failure, not evidence that every outfit is bad.
        if result is fallback:
            return []
        indexed = {}
        for row in result.get("reviews") or []:
            if not isinstance(row, dict):
                continue
            idx = row.get("outfit_idx")
            if type(idx) is int and 0 <= idx < len(outfits) and type(row.get("pass")) is bool:
                indexed[idx] = {"outfit_idx": idx, "pass": row["pass"],
                                "issues": [str(v)[:200] for v in row.get("issues", [])][:5],
                                "suggested_fix": str(row.get("suggested_fix", ""))[:300]}
        return [indexed.get(i, fallback["reviews"][i]) for i in range(len(outfits))]

    async def _outfit_tool_loop(self, context, executor, phase, fallback, properties, instruction):
        schemas = [s for s in DECISION_TOOLS_SCHEMA
                   if s.get("function", {}).get("name") in {
                       "get_item_details", "call_price_balance", "call_trending_styles",
                       }]
        schemas.append({"type": "function", "function": {"name": "final_answer",
                        "description": "输出最终结果", "parameters": {
                        "type": "object", "properties": properties, "required": list(properties)}}})
        # Database annotations and storage metadata do not help semantic selection.
        compact = dict(context)
        for key in ("candidates", "outfits"):
            if key in compact:
                compact[key] = [
                    {"items": [{k: it.get(k) for k in ("itemId", "name", "category", "color",
                                "price", "source", "isMain", "styleTags") if it.get(k) is not None}
                               for it in row.get("items", [])],
                     "score": row.get("score"), "reason": str(row.get("reason", ""))[:150]}
                    for row in compact[key][:10]]
        try:
            return await asyncio.wait_for(self._react_loop_with_tools(
                system_prompt=instruction + "商品 price 的单位为分，展示元时必须除以100。"
                              "已有候选的商品和价格为可信数据，仅缺少事实时查询工具。"
                              "最多两轮查询后必须终答，理由用一句话。",
                user_msg=json.dumps(compact, ensure_ascii=False, default=str),
                tools_schema=schemas, tool_executor=executor, max_rounds=3,
                fallback_result=fallback, agent_name=phase, record_action="react_" + phase),
                timeout=22)
        except asyncio.TimeoutError:
            if executor is not None and hasattr(executor, "audit"):
                await executor.audit("model", "phase_timeout")
            return fallback

    async def react_decision(
        self,
        outfits: list[dict],
        user_intent: dict,
        reflection_results: list[dict],
        tool_executor: ToolExecutorProtocol | None = None,
        max_rounds: int = 3,
    ) -> dict:
        """搭配决策子 Agent：基于 Reflection 结果自主决定下一步动作（场景 1）

        LLM 根据 Reflection 结果自主决定：
        - 所有搭配 PASS → accept=true 保留全部
        - 部分搭配 FAIL → 调 re_search/get_item_details 找替代品
        - 价格不协调 → 调 call_price_balance 验证
        - 风格过时 → 调 search_fashion_trend 获取当地当季潮流参考

        Args:
            outfits: 当前 Top3 搭配列表（每套含 items + reason）
            user_intent: 用户意图 dict（style_tags/color/scene_desc/season 等）
            reflection_results: Reflection 质检结果列表（每套含 pass/issues）
            tool_executor: DecisionToolExecutor 实例
            max_rounds: ReAct 最大轮次（默认 3）
        Returns:
            决策结果 dict，含字段：
                - accept: bool 是否接受当前搭配
                - outfit_indexes_to_keep: list[int] 保留的搭配索引
                - new_items_by_outfit: dict 替换的搭配（key=索引 str, value=items list）
                - reason: str 决策原因
            LLM 未配置或失败时降级返回 accept=true（保留原结果）
        """
        # LLM 未配置 → 降级接受原结果
        if not self.api_url:
            logger.info("[DecisionAgent] LLM 未配置，降级接受原结果")
            return self._fallback_decision_result(len(outfits))

        # 构造上下文
        # reflection_json 含 thinking + suggested_fix，放宽到 2500 字符避免截断修复建议
        system_prompt = DECISION_REACT_PROMPT.format(
            outfits_json=json.dumps(outfits, ensure_ascii=False, default=str)[:2000],
            user_intent_json=json.dumps(user_intent, ensure_ascii=False, default=str)[:500],
            reflection_json=json.dumps(reflection_results, ensure_ascii=False)[:2500],
            max_rounds=max_rounds,
        )
        user_msg = (
            f"请根据 Reflection 的 thinking 和 suggested_fix 决定下一步动作（最多 {max_rounds} 轮）。"
            f"注意：不要重新分析搭配问题，直接按 suggested_fix 的建议调用工具。"
            f"如需替换搭配，请调用 re_search 或 get_item_details 找替代品，最后调用 final_answer 输出决策结果。"
        )

        # 调用统一 Function Call ReAct 循环
        result = await self._react_loop_with_tools(
            system_prompt=system_prompt,
            user_msg=user_msg,
            tools_schema=[t for t in DECISION_TOOLS_SCHEMA if t["function"]["name"] != "search_fashion_trend"],
            tool_executor=tool_executor,
            max_rounds=max_rounds,
            fallback_result=self._fallback_decision_result(len(outfits)),
            agent_name="DecisionAgent",
            record_action="react_decision",
        )

        # 补全缺失字段
        result.setdefault("accept", True)
        result.setdefault("outfit_indexes_to_keep", list(range(len(outfits))))
        result.setdefault("new_items_by_outfit", {})
        result.setdefault("reason", "Reflection 通过")
        return result

    @staticmethod
    def _fallback_decision_result(outfit_count: int) -> dict:
        """搭配决策子 Agent 降级：接受原结果（LLM 未配置/异常时调用）"""
        return {
            "accept": True,
            "outfit_indexes_to_keep": list(range(outfit_count)),
            "new_items_by_outfit": {},
            "reason": "降级接受原结果（LLM 不可用）",
        }

    @staticmethod
    def _rule_based_parse(feedback: str) -> dict:
        """规则降级解析（LLM 不可用时使用）

        覆盖最常见的反馈模式，复杂反馈默认 regenerate_all。
        支持"第N套""第N件"指代识别。
        支持 dislike_colors/want_style_tags 提取。
        """
        # 默认返回值模板（含全部新字段）
        def _empty():
            return {
                "action": "accept", "target_category": None,
                "outfit_index": None, "item_index": None,
                "reason": None, "new_style_tags": None,
                "dislike_colors": None, "want_style_tags": None,
                "dislike_styles": None, "preferred_price_range": None,
            }

        if not feedback:
            return _empty()

        text = feedback.strip()

        # ----- 提取 dislike_colors（不喜欢的颜色）-----
        # 模式："不喜欢红色" "不要粉色" "讨厌黑色" "排除蓝色"
        dislike_colors: list[str] = []
        dislike_pattern = re.compile(
            r"(?:不喜欢|不要|讨厌|排除|别要|换掉)([红黑白蓝灰卡其棕绿黄粉]+?)(?:色)?"
        )
        for m in dislike_pattern.finditer(text):
            cn_color = m.group(1) + ("色" if not m.group(1).endswith("色") else "")
            en_color = _COLOR_CN_TO_EN.get(cn_color) or _COLOR_CN_TO_EN.get(m.group(1))
            if en_color and en_color not in dislike_colors:
                dislike_colors.append(en_color)

        # ----- 提取 want_style_tags（追加风格）-----
        # 模式："来点休闲感" "想要清新" "顺便加点复古"
        want_style_tags: list[str] = []
        want_pattern = re.compile(
            r"(?:来点|想要|来些|加点|增加)([通勤休闲约会运动商务街头复古欧美亚洲正式清新保暖层次]{2,3})"
        )
        for m in want_pattern.finditer(text):
            tag = m.group(1)
            if tag in _STYLE_KEYWORDS and tag not in want_style_tags:
                want_style_tags.append(tag)

        # 满意信号
        if re.search(r"就这样|可以了|挺好的|不错|满意|ok|OK|可以", text) and not re.search(r"不满意|换|改|调整|不要|但是|不过", text):
            result = _empty()
            result["action"] = "accept"
            result["reason"] = "满意"
            result["dislike_colors"] = dislike_colors or None
            result["want_style_tags"] = want_style_tags or None
            return result

        # 中文数字映射（精修信号 + 点哪换哪共用）
        cn_num_map = {"一": 1, "二": 2, "三": 3, "1": 1, "2": 2, "3": 3}

        # 精修信号：识别"精修""还原度""效果不真实""效果不好"等
        # 用户保留同一套衣服但想提升换装图质量时触发 aitryon-refiner
        if re.search(r"精修|还原度|效果不真实|效果不好|效果差|提升.*效果|清晰度", text):
            outfit_idx = None
            outfit_match_refine = re.search(r"第\s*([一二三123])\s*套", text)
            if outfit_match_refine:
                outfit_idx = cn_num_map.get(outfit_match_refine.group(1)) - 1
            return {
                "action": "refine",
                "target_category": None,
                "outfit_index": outfit_idx, "item_index": None,
                "reason": text[:50],
                "new_style_tags": None,
                "dislike_colors": dislike_colors or None,
                "want_style_tags": want_style_tags or None,
                "dislike_styles": None, "preferred_price_range": None,
            }

        # 点哪换哪：识别"第N套"或"第N件"
        outfit_match = re.search(r"第\s*([一二三123])\s*套", text)
        item_match = re.search(r"第\s*([一二三123])\s*件", text)

        # 查找品类关键词
        target_cat = None
        for category in _CATEGORY_KEYWORDS:
            if category in text:
                target_cat = category
                break

        if item_match or (outfit_match and target_cat):
            outfit_idx = cn_num_map.get(outfit_match.group(1)) - 1 if outfit_match else None
            item_idx = cn_num_map.get(item_match.group(1)) - 1 if item_match else None
            return {
                "action": "replace_single",
                "target_category": target_cat,
                "outfit_index": outfit_idx,
                "item_index": item_idx,
                "reason": text[:50],
                "new_style_tags": None,
                "dislike_colors": dislike_colors or None,
                "want_style_tags": want_style_tags or None,
                "dislike_styles": None, "preferred_price_range": None,
            }

        # 替换具体品类（未指定第几套）
        if target_cat and re.search(r"换|改|不要|不喜欢|换掉", text):
            return {
                "action": "replace",
                "target_category": target_cat,
                "outfit_index": None, "item_index": None,
                "reason": text[:50],
                "new_style_tags": None,
                "dislike_colors": dislike_colors or None,
                "want_style_tags": want_style_tags or None,
                "dislike_styles": None, "preferred_price_range": None,
            }

        # 风格调整（"想要更X"模式，识别为 adjust_style）
        for kw in _STYLE_KEYWORDS:
            if kw in text and re.search(r"更|换成|调|改成", text):
                return {
                    "action": "adjust_style",
                    "target_category": None,
                    "outfit_index": None, "item_index": None,
                    "reason": text[:50],
                    "new_style_tags": [kw],
                    "dislike_colors": dislike_colors or None,
                    "want_style_tags": want_style_tags or None,
                    "dislike_styles": None, "preferred_price_range": None,
                }

        # 默认全部重来
        return {
            "action": "regenerate_all",
            "target_category": None,
            "outfit_index": None, "item_index": None,
            "reason": text[:50],
            "new_style_tags": None,
            "dislike_colors": dislike_colors or None,
            "want_style_tags": want_style_tags or None,
            "dislike_styles": None, "preferred_price_range": None,
        }

    @staticmethod
    def _rule_based_parse_note(note: str) -> dict:
        """note 规则降级解析（LLM 不可用时使用）

        关键词匹配覆盖最常见场景，识别不到的字段返回 None。
        """
        if not note:
            return {"style_tags": None, "color": None, "categories": None,
                    "scene": None, "shop_name": None}

        text = note.strip()

        # 颜色匹配（中文→英文）
        color = None
        for cn, en in _COLOR_CN_TO_EN.items():
            if cn in text:
                color = en
                break

        # 品类匹配（先匹别名"连衣裙/旗袍/连体衣/成套衣服"等→"全身套装"，"半身裙/长裙/短裙"→"下装"，再匹配标准品类）
        categories_set: set[str] = set()
        for alias, std_cat in _CATEGORY_ALIASES.items():
            if alias in text:
                categories_set.add(std_cat)
        for c in _CATEGORY_KEYWORDS:
            if c in text:
                categories_set.add(c)
        # 保持顺序：按 _CATEGORY_KEYWORDS 顺序输出
        categories = [c for c in _CATEGORY_KEYWORDS if c in categories_set] or None

        # 风格匹配
        style_tags = [s for s in _STYLE_KEYWORDS if s in text] or None

        # 场景简述：取备注前 20 字作为 scene 兜底
        scene = text[:20] if text else None

        # 店铺名：简单提取"在 XXX 店铺"模式
        shop_name = None
        m = re.search(r"在\s*([A-Za-z\u4e00-\u9fa5]+)\s*店铺", text)
        if m:
            shop_name = m.group(1)

        return {
            "style_tags": style_tags,
            "color": color,
            "categories": categories,
            "scene": scene,
            "shop_name": shop_name,
        }

    async def close(self):
        # 同时关闭 _client 和 _hyde_client，避免 httpx.AsyncClient 资源泄漏
        # 场景 B：同时关闭 _vision_client（图像理解专用 client）
        await self._client.aclose()
        await self._hyde_client.aclose()
        await self._vision_client.aclose()
