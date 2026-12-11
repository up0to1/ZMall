"""Versioned synthetic regression suite for deterministic recommendation policies.

No model, search service, customer record or network request participates. These
checks measure business-rule behavior on fixed inputs, not model accuracy.
"""
from shared.memory_policy import (PurchaseBudget, excludes_style, feedback_budget,
                                  positive_scene_tags, rank_purchase_candidates,
                                  within_purchase_budget)

VERSION = "mall-policy-v2"


def _dialogue_cases():
    """Replay feedback against labelled catalog fixtures, including wrong and repeated choices."""
    from app.services.task_checkpoint import build_task_checkpoint, hydrate_task_checkpoint
    from app.tools.nodes import _shortlist_combinations
    from app.tools.recommendation_policy import (item_ids, meets_constraints, normalize_feedback,
                                                  retain_feedback_constraints)

    def piece(number, category, color="黑色", cost=10000, style="简约"):
        return {"itemId": number, "category": category, "color": color, "price": cost,
                "styleTags": [style], "source": "mall"}

    top = piece(1, "上衣")
    shoes = [piece(2, "鞋"), piece(3, "鞋", "白色"), piece(4, "鞋", "白色", 20001),
             piece(5, "鞋", "白色", style="街头"), piece(6, "鞋", "白色"), piece(7, "鞋", "白色")]
    scenes = {2: "work", 3: "work", 4: "beach", 5: "beach", 6: "beach", 7: "interview"}
    turns = [
        ("把鞋子换成白色", [2, 4, 5, 3], "replace_single", "work", 3),
        ("不去上班，场景改成海边度假", [3, 4, 5, 6], "replan_scene", "beach", 6),
        ("不去海边，改去面试", [6, 5, 7], "replan_scene", "interview", 7),
    ]
    rows = []
    repeats = matches = conflicts = compliant = emitted = 0
    for mode in ("agent", "product"):
        anchor = {**top, "isMain": mode == "product"}
        previous = {"scene_desc": "通勤", "round": 1, "mode": mode, "budget_max": 30000,
                    "user_dislike_styles": ["街头"], "color_is_explicit": True, "color": ["黑色"],
                    "outfit_candidates": [{"items": [anchor, shoes[0]]}]}
        seen = {(1, 2)}
        for index, (text, pool, action, scene, expected_id) in enumerate(turns, 1):
            plan = normalize_feedback({}, text, None, previous)
            state = {"mode": mode, "round": index + 1, "feedback_parsed": plan,
                     "main_item_ids": [1] if mode == "product" else [], "category_constraints": ["上衣", "鞋"]}
            retain_feedback_constraints(state, previous, plan)
            choices = _shortlist_combinations([[shoes[i-2] for i in pool]], [anchor],
                                               PurchaseBudget.from_state(state), state["seen_item_ids"],
                                               plan.get("target_category"))
            chosen = next(([anchor, it] for it, in choices if meets_constraints([anchor, it], state)), [])
            actual_id = chosen[-1]["itemId"] if chosen else None
            scene_ok = scene in positive_scene_tags(state.get("scene_desc")) and scenes.get(actual_id) == scene
            if chosen:
                emitted += 1
                signature = item_ids(chosen)
                repeats += int(signature in seen)
                seen.add(signature)
                matches += int(scene_ok)
                conflicts += int("街头" in chosen[-1]["styleTags"] or chosen[-1]["color"] != "白色")
                compliant += int(sum(it["price"] for it in chosen) <= 30000)
            expected = [action, expected_id, True]
            actual = [plan["action"], actual_id, scene_ok]
            rows.append({"id": f"{mode}-turn-{index}", "name": ("商品搭配" if mode == "product" else "随心搭")
                         + f" · 第{index}轮 · {text}", "expected": expected, "actual": actual, "passed": actual == expected})
            state["outfit_candidates"] = [{"items": chosen}]
            previous = hydrate_task_checkpoint(build_task_checkpoint(state))
    metrics = [{"name": name, "numerator": count, "denominator": emitted,
                "rate": count / emitted if emitted else None}
               for name, count in (("整套重复率", repeats), ("场景匹配率", matches),
                                   ("偏好冲突率", conflicts), ("预算符合率", compliant))]
    return rows, metrics


def run_fixed_evaluation():
    def prices(*values):
        return [{"price": value, "source": "mall"} for value in values]

    candidates = [{"items": prices(p)} for p in (12000, 32000, 27000, None)]
    # Expected outputs are hand-labelled, independently of the policy functions.
    cases = [
        ("budget-ceiling", "整套金额上限（含主商品）", True,
         lambda: within_purchase_budget(prices(20000, 10000), PurchaseBudget(maximum=30000))),
        ("budget-over", "拒绝超上限一分的组合", False,
         lambda: within_purchase_budget(prices(20000, 10001), PurchaseBudget(maximum=30000))),
        ("budget-floor", "拒绝低于预算下限的组合", False,
         lambda: within_purchase_budget(prices(29999), PurchaseBudget(minimum=30000))),
        ("wardrobe", "自有衣橱不计入购买金额", True,
         lambda: within_purchase_budget([{"source": "wardrobe", "price": 90000}, *prices(25000)],
                                        PurchaseBudget(maximum=30000))),
        ("unknown-price", "硬预算时拒绝未知价格", False,
         lambda: within_purchase_budget(prices(None), PurchaseBudget(maximum=30000))),
        ("soft-target", "按目标价格距离排序，未知价置末", [32000, 27000, 12000, None],
         lambda: [c["items"][0]["price"] for c in rank_purchase_candidates(candidates, PurchaseBudget(target=30000))]),
        ("temporary-budget", "本轮预算覆盖长期预算且分开保存", [30000, 50000],
         lambda: [b.maximum for b in feedback_budget("以后预算500元，这次按300元")]),
        ("memory-denial", "明确拒绝记忆时不修改长期预算", [None, None],
         lambda: list(feedback_budget("不用记住以后预算300元"))),
        ("style-rejection", "排除明确不喜欢的风格", True,
         lambda: excludes_style(["通勤风格", "街头"], ["街头风"])),
        ("scene-negation", "排除否定场景、保留肯定场景", ["work"],
         lambda: sorted(positive_scene_tags("不要面试，适合通勤"))),
    ]
    results = []
    for code, name, expected, check in cases:
        try:
            actual = check()
            passed = actual == expected
        except Exception:
            actual = "执行异常"
            passed = False
        results.append({"id": code, "name": name, "expected": expected, "actual": actual, "passed": passed})
    dialogue, metrics = _dialogue_cases()
    results.extend(dialogue)
    passed_count = sum(row["passed"] for row in results)
    return {"dataset": VERSION, "kind": "synthetic_policy_regression", "modelEvaluated": False,
            "passed": passed_count, "total": len(results), "cases": results, "metrics": metrics}
