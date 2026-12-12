"""Deterministic constraints and user-facing evidence for mall outfit recommendations."""
import json
import math
import re

from shared.memory_policy import PurchaseBudget, excludes_style, purchase_total, within_purchase_budget
from shared.qdrant_client.category_mapping import to_cn
from shared.qdrant_client.color_mapping import normalize_color_values


def item_id(item):
    value = item.get("itemId", item.get("item_id", item.get("id")))
    try:
        if isinstance(value, bool):
            return None
        identifier = int(value)
        return identifier if identifier > 0 or (identifier < 0 and item.get("source") == "wardrobe") else None
    except (TypeError, ValueError, OverflowError):
        return None


def item_ids(items):
    return tuple(sorted(i for it in items if (i := item_id(it)) is not None))


def owned(item):
    return item.get("source") == "wardrobe" or (not item.get("source") and
        (item.get("isWardrobePicked") or item.get("_wardrobe_picked")))


def _requested_scene(text, suggested):
    """Use the last affirmative change, not the occasion being left behind."""
    text = re.sub(r"(不去[^，。；,;\n]{1,20}?)(?=改去|改成|改为)", r"\1，", text)
    for part in reversed(re.split(r"[，。；！？,;!?\n]|而是|但是", text)):
        clause = part.strip()
        if not clause or re.search(r"(?:不要|不想|不去|不用|别|避免|不是|不再|不改|不换)", clause):
            continue
        change = re.search(r"(?:改成|改为|换成|换为|调整为|改去|换到|用于|适合|去)(.{1,40})", clause)
        if change and re.search("面试|通勤|约会|婚礼|度假|旅行|聚会|运动|旅游|海边|商务|校园|户外|宴会|露营|登山|上班", change[1]):
            return change[1].strip()
        if isinstance(suggested, str) and suggested.strip() and suggested.strip() in clause:
            return suggested.strip()
    return None


_LOCAL_ITEM = re.compile(r"(?:只|单独)?换(?:一下|掉|个|双|件|条)?(上衣|下装|鞋子?|帽子|包包?|配饰|裤子)|"
                         r"(上衣|下装|鞋子?|帽子|包包?|配饰|裤子)(?:给我)?(?:换|改)")
_LOCAL_COLOR = re.compile(r"(?:换成|换为|改成|改为|换双|换件|要|用|^)(?:一双|一件|一条)?\s*(卡其|黑|白|红|橙|黄|绿|青|蓝|紫|粉|灰|棕|米|金|银)色")


def normalize_feedback(parsed, feedback, note, previous, outfit_index=None, item_index=None):
    """Unify the two model parsers and explicit UI selectors into one plan."""
    plan = dict(parsed) if isinstance(parsed, dict) else {}
    action = plan.get("action")
    action = {"regenerate_item": "replace_single", "regenerate_outfit": "regenerate_all",
              "want_style": "adjust_style"}.get(action, action)
    if action not in {"replace_single", "replace", "regenerate_all", "adjust_style", "accept", "refine", "replan_scene"}:
        action = "regenerate_all"
    text = " ".join(x for x in (feedback, note) if isinstance(x, str))
    outfits = previous.get("outfit_candidates") or []
    category = to_cn(plan.get("target_category")) if isinstance(plan.get("target_category"), str) else None
    if item_index is not None:
        action = "replace_single"
    if action not in {"accept", "refine"}:
        if outfit_index is not None and (item_index is not None or category):
            action = "replace_single"
        elif action == "replace" or (action == "replace_single" and category):
            action = "replace_single"
    # A scene change must be grounded in the current user's words, not history.
    scene = _requested_scene(text, plan.get("new_scene_desc"))
    local = _LOCAL_ITEM.search(text)
    if local and item_index is None and action not in ("accept", "refine") and not re.search(r"(?:不|别|不要)$", text[:local.start()]):
        target = local[1] or local[2]
        category = {"鞋子": "鞋", "包包": "包", "裤子": "下装"}.get(target, target)
        action = "replace_single"
        plan.pop("item_index", None)
    plan.pop("target_color", None)
    if scene and item_index is None and not local and action not in ("accept", "refine"):
        action = "replan_scene"
        plan["new_scene_desc"] = scene.strip()[:100]
    else:
        plan.pop("new_scene_desc", None)
        if action == "replan_scene":
            action = "regenerate_all"
    if action == "replace_single":
        for clause in re.split(r"[，。；！？,;!?\n]", text):
            match = _LOCAL_COLOR.search(clause.strip())
            if match and not re.search(r"不要|不用|不想|别|避免|不换", clause):
                plan["target_color"] = match[1] + "色"
        idx = outfit_index if outfit_index is not None else plan.get("outfit_index")
        if idx is None and outfits:
            idx = 0
        plan["outfit_index"] = idx
        plan["item_index"] = item_index if item_index is not None else plan.get("item_index")
        plan["target_category"] = category
    elif outfit_index is not None:
        plan["outfit_index"] = outfit_index
    plan["action"] = action
    return plan


def retain_feedback_constraints(initial, previous, plan):
    """New scene changes retrieval intent, never silently drops hard constraints."""
    for key in ("color_is_explicit", "wardrobe_item_ids", "wardrobe_item_sources", "user_profile",
                "user_city", "user_country", "note", "color", "season", "style_tags", "user_like_colors"):
        if key in previous:
            initial[key] = previous[key]
    initial["scene_desc"] = previous.get("scene_desc")
    initial.update(PurchaseBudget.from_state(previous).state_fields())
    requested = (plan.get("want_style_tags") or []) + (plan.get("new_style_tags") or [])
    blocked = (previous.get("user_dislike_styles") or []) + (plan.get("dislike_styles") or [])
    initial["user_dislike_styles"] = [tag for tag in dict.fromkeys(blocked) if not excludes_style([tag], requested)]
    carry = [] if plan.get("action") in ("replan_scene", "adjust_style") else previous.get("want_style_tags") or []
    initial["want_style_tags"] = [tag for tag in dict.fromkeys(requested + carry)
                                  if not excludes_style([tag], initial["user_dislike_styles"])]
    initial["style_tags"] = [tag for tag in initial.get("style_tags") or []
                             if not excludes_style([tag], initial["user_dislike_styles"])]
    rejected = set(normalize_color_values(plan.get("dislike_colors")))
    overrides = {cat: value for cat, value in (previous.get("category_colors") or {}).items() if value not in rejected}
    if (plan.get("action") == "replace_single" and plan.get("target_category")
            and plan.get("target_color") and plan["target_color"] not in rejected):
        overrides[to_cn(plan["target_category"])] = plan["target_color"]
    initial["category_colors"] = overrides
    initial["dislike_item_ids"] = list(dict.fromkeys((previous.get("dislike_item_ids") or []) +
                                                       (plan.get("dislike_item_ids") or [])))
    if previous.get("round", 1) > 0:
        initial["seen_item_ids"] = set(previous.get("seen_item_ids") or ()) | {
            i for o in previous.get("outfit_candidates", []) for i in item_ids(o.get("items", []))}
    if plan.get("action") == "replan_scene":
        initial["season"] = None
        initial["note"] = None
        initial["scene_desc"] = plan["new_scene_desc"]
        initial["style_tags"] = list(plan.get("new_style_tags") or plan.get("want_style_tags") or [])
        initial["query_vector"] = None
        initial["query_text"] = None
        initial["keep_categories"] = []
        initial["recent_episodes"] = []
        initial["candidate_items_by_category"] = {}
    return initial


def category_colors(state, category):
    """A scoped override takes precedence only for this category in this task."""
    override = (state.get("category_colors") or {}).get(to_cn(category))
    blocked = normalize_color_values(state.get("user_dislike_colors"))
    if override:
        return [override], True, [c for c in blocked if c != override]
    return state.get("color"), bool(state.get("color_is_explicit", state.get("color"))), blocked


def valid_price(price):
    return type(price) in (int, float) and math.isfinite(price) and price >= 0 and price == int(price)


def authoritative_item(original, detail, stock):
    """Use current catalog data, never model/search-index values for commercial facts."""
    if not detail or item_id(original) != item_id(detail):
        return None
    if detail.get("status") != 1 and not owned(original):
        return None
    if not valid_price(detail.get("price")) and not owned(original):
        return None
    if type(stock) != int or stock < 0:
        stock = None
    if stock is not None and stock <= 0 and not owned(original):
        return None
    category = to_cn(detail.get("category"))
    if not category or category != to_cn(original.get("category")):
        return None
    # The batch item DTO has authoritative commercial fields but may omit EAV
    # attributes (the Qdrant catalog projection provides these for matching).
    tags = detail.get("styleTags") or original.get("styleTags") or original.get("style_tags") or []
    if isinstance(tags, str):
        try:
            tags = json.loads(tags)
        except ValueError:
            tags = [tags]
    if not isinstance(tags, list):
        tags = []
    return {**original, "itemId": item_id(detail), "name": detail.get("name") or "",
            "image": detail.get("image"), "price": detail.get("price") if valid_price(detail.get("price")) else 0, "category": category,
            "color": detail.get("color") or original.get("color"), "shopId": detail.get("creater", detail.get("shopId")) or original.get("shopId"),
            "styleTags": [tag for tag in tags if isinstance(tag, str)], "itemGender": detail.get("targetGender") or original.get("itemGender") or original.get("target_gender"),
            "inventoryUnknown": stock is None and not owned(original)}


def meets_constraints(items, state):
    ids = item_ids(items)
    if len(ids) != len(items) or len(set(ids)) != len(ids):
        return False
    present = {to_cn(it.get("category")) for it in items}
    required_categories = {to_cn(c) for c in (state.get("category_constraints") or ())}
    if not required_categories.issubset(present) or any(to_cn(it.get("category")) not in required_categories and not (it.get("isMain") or it.get("isWardrobePicked")) for it in items):
        return False
    required = set((state.get("main_item_ids") or [])[:1]) | set(state.get("wardrobe_item_ids") or ())
    if not required.issubset(ids):
        return False
    blocked = set(state.get("dislike_item_ids") or ())
    gender = state.get("target_gender")
    for item in items:
        protected = item.get("isMain") or item.get("isWardrobePicked") or item.get("_wardrobe_picked")
        if not protected:
            selected, strict, excluded = category_colors(state, item.get("category"))
            colors = set(normalize_color_values(selected)) if strict else set()
            disliked_colors = set(excluded)
            item_colors = set(normalize_color_values(item.get("color")))
            if item_id(item) in blocked or disliked_colors.intersection(item_colors):
                return False
            if colors and not colors.intersection(item_colors):
                return False
            if excludes_style(item.get("styleTags"), state.get("user_dislike_styles") or []):
                return False
        if gender in ("male", "female") and item.get("itemGender") in ("male", "female") and gender != item["itemGender"]:
            return False
    plan = state.get("feedback_parsed") or {}
    if plan.get("action") == "replace_single":
        for category in state.get("keep_categories") or []:
            keep = (state.get("candidate_items_by_category") or {}).get(category) or []
            if keep and not set(item_ids(keep)).issubset(ids):
                return False
        target = to_cn(plan.get("target_category"))
        if not target or not any(to_cn(it.get("category")) == target and item_id(it) not in blocked for it in items):
            return False
    from shared.outfit_common.category_validator import filter_conflicting_categories
    if len(filter_conflicting_categories(list(present))) != len(present):
        return False
    return within_purchase_budget(items, PurchaseBudget.from_state(state))


def _memory_matches(items, state):
    """Report observable matches on suggested items, not inferred model reasoning."""
    from shared.memory_policy import style_key

    profile = state.get("user_profile") or {}
    sources = profile.get("sources") or {}
    active_styles = {style_key(s) for s in state.get("style_tags") or []}
    saved_styles = {style_key(s) for s in profile.get("like_styles") or []}
    saved_colors = normalize_color_values(state.get("user_like_colors"))
    evidence = {}
    if profile.get("profile_confidence", 0) > 0:
        for color in normalize_color_values(profile.get("top_colors")):
            evidence["color", color] = sources.get("color", {}).get(color)
        for style in (profile.get("top_styles") or [])[:2]:
            evidence["style", style_key(style)] = sources.get("style", {}).get(style)

    labels = {"ITEM_VIEW": "浏览", "CART_ADD": "加购", "ORDER_PLACE": "下单", "OUTFIT_ACCEPT": "采纳"}
    saved, inferred = [], []
    for item in items:
        if (owned(item) or item.get("isMain") or item.get("isWardrobePicked") or item.get("_wardrobe_picked")
                or item.get("category") in (state.get("keep_categories") or [])):
            continue
        name = item.get("category") or "单品"
        features = [("color", c, c, c in saved_colors) for c in normalize_color_values(item.get("color"))
                    if c not in normalize_color_values(state.get("user_dislike_colors"))]
        for tag in item.get("styleTags") or []:
            key = style_key(tag)
            if key in active_styles and not excludes_style([tag], state.get("user_dislike_styles") or []):
                features.append(("style", key, tag, key in saved_styles))
        for dim, value, label, explicit in features:
            match = f"{name} · {label}"
            if explicit:
                saved.append(match)
            counts = evidence.get((dim, value)) or {}
            detail = "、".join(f"{text} {counts[k]} 条" for k, text in labels.items() if counts.get(k))
            if detail:
                related = "同色" if dim == "color" else "同风格"
                inferred.append(f"{match}（{related}记录：{detail}）")
    return list(dict.fromkeys(saved)), list(dict.fromkeys(inferred))


def explain(items, state, fallback=False):
    """Evidence only: no hidden model analysis, unsupported fit or stock claims."""
    budget = PurchaseBudget.from_state(state)
    plan = state.get("feedback_parsed") or {}
    action = plan.get("action") or "initial"
    colors = list(dict.fromkeys(c for it in items for c in normalize_color_values(it.get("color"))))
    categories = list(dict.fromkeys(it.get("category") for it in items if it.get("category")))
    preferences, behaviors = _memory_matches(items, state)
    return {
        "action": action,
        "colors": colors,
        "categories": categories,
        "scene": state.get("scene_desc"),
        "purchaseTotal": purchase_total(items),
        "budgetMin": budget.minimum, "budgetMax": budget.maximum, "budgetTarget": budget.target,
        "inventoryStatus": "not_required" if all(owned(it) for it in items) else ("unknown" if any(it.get("inventoryUnknown") for it in items) else "verified"),
        "keptCategories": state.get("keep_categories") or [],
        "preferenceMatches": preferences,
        "behaviorMatches": behaviors,
        "fallback": bool(fallback),
    }
