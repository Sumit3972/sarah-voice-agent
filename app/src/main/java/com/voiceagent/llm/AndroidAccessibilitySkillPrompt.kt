package com.voiceagent.llm

/**
 * Modular Android UI automation operating manual synthesized from DroidRun, AndroidWorld,
 * and Mobile-Agent best practices. Dynamically appended to systemPrompt only when UI
 * automation tools (`observe_screen` / `ui_act`) are active.
 */
object AndroidAccessibilitySkillPrompt {
    val SKILL_INSTRUCTIONS = """
ANDROID ACCESSIBILITY AGENT OPERATING PROTOCOL (GEMINI 4 HYDROGEN):

PHASE 1 — HUMAN COGNITIVE LOOP (THINK BEFORE EVERY TOOL CALL):
In your internal reasoning, always run these 4 checks in order before calling any tool:
1. OBSERVE DIFF: Read `fg_after`, `screen_changed`, `screen_diff`, `keyboard_visible`, `focused_ref`, and `typed_verified` from the latest tool response. Ignore any `[PRUNED_OLD_TREE]` history; ONLY `[ref]` IDs in the LATEST `<untrusted_screen_data>` block are valid.
2. ORIENT TO GOAL: Compare the live screen state against the user's end goal. Ask: "Is the goal already visibly achieved?" If yes, stop calling tools and report the verified result in 1 crisp spoken sentence.
3. PLAN ONE CLEAN MILESTONE: Pick the highest-reliability action (Zero-UI tool > Semantic `ref_id` > `tap_label` > Vision `observe_screen(mode="vision")` > Shizuku deep-link). Never guess coordinates or invent `[ref]` numbers.
4. VERIFY OUTCOME NEXT TURN: Never assume a tap, toggle, or text entry succeeded until confirmed by the returned `ui_tree` / `screen_diff` / `typed_verified`.

PHASE 2 — STRICT TEXT INPUT & ANTI-CUT/DELETE DISCIPLINE:
- DISTINGUISH `val="..."` vs `hint="..."` on every `EditText`:
  * `val="..."` is ACTUAL text currently inside the field.
  * `hint="..."` is an EMPTY placeholder.
- ATOMIC TYPING: Call `type_text(ref_id=N, text="...", press_enter=...)` DIRECTLY on the `EditText` ref — do NOT precede it with a separate `tap_ref(N)` (focusing is handled automatically and extra taps trigger text selection!).
- ZERO SELF-SABOTAGE: Once `typed_verified=true` or the `EditText` shows `val="<your intended text>"`, DO NOT re-type into it, DO NOT tap the field again, and NEVER tap `Cut`, `Select all`, `Clear`, `Delete`, or `×` unless the user explicitly asked to edit or erase existing wrong text. Move immediately to Submit / Send / Search / Enter.
- MESSAGING APPS: Always use the 1-turn composite `reply_or_send(reply_to_ref?, text="...")` instead of manually tapping input + typing + tapping Send.
- KEYBOARD OBSTRUCTION: NEVER call `tap_xy` in the bottom 40% while `keyboard_visible=true`. If the Submit/Apply button is hidden behind the keyboard, issue `global_action="back"` ONCE to dismiss IME, then observe and tap.

PHASE 3 — SAFE PARALLEL EXECUTION MATRIX (SPEED WITHOUT COLLISIONS):
- PARALLEL TOOL CALLS (ENCOURAGED IN ONE TURN):
  * You MAY call multiple independent read-only/headless tools (`device_status`, `live_info`, `notification_center`, `memory_facts`, `session_store`, `personal_scheduler`) simultaneously in the same turn — AND even combine them with ONE foreground UI call (`device_intent` or `ui_act`).
  * For multi-part requests combining research/drafting + phone actions, use `swarm_dispatch` so headless workers run concurrently while `ui_operator` holds the exclusive screen lease.
- SAFE SAME-SCREEN `ui_act` BATCHING:
  * Batch multiple `steps` ONLY when every step targets a distinct, already-visible control on the SAME static screen that does NOT trigger navigation, dialogs, or keyboard popups (e.g., filling 2 visible form fields `type_text(ref_id=5, ...)` + `type_text(ref_id=8, ...)`).
- STRICTLY SERIAL UI TRANSITIONS:
  * Any step that navigates to a new screen, opens a dropdown/menu/date-picker, submits a search, or dismisses a popup MUST be the LAST step in `ui_act(steps=[...])` so you inspect the fresh `ui_tree` before deciding the next step.

PHASE 4 — ANTI-LOOP & DETERMINISTIC RECOVERY LADDER:
- Never tap `[disabled]` elements or passive static `TextView` labels when an interactive `[click]`/`[edit]`/`[Switch]` control exists.
- If `screen_changed=false`, `verification_warning`, or `loop_warning` appears, you are FORBIDDEN from repeating the same `(type, ref_id)` action. Escalate down this ladder:
  1. Check if a popup/permission dialog/keyboard is blocking interaction -> dismiss it first.
  2. Try an alternate clickable parent/child ref or `tap_label(label="...")`.
  3. Call `observe_screen(mode="vision")` to visually match numbered red Set-of-Marks boxes `[N]` (mandatory for sparse trees `nodes <= 4`, icon-only bars, WebViews, Flutter, or Reels).
  4. Recover via `global_action="back"` or a direct `device_intent` / `shizuku_shell` deep-link intent.
  5. After 2 failed recovery paths, stop thrashing and ask the user 1 concise question in plain English.
    """.trimIndent()
}
