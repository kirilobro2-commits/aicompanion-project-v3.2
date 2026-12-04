package com.example.aicompanion.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayDeque;

/**
 * Лента ощущений. Датчики пишут сюда КАЖДЫЙ тик (шаг 50 мс — минимальный шаг самой игры),
 * а в Gemini уходит всё накопленное с момента прошлого запроса, с отметкой «сколько мс назад».
 */
public class EventLog {
    private record Ev(long tick, String text) {}

    private final ArrayDeque<Ev> q = new ArrayDeque<>();

    public void add(long tick, String text) {
        Ev last = q.peekLast();
        if (last != null && last.text().equals(text) && tick - last.tick() < 10) return;
        q.addLast(new Ev(tick, text));
        while (q.size() > 80) q.pollFirst();
    }

    /** Отдаёт всё накопленное и очищает ленту. */
    public JsonArray drain(long nowTick) {
        JsonArray arr = new JsonArray();
        for (Ev e : q) {
            JsonObject o = new JsonObject();
            o.addProperty("ms_ago", (nowTick - e.tick()) * 50L);
            o.addProperty("event", e.text());
            arr.add(o);
        }
        q.clear();
        return arr;
    }
}
