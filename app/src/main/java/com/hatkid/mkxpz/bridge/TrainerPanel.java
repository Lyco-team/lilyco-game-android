package com.hatkid.mkxpz.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import com.hatkid.mkxpz.ui.Ui;

/**
 * The trainer menu: one tap unlocks the recollection gallery, edits gold, items
 * and levels, teleports, and opens a Ruby console. Everything is sent to the
 * running game through {@link Bridge}, so the game does not need to know it is
 * being driven and nothing is written to the save file unless the player saves.
 *
 * <p>Layout is deliberately plain framework views: the launcher has no
 * AndroidX dependency, and this dialog has to work on Android 4.4 up.
 */
public final class TrainerPanel
{
    private final Activity activity;
    private final Bridge bridge;
    private final LinearLayout body;

    private TrainerPanel(Activity activity, Bridge bridge, LinearLayout body)
    {
        this.activity = activity;
        this.bridge = bridge;
        this.body = body;
    }

    public static void show(Activity activity, Bridge bridge)
    {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(activity, 16);
        body.setPadding(pad, Ui.dp(activity, 8), pad, pad);

        TrainerPanel panel = new TrainerPanel(activity, bridge, body);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);

        AlertDialog dialog = Ui.dialog(activity)
            .setTitle("Trainer")
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create();
        panel.fill();
        dialog.show();
    }

    /** Same panel, but reading the state the game reports back first. */
    public static void showWithReport(Activity activity, Bridge bridge)
    {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(activity, 16);
        body.setPadding(pad, Ui.dp(activity, 8), pad, pad);

        TrainerPanel panel = new TrainerPanel(activity, bridge, body);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);

        AlertDialog dialog = Ui.dialog(activity)
            .setTitle("Trainer")
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create();
        panel.fill();
        dialog.show();
        panel.refresh();
    }

    private void fill()
    {
        heading("回忆 / 回想");
        action("解锁全部回想", () -> bridge.call("trainer", action("unlock_recall")),
            "已解锁全部回想");
        action("传送到回想房间", () -> {
            JSONObject reply = bridge.call("trainer-report", new JSONObject());
            JSONArray maps = reply.optJSONArray("recall_maps");
            if (maps == null || maps.length() == 0)
                throw new Bridge.BridgeException("这个游戏没有回想房间");
            int map = maps.getJSONObject(0).optInt("id", 0);
            JSONObject teleport = action("teleport");
            teleport.put("map_id", map);
            teleport.put("x", 10);
            teleport.put("y", 10);
            return bridge.call("trainer", teleport);
        }, "已传送到回想房间");

        heading("资源");
        prompt("金钱", "设为多少？", "999999", text -> {
            JSONObject a = action("set_gold");
            a.put("value", (int) Math.max(0, parse(text)));
            return a;
        }, "金钱已修改");
        prompt("物品 / 武器 / 防具", "输入 ID（物品表里的编号）", "1", text -> {
            JSONObject a = action("give_item");
            a.put("kind", "item");
            a.put("id", (int) Math.max(1, parse(text)));
            a.put("count", 99);
            return a;
        }, "已获得 99 个");

        heading("角色");
        action("全体恢复", () -> bridge.call("trainer", action("heal_party")), "队伍已恢复");

        heading("开关 / 变量");
        prompt("设置开关", "开关 ID（打开）", "", text -> {
            JSONObject a = action("set_switch");
            a.put("id", (int) Math.max(1, parse(text)));
            a.put("value", true);
            return a;
        }, "开关已打开");
        prompt("设置变量", "变量 ID:值", "10:1", text -> {
            String[] parts = text.split(":", 2);
            if (parts.length != 2)
                throw new Bridge.BridgeException("写成 变量ID:值，例如 10:1");
            JSONObject a = action("set_variable");
            a.put("id", (int) Math.max(1, parse(parts[0].trim())));
            a.put("value", (int) parse(parts[1].trim()));
            return a;
        }, "变量已修改");

        heading("调试");
        action("打开游戏调试菜单", () -> bridge.call("trainer", action("open_debug")), "已打开调试菜单");
        main("执行 Ruby", this::askRuby);
        main("读取状态", () -> run(this::report, null));
    }

    private void heading(String text)
    {
        TextView view = Ui.text(activity, text, 13, Ui.COLOR_ACCENT);
        view.setPadding(0, Ui.dp(activity, 14), 0, Ui.dp(activity, 4));
        body.addView(view);
    }

    private void action(String label, Task task, String success)
    {
        Button button = Ui.flatButton(activity, label);
        button.setAllCaps(false);
        button.setOnClickListener(v -> run(task, success));
        body.addView(button, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private interface Task
    {
        JSONObject run() throws Exception;
    }

    private interface ActionFactory
    {
        JSONObject build(String text) throws Exception;
    }

    private void prompt(String label, String title, String initial, ActionFactory factory, String success)
    {
        // The dialog itself has to be built on the UI thread; only the bridge call
        // may block, and it does so on its own worker thread.
        main(label, () -> Ui.askText(activity, title, initial, null, text -> {
            JSONObject payload;
            try {
                payload = factory.build(text);
            } catch (Exception error) {
                toast(error.getMessage() == null ? error.toString() : error.getMessage());
                return;
            }
            run(() -> bridge.call("trainer", payload), success);
        }));
    }

    /** Adds a row whose body runs on the UI thread. */
    private void main(String label, Runnable body)
    {
        Button button = Ui.flatButton(activity, label);
        button.setAllCaps(false);
        button.setOnClickListener(v -> body.run());
        this.body.addView(button, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** Runs on a worker thread: the bridge blocks until the game answers a frame. */
    private void run(Task task, String success)
    {
        new Thread(() -> {
            try {
                JSONObject reply = task.run();
                activity.runOnUiThread(() -> {
                    if (success != null)
                        Toast.makeText(activity, success, Toast.LENGTH_SHORT).show();
                    if (reply != null && reply.has("recall_switches"))
                        showReport(reply);
                });
            } catch (Exception error) {
                String message = error.getMessage() == null ? error.toString() : error.getMessage();
                activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
            }
        }, "lilyco-trainer").start();
    }

    private void refresh()
    {
        new Thread(() -> {
            try {
                JSONObject reply = bridge.call("trainer-report", new JSONObject());
                activity.runOnUiThread(() -> showReport(reply));
            } catch (Exception ignored) {
                // The report is a convenience: the buttons still work without it.
            }
        }, "lilyco-trainer").start();
    }

    private void showReport(JSONObject report)
    {
        int gold = report.optInt("gold", 0);
        JSONArray maps = report.optJSONArray("recall_maps");
        JSONArray switches = report.optJSONArray("recall_switches");
        boolean unlocked = report.optBoolean("recall_unlocked", false);
        StringBuilder text = new StringBuilder();
        text.append("金钱 ").append(gold);
        text.append(" · 开关 ").append(report.optInt("switch_total", 0));
        text.append(" · 变量 ").append(report.optInt("variable_total", 0));
        if (maps != null && maps.length() > 0) {
            text.append("\n回想房间：");
            for (int i = 0; i < maps.length(); i++) {
                JSONObject map = maps.optJSONObject(i);
                if (map == null)
                    continue;
                if (i > 0)
                    text.append("、");
                text.append(map.optString("name", "?")).append(" (#").append(map.optInt("id", 0)).append(")");
            }
            text.append(unlocked ? " · 已解锁" : " · 未解锁");
            text.append(" · ").append(switches == null ? 0 : switches.length()).append(" 个回想开关");
        }
        TextView view = Ui.text(activity, text.toString(), 12, Ui.COLOR_TEXT_DIM);
        view.setPadding(0, Ui.dp(activity, 10), 0, 0);
        body.addView(view);
    }

    private JSONObject report() throws Exception
    {
        JSONObject reply = bridge.call("trainer-report", new JSONObject());
        activity.runOnUiThread(() -> showReport(reply));
        return null;
    }

    private void askRuby()
    {
        EditText input = new EditText(activity);
        input.setSingleLine(false);
        input.setMinLines(3);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setTextColor(Color.WHITE);
        input.setHint("$game_party.gold");
        int pad = Ui.dp(activity, 16);
        input.setPadding(pad, Ui.dp(activity, 8), pad, 0);

        new AlertDialog.Builder(activity)
            .setTitle("执行 Ruby")
            .setView(input)
            .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                String code = input.getText().toString();
                if (code.trim().isEmpty())
                    return;
                new Thread(() -> {
                    try {
                        JSONObject action = action("eval");
                        action.put("code", code);
                        JSONObject reply = bridge.call("trainer", action);
                        JSONObject result = reply.optJSONObject("report") == null ? null
                            : reply.getJSONObject("report").optJSONObject("last_result");
                        String message;
                        if (result == null) {
                            message = "没有结果";
                        } else if (result.has("error") && !result.isNull("error")) {
                            message = result.optString("error");
                        } else {
                            String value = result.optString("value", "nil");
                            String output = result.optString("output", "");
                            message = output.isEmpty() ? value : output.trim() + "\n=> " + value;
                        }
                        activity.runOnUiThread(() -> Ui.dialog(activity)
                            .setTitle("Ruby")
                            .setMessage(message)
                            .setPositiveButton(android.R.string.ok, null)
                            .show());
                    } catch (Exception error) {
                        String message = error.getMessage() == null ? error.toString() : error.getMessage();
                        activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
                    }
                }, "lilyco-trainer").start();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private static JSONObject action(String name) throws Exception
    {
        JSONObject action = new JSONObject();
        action.put("action", name);
        return action;
    }

    private void toast(String message)
    {
        activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
    }

    private static long parse(String text)
    {
        try {
            return Long.parseLong(text.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /** Convenience for the drawer: is there a game to talk to right now? */
    public static boolean available(Context context, Bridge bridge)
    {
        return bridge != null && bridge.isAvailable();
    }
}
