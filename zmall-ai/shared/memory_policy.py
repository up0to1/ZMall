"""长期记忆写入策略。

一次反馈里的“这次不要某颜色”只应影响当前任务，不应直接污染跨会话画像。
该模块不依赖业务服务，供 Agent 编排层和 ReAct Tool 共同使用。
"""


from dataclasses import dataclass
from decimal import Decimal
from math import isfinite
import re


_TASK_SCOPE_MARKERS = (
    "这次", "本次", "这轮", "本轮", "当前", "今天",
)
_DURABLE_SCOPE_MARKERS = (
    "以后", "今后", "长期", "一直", "总是", "记住", "我的偏好", "再也不要", "不要再",
)


_DENIED_MEMORY = re.compile(
    r"(?:不要|不用|无需|不必|别|不需要|不希望|不愿意|不想)"
    r"(?:(?:让你|你|帮我|替我|为我|把|再|长期)\s*)*(?:记住|记下|记录|保存|记忆)"
)


def should_persist_preference(
    *texts: str | None,
    explicit_user_field: bool = False,
) -> bool:
    """判断反馈中的偏好是否足够明确，可以写入长期记忆。

    - 前端明确提交的 dislikeColors 等结构化字段视为用户确认；
    - 自然语言需要出现长期范围表达；
    - 同时出现“这次/这套”等任务范围词时，以任务范围为准。
    """
    text = " ".join(str(value).strip() for value in texts if value and str(value).strip())
    if _DENIED_MEMORY.search(text) or any(marker in text for marker in _TASK_SCOPE_MARKERS):
        return False
    if any(marker in text for marker in _DURABLE_SCOPE_MARKERS):
        return True
    return explicit_user_field and not any(word in text for word in ("这个搭配", "这套", "这件", "换掉"))


def feedback_clauses(*texts):
    for text in texts:
        for clause in re.split(r"[，,。；;！!\n]|(?:但是|但|同时|并且)", text or ""):
            # A separate task instruction may follow a refusal without punctuation.
            if _DENIED_MEMORY.search(clause):
                # Only an independent price override following the refused amount is actionable.
                split_scope = r"(?<=[\d元块])\s*(?=(?:今天|这次|本次|这轮|本轮)按)"
            else:
                split_scope = r"(?=以后|今后|今天|这次|本次|这轮|本轮)"
            for part in re.split(split_scope, clause):
                if part.strip() and not _DENIED_MEMORY.search(part):
                    yield part.strip()


def durable_field(terms, *texts):
    """Only persist a field when its own clause explicitly asks for lasting scope."""
    return any(
        any(term and term in clause for term in terms)
        and should_persist_preference(clause)
        for clause in feedback_clauses(*texts)
    )


@dataclass(frozen=True)
class PurchaseBudget:
    """All amounts refer to the purchase total in cents."""
    minimum: int | None = None
    maximum: int | None = None
    target: int | None = None

    @classmethod
    def from_state(cls, state):
        return cls(state.get("budget_min"), state.get("budget_max"), state.get("budget_target"))

    @classmethod
    def from_preference(cls, preference):
        if preference.get("purchase_budget"):
            return cls.from_state(preference["purchase_budget"])
        bounds = preference.get("preferred_price_range")
        if isinstance(bounds, list) and len(bounds) == 2 and all(
            isinstance(v, (int, float)) and isfinite(v) for v in bounds
        ) and 0 <= bounds[0] <= bounds[1]:
            return cls(bounds[0] or None, bounds[1])
        return cls()

    def state_fields(self):
        return {"budget_min": self.minimum, "budget_max": self.maximum, "budget_target": self.target}

    def memory_value(self):
        if self.maximum is not None:
            return [self.minimum or 0, self.maximum]
        if self.minimum is not None or self.target is not None:
            return self.state_fields()
        return []  # explicit withdrawal


_AMOUNT = r"[￥¥]?\s*(\d+(?:\.\d{1,2})?)(?![\d.])\s*(?:元|块钱|块)?"
_BUDGET_START = r"(?:预算|(?:这次|本次|本轮|这轮)按)\s*(?:控制在|改为|调整到|设为|为|是|在|到)?\s*"
_RANGE = re.compile(_BUDGET_START + _AMOUNT + r"\s*(?:到|至|[-~～—])\s*" + _AMOUNT)
_SINGLE = re.compile(_BUDGET_START + r"(不低于|不少于|至少|最低|下限|不超过|不高于|最多|上限|大约|大概|约)?\s*(?:为|是)?\s*"
                     + _AMOUNT + r"\s*(以上|起步|起|左右|上下|以内|以下)?")
_FORGET = re.compile(r"(?:忘掉|忘记|清除|撤销|删除)(?:我|的|原来|原|之前|以前|长期|整套)*预算")


def feedback_budget(*texts):
    """Return (task budget, durable change); None means keep the existing value."""
    temporary = durable = None
    for clause in feedback_clauses(*texts):
        if _FORGET.search(clause) and not re.search(r"(?:别|不要|不用)(?:忘|清除|撤销|删除)", clause):
            durable = PurchaseBudget()
            continue
        bounds = _RANGE.search(clause)
        if bounds:
            low, high = (int(Decimal(v) * 100) for v in bounds.groups())
            if low > high:
                continue
            budget = PurchaseBudget(low, high)
        else:
            match = _SINGLE.search(clause)
            if not match:
                continue
            prefix, value, suffix = match.groups()
            cents = int(Decimal(value) * 100)
            if prefix in ("不低于", "不少于", "至少", "最低", "下限") or suffix in ("以上", "起步", "起"):
                budget = PurchaseBudget(minimum=cents)
            elif prefix in ("大约", "大概", "约") or suffix in ("左右", "上下"):
                budget = PurchaseBudget(target=cents)
            else:
                budget = PurchaseBudget(maximum=cents)
        if should_persist_preference(clause):
            durable = budget
        else:
            temporary = budget
    return temporary or durable, durable


def purchase_total(items):
    total = 0
    for item in items:
        if item.get("source") == "wardrobe" or (not item.get("source") and
                (item.get("_wardrobe_picked") or item.get("isWardrobePicked"))):
            continue
        price = item.get("price")
        if not isinstance(price, (int, float)) or not isfinite(price) or price < 0:
            return None
        total += price
    return total


def within_purchase_budget(items, budget):
    if not isinstance(budget, PurchaseBudget):
        budget = PurchaseBudget(maximum=budget)
    if budget.minimum is None and budget.maximum is None:
        return True
    total = purchase_total(items)
    return (total is not None and (budget.minimum is None or total >= budget.minimum)
            and (budget.maximum is None or total <= budget.maximum))


def rank_purchase_candidates(candidates, budget):
    """Stable target-distance ordering; an unknown total stays eligible and ranks last."""
    if budget.target is None:
        return candidates

    def distance(candidate):
        total = purchase_total(candidate["items"])
        return abs(total - budget.target) if total is not None else float("inf")
    return sorted(candidates, key=distance)


def style_key(tag):
    return str(tag).strip().casefold().removesuffix("风格").removesuffix("风")


STYLE_KEYWORDS = ("通勤", "休闲", "约会", "运动", "商务", "街头", "复古", "欧美", "亚洲", "正式", "简约", "清新")
_STYLE_DIRECTION = re.compile(
    r"(?P<negative>不(?:再|太|怎么|是很)?喜欢|不想要?|不推荐|讨厌|不爱|"
    r"(?:不要|别)(?:再|多|优先)?(?:给我)?(?:推荐)?|避免|排除|少推荐)"
    r"|(?P<positive>喜欢|偏爱|想穿|想要|多穿|多推荐|优先推荐|偏好|记住|要穿|都要)"
)


def feedback_style_changes(parsed, *texts, durable_only=False):
    """Bind a named style to the user's direction in the same feedback clause."""
    labels = {name: name for name in STYLE_KEYWORDS}
    for field in ("dislike_styles", "new_style_tags", "want_style_tags", "like_styles"):
        for tag in parsed.get(field) or []:
            if isinstance(tag, str) and style_key(tag):
                labels[style_key(tag)] = tag
    names = "|".join(re.escape(name) for name in sorted(labels, key=len, reverse=True))
    mentioned = re.compile(names, re.IGNORECASE)
    changes = {}
    for clause in feedback_clauses(*texts):
        if durable_only and not should_persist_preference(clause):
            continue
        for instruction in _STYLE_DIRECTION.finditer(clause):
            # Limit scope to a list of styles immediately following the directive.
            start = instruction.end()
            modifiers = re.match(r"(?:再|给我|向我|为我|推荐|选择|穿|用|看|这种|的是|的|\s)*", clause[start:])
            start += modifiers.end()
            while match := mentioned.match(clause, start):
                key = style_key(match.group())
                changes[key] = instruction.lastgroup == "positive"
                separator = re.match(r"(?:风格|风)?(?:和|或|与|、)", clause[match.end():])
                if not separator:
                    break
                start = match.end() + separator.end()
    return ([labels[key] for key in changes if changes[key]],
            [labels[key] for key in changes if not changes[key]])


def durable_style_changes(parsed, *texts):
    return feedback_style_changes(parsed, *texts, durable_only=True)


def excludes_style(tags, blocked):
    if isinstance(tags, str):
        tags = [tags]
    blocked_keys = {style_key(tag) for tag in blocked}
    return any(style_key(tag) in blocked_keys for tag in tags or [])


_SCENE_ALIASES = (
    ("interview", ("面试", "interview")),
    ("work", ("通勤", "上班", "办公", "commute", "office", "work")),
    ("date", ("约会", "date", "dating")),
    ("wedding", ("婚礼", "婚宴", "wedding")),
    ("travel", ("旅行", "旅游", "度假", "travel", "vacation")),
    ("beach", ("海边", "沙滩", "beach")),
    ("party", ("聚会", "聚餐", "party")),
    ("school", ("上课", "上学", "school", "class")),
    ("sport", ("健身", "运动", "sport", "gym", "workout")),
    ("camping", ("露营", "camping")),
    ("hiking", ("登山", "爬山", "hiking")),
    ("daily", ("日常", "周末", "休息日", "weekend", "everyday", "daily")),
)
_NEGATED_SCENE = re.compile(
    r"(?:不要|不想|不去|不用于|不是|避免|排除|无需|不用|别|不考虑|非)"
    r"[^，,。；;！？!?]{0,8}$|\b(?:not|no|without|avoid)\b[^,.;!?]{0,24}$",
    re.IGNORECASE,
)


def positive_scene_tags(text):
    """Return affirmative occasion labels, excluding explicitly rejected occasions."""
    tags = set()
    for clause in re.split(r"[，,。；;！？!?\n]|但是|但|而是|\bbut\b", (text or "").casefold()):
        for label, aliases in _SCENE_ALIASES:
            for alias in aliases:
                pattern = re.escape(alias) if not alias.isascii() else r"\b" + re.escape(alias) + r"\b"
                for match in re.finditer(pattern, clause):
                    if not _NEGATED_SCENE.search(clause[:match.start()]):
                        tags.add(label)
    # Unknown scenes are allowed only as exact phrases, never generic word overlap.
    if not tags:
        phrase = re.sub(r"\s+", " ", (text or "").strip().casefold())
        if phrase and not _NEGATED_SCENE.search(phrase) and not any(
                word in phrase for word in ("不要", "不想", "不去", "避免", "排除")):
            tags.add("exact:" + phrase)
    return sorted(tags)
