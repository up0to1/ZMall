"""
搭配决策子 Agent 的 ReAct Tool 执行器（场景 1）

LlmClient.react_decision 调用本模块的 DecisionToolExecutor 执行 LLM 自主选择的 Tool：
  - re_search: 用新 query 重新检索 Qdrant（Reflection 发现候选池不足时调用）
  - get_item_details: 批量查询 Java 商品详情
  - call_price_balance: 调用价格平衡工具
  - call_trending_styles: 调用流行趋势工具

设计要点（与 agent_tools.ToolExecutor 保持一致）：
- DecisionToolExecutor 持有 task_id / user_id / query_vector 等上下文
- 所有 Tool 执行失败返回 {"error": ...}，不抛异常（避免中断 ReAct 循环）
- LLM 根据 Reflection 结果自主决定调用哪些工具
  例：候选池不足时调 re_search；需要价格约束时调 call_price_balance
"""
import asyncio
import logging
from app.tools.recommendation_policy import authoritative_item, category_colors, item_id
from shared.external_services.inventory_service import batch_query_stock

from app.api.deps import get_embed_client, get_java_client, get_qdrant_searcher
from shared.qdrant_client.category_mapping import to_en, to_cn
from shared.tools import call_with_check

logger = logging.getLogger(__name__)


class DecisionToolExecutor:
    """搭配决策子 Agent 的 ReAct Tool 执行器

    每次搭配决策子 Agent 运行创建一个实例，持有 task_id / query_vector 等上下文。
    LLM 通过 react_decision 调用 executor.execute(tool_name, action_input)。
    """

    def __init__(
        self,
        task_id: str | None = None,
        user_id: int | None = None,
        query_vector: list[float] | None = None,
        shop_ids: list[int] | None = None,
        season: str | None = None,
        target_gender: str | None = None,
        user_city: str | None = None,
        user_country: str | None = None,
        style_tags: list[str] | None = None,
        scene_desc: str | None = None,
    ):
        self.task_id = task_id
        self.user_id = user_id
        self.query_vector = query_vector
        self.shop_ids = shop_ids
        self.season = season
        # 性别与服装匹配：re_search 工具需透传 target_gender
        # 确保 DecisionAgent 重新检索时也走 Qdrant 硬过滤，不返回跨性别商品
        self.target_gender = target_gender
        # 时尚潮流搜索用：search_fashion_trend 工具需 city/country 做地区路由
        self.user_city = user_city
        self.user_country = user_country
        self.style_tags = style_tags or []
        self.scene_desc = scene_desc
        self.observed_items = {}
        self.allowed_ids = set()
        self.search_items = {}
        self.failed_ids = set()
        self.state = {}

    async def execute(self, tool_name: str, action_input: dict) -> dict:
        """执行 Tool

        Args:
            tool_name: re_search / get_item_details / call_price_balance /
                       call_trending_styles / search_fashion_trend
            action_input: Tool 参数 dict
        Returns:
            Tool 执行结果 dict；失败时返回 {"error": "..."}
        """
        if not isinstance(action_input, dict):
            return {"error": "工具参数必须是对象"}
        try:
            if tool_name == "re_search":
                return await self._re_search(action_input)
            if tool_name == "get_item_details":
                return await self._get_item_details(action_input)
            if tool_name == "call_price_balance":
                return await self._call_price_balance(action_input)
            if tool_name == "call_trending_styles":
                return await self._call_trending_styles(action_input)
            if tool_name == "search_fashion_trend":
                return {"error": "商城推荐仅使用商城商品资料"}
            return {"error": f"未知 Tool: {tool_name}"}
        except Exception as e:
            logger.warning("[DecisionAgent] Tool %s 执行异常: %s", tool_name, e)
            return {"error": "商城工具暂时不可用"}

    # ------------------------------------------------------------------
    # Tool 1: re_search - 重新检索 Qdrant
    # ------------------------------------------------------------------
    async def _re_search(self, action_input: dict) -> dict:
        """用新 query 重新检索 Qdrant（Reflection 发现候选池不足时调用）

        LLM 在 Reflection 发现所有候选都偏正式，需要休闲风时调用此工具。
        用新的 style_tags 重新编码向量并检索。
        """
        raw_tags = action_input.get("style_tags")
        if not isinstance(raw_tags, list) or any(not isinstance(t, str) for t in raw_tags):
            return {"error": "style_tags 必须是风格列表"}
        style_tags = [t[:30] for t in raw_tags[:8]]
        category_cn = action_input.get("category")  # 中文品类，可选
        dislike_colors = action_input.get("dislike_colors") or []
        if not isinstance(dislike_colors, list) or any(not isinstance(c, str) for c in dislike_colors):
            return {"error": "dislike_colors 必须是颜色列表"}

        if not style_tags:
            return {"error": "style_tags 为空，无法重新检索"}

        # 用新 style_tags 重新编码向量
        query_text = " ".join(style_tags)
        embed_client = await get_embed_client()
        new_vector = await embed_client.encode_text(query_text)
        if not new_vector:
            return {"error": "向量编码失败"}

        # 品类中文 → 英文
        category_en = to_en(category_cn) if category_cn else None
        if category_cn and to_cn(category_cn) not in (self.state.get("category_constraints") or []):
            return {"error": "仅可检索当前搭配品类"}
        if not category_en:
            return {"error": "请指定当前搭配品类"}

        # 调 Qdrant 检索
        searcher = await get_qdrant_searcher()
        colors, strict, excluded = category_colors(self.state, category_cn)
        results = await asyncio.to_thread(searcher.search_complementary_items,
            query_vector=new_vector,
            shop_ids=self.shop_ids,
            category=category_en,
            color=colors,
            strict_color=strict,
            season=self.season,
            dislike_colors=[c for c in dict.fromkeys(dislike_colors + excluded) if not strict or c not in (colors or [])] or None,
            target_gender=self.target_gender,  # 性别与服装匹配
            limit=5,
            score_threshold=0.3,
        )

        blocked = set(self.state.get("dislike_item_ids") or []) | self.failed_ids
        results = [r for r in results if item_id(r) not in blocked]
        self.allowed_ids.update(item_id(r) for r in results if item_id(r))
        self.search_items.update({item_id(r): r for r in results if item_id(r)})
        # 精简返回（避免 token 浪费）
        simplified = []
        for r in results[:5]:
            simplified.append({
                "itemId": r.get("item_id"),
                "category": to_cn(r.get("category")) if r.get("category") else None,
                "color": r.get("color"),
                "price": None,  # Search-index price is not authoritative.
                "shopId": r.get("shop_id"),
                "score": r.get("score"),
            })
        logger.info("[DecisionAgent] re_search: style=%s, category=%s → %d items",
                     style_tags, category_cn, len(simplified))
        return {"items": simplified}

    # ------------------------------------------------------------------
    # Tool 2: get_item_details - 批量查询 Java 商品详情
    # ------------------------------------------------------------------
    async def _get_item_details(self, action_input: dict) -> dict:
        """批量查询 Java 商品详情

        LLM 在需要确认商品细节（如具体价格、颜色、图片）时调用。
        """
        if not isinstance(action_input.get("item_ids"), list):
            return {"error": "item_ids 必须是列表"}
        item_ids = list(action_input.get("item_ids") or [])
        if not item_ids:
            return {"items": []}

        try:
            item_ids = list(dict.fromkeys(int(i) for i in item_ids))[:20]
        except (ValueError, TypeError):
            return {"error": "item_ids 必须是整数列表"}

        item_ids = [i for i in item_ids if i in self.allowed_ids and i not in self.failed_ids and i not in set(self.state.get("dislike_item_ids") or [])]
        if not item_ids:
            return {"items": [], "error": "没有可查询的商城候选"}
        simplified = [self.observed_items[i] for i in item_ids if i in self.observed_items]
        item_ids = [i for i in item_ids if i not in self.observed_items]
        if not item_ids:
            return {"items": simplified}
        java_client = await get_java_client()
        details, stocks = await asyncio.gather(java_client.get_items_by_ids(item_ids), batch_query_stock(java_client, item_ids))
        for d in details:
            iid = item_id(d) if isinstance(d, dict) else None
            if iid not in item_ids:
                continue
            source = self.search_items.get(iid) or {"itemId": iid, "category": d.get("category")}
            item = authoritative_item(source, d, stocks.get(iid))
            if item is not None:
                self.observed_items[iid] = item
                simplified.append(item)
        self.failed_ids.update(set(item_ids) - {item_id(it) for it in simplified})
        logger.info("[DecisionAgent] get_item_details: ids=%s → %d items",
                     item_ids, len(simplified))
        return {"items": simplified}

    # ------------------------------------------------------------------
    # Tool 3: call_price_balance - 价格平衡分析
    # ------------------------------------------------------------------
    async def _call_price_balance(self, action_input: dict) -> dict:
        """调用价格平衡工具

        LLM 在 Reflection 发现价格不协调（如 100 元上装配 5000 元下装）时调用。
        """
        # 延迟导入避免循环依赖
        from app.core.config import settings
        from shared.external_services.price_service import analyze_price_balance

        if not settings.price_tool_enabled:
            return {"error": "price_tool_enabled=False，价格工具未开启"}

        raw_items = action_input.get("items")
        if not isinstance(raw_items, list) or not raw_items:
            return {"error": "items 必须是非空商品对象数组"}
        normalized = []
        for item in raw_items:
            if not isinstance(item, dict):
                return {"error": "每个商品必须是包含 price 的对象"}
            price = item.get("price")
            if isinstance(price, bool):
                return {"error": "商品价格必须是非负数字，单位为分"}
            try:
                value = float(price)
            except (TypeError, ValueError):
                return {"error": "商品价格必须是非负数字，单位为分"}
            import math
            if not math.isfinite(value) or value < 0:
                return {"error": "商品价格必须是非负数字，单位为分"}
            normalized.append({**item, "price": value})

        ratio_max = settings.price_balance_ratio_max
        # This is pure local arithmetic. Sending its pre-created coroutine through
        # the remote-tool circuit gate can leave it unawaited when the gate is open.
        result = await analyze_price_balance(normalized, ratio_max=ratio_max)
        logger.info("[DecisionAgent] call_price_balance: items=%s → %s",
                    len(normalized), result.get("balance_score"))
        return result

    # ------------------------------------------------------------------
    # Tool 4: call_trending_styles - 流行趋势分析
    # ------------------------------------------------------------------
    async def _call_trending_styles(self, action_input: dict) -> dict:
        """调用流行趋势工具

        LLM 在 Reflection 发现搭配不够时尚，需要参考流行趋势时调用。
        """
        # 延迟导入避免循环依赖
        from app.core.config import settings
        from shared.external_services.trend_service import get_trending_styles

        if not settings.trend_tool_enabled:
            return {"error": "trend_tool_enabled=False，趋势工具未开启"}

        category = action_input.get("category")  # 可选品类过滤
        java_client = await get_java_client()
        embed_client = await get_embed_client()

        # 复用注册表 trending_styles 工具的统一治理（熔断/超时），
        # 失败返回 error 回喂 LLM 自主决策
        result = await call_with_check(
            "trending_styles",
            get_trending_styles(
                java_client=java_client,
                embed_client=embed_client,
                category=category,
                top_k=settings.trend_top_k,
                cluster_k=settings.trend_cluster_k,
            ),
            fallback={"trending_styles": [], "error": "趋势工具不可用（熔断/超时）"},
            timeout=10.0,
        )
        logger.info("[DecisionAgent] call_trending_styles: category=%s → %s",
                    category, result.get("trending_styles"))
        return result
