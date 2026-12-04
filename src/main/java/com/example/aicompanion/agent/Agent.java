package com.example.aicompanion.agent;

import com.example.aicompanion.ai.CompanionConfig;
import com.example.aicompanion.ai.GeminiClient;
import com.example.aicompanion.entity.CompanionEntity;
import com.google.gson.*;
import net.minecraft.block.*;
import net.minecraft.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.FoodComponent;
import net.minecraft.entity.mob.Angerable;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.ai.pathing.Path;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.recipe.CraftingRecipe;
import net.minecraft.recipe.Ingredient;
import net.minecraft.recipe.RecipeEntry;
import net.minecraft.recipe.RecipeType;
import net.minecraft.recipe.ShapedRecipe;
import net.minecraft.recipe.SmeltingRecipe;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.*;

/**
 * «Мозг» компаньона: раз в несколько секунд отправляет в Gemini описание ситуации,
 * получает план из действий и выполняет их тик за тиком (ходьба, добыча, крафт, стройка...).
 */
public class Agent {
    private static final int RUNNING = 0, DONE = 1, FAILED = -1;

    static class Action {
        final String type;
        final JsonObject a;
        long start = -1;
        long lastMove = 0;
        BlockPos lastPos;
        String result = "";
        int done, total, timer, navFails, skipped;
        BlockPos target;
        MineTarget mt;
        ArrayDeque<BlockPos> todo;
        Map<BlockPos, Integer> tries = new HashMap<>();
        Set<BlockPos> bad = new HashSet<>();
        Block fillBlock;
        Box avoid;
        LivingEntity huntTarget;
        ItemStack smeltResult = ItemStack.EMPTY;
        Item smeltInput;
        double fuelCredit;
        int stage, loaded;

        Action(String type, JsonObject a) { this.type = type; this.a = a; }
    }

    static class MineTarget {
        final Set<Block> blocks = new HashSet<>();
        TagKey<Block> tag;
        String label = "";

        boolean matches(BlockState s) {
            return tag != null ? s.isIn(tag) : blocks.contains(s.getBlock());
        }
    }

    private final CompanionEntity mob;
    private final EventLog log = new EventLog();
    private final Vision vision;
    private final ArrayDeque<Action> queue = new ArrayDeque<>();
    private Action current;
    private long tick;
    private long nextThink = 100;
    private long lastThink = 0;
    private boolean thinking, interrupt, paused;
    private String goal = "";
    private String notes = "";
    private final List<String> results = new ArrayList<>();
    private final List<String[]> chat = new ArrayList<>();   // {кто, текст}
    private int chatRead = 0;
    private int consecutiveFails = 0;
    private String lastError = "";
    private long lastErrorShown = -100000;
    private float reqYaw, reqPitch;               // куда смотрела голова в момент запроса (поправки look считаются от неё)
    private final ArrayDeque<long[]> traceT = new ArrayDeque<>();
    private final ArrayDeque<String> traceS = new ArrayDeque<>();
    private boolean manualBreaking;

    // ломание блока
    private BlockPos breakPos;
    private int breakProgress, breakNeeded;
    private boolean breakDrops;

    public Agent(CompanionEntity mob) { this.mob = mob; this.vision = new Vision(mob, log); }

    /** Датчики и тело пишут сюда события; уходят в Gemini с отметкой «сколько мс назад». */
    public void event(String text) { log.add(tick, text); }

    // ================================================================ публичное

    public String getGoal() { return goal; }
    public String getNotes() { return notes; }
    public void restore(String g, String n) { goal = g == null ? "" : g; notes = n == null ? "" : n; }
    public void setPaused(boolean p) { paused = p; if (p) { stopAll(); mob.getBody().releaseAll(); } }
    public boolean isPaused() { return paused; }

    public void stopAll() {
        queue.clear();
        cancelCurrent();
        mob.getBody().releaseAll();
    }

    public String status() {
        return (paused ? "[пауза] " : "") + "цель: " + (goal.isEmpty() ? "-" : goal)
                + " | действие: " + (current == null ? "нет" : current.type)
                + " | в очереди: " + queue.size() + (thinking ? " | думает" : "");
    }

    /** Игрок написал в чат. */
    public void hear(String who, String text) {
        chat.add(new String[]{who, text});
        while (chat.size() > 30) { chat.remove(0); if (chatRead > 0) chatRead--; }
        log.add(tick, "в чате написал " + who + ": " + trim(text, 80));
        interrupt = true;
        nextThink = Math.min(nextThink, Math.max(tick + 2, lastThink + 12));
    }

    // ================================================================ главный цикл

    public void tick() {
        tick++;
        if (paused) return;
        CompanionConfig cfg = CompanionConfig.get();

        // зрение и ощущения: обновляются КАЖДЫЙ тик (шаг 50 мс — минимальный шаг игры)
        vision.update(w(), tick);
        if (vision.takeThreat()) {
            interrupt = true;
            nextThink = Math.min(nextThink, Math.max(tick + 2, lastThink + 12));
        }
        if (tick % 5 == 0) sampleTrace();
        if (cfg.mobsAttackCompanion && tick % 10 == 0) aggroHostiles();

        autoEat();
        keepNearOwner(cfg);

        if (current == null && !queue.isEmpty()) {
            current = queue.poll();
            current.start = tick;
            current.lastMove = tick;
        }
        if (current != null) {
            int st;
            try {
                st = run(current);
            } catch (Exception e) {
                current.result = "ошибка: " + e.getMessage();
                st = FAILED;
            }
            if (st == RUNNING) {
                long limit = limit(current);
                if (tick - current.start > limit) {
                    current.result = "время вышло. " + current.result;
                    st = current.type.equals("collect") ? DONE : FAILED;
                }
            }
            if (st != RUNNING) finishCurrent(st);
        }

        // «руки и голова»: взгляд, клавиши, ЛКМ — каждый тик
        manualAttack();
        autoRun();
        mob.getBody().tick(tick);

        maybeThink();
    }

    /** Как у игрока: враждебные мобы замечают компаньона (в зоне видимости, без стен) и идут на него. */
    private void aggroHostiles() {
        List<HostileEntity> list = w().getEntitiesByClass(HostileEntity.class, mob.getBoundingBox().expand(16),
                e -> e.isAlive() && !(e instanceof Angerable) && e.getTarget() == null);
        for (HostileEntity e : list) {
            if (e.canSee(mob)) e.setTarget(mob);
        }
    }

    private void sampleTrace() {
        Body b = mob.getBody();
        String s = String.format(Locale.ROOT, "pos %.1f %.1f %.1f, yaw %.0f pitch %.0f, %s, прицел: %s",
                mob.getX(), mob.getY(), mob.getZ(), mob.getHeadYaw(), mob.getPitch(),
                mob.isTouchingWater() ? "в воде" : (mob.isOnGround() ? "на земле" : "в воздухе"),
                vision.lookingAt());
        traceT.addLast(new long[]{tick});
        traceS.addLast(s);
        while (traceT.size() > 8) { traceT.pollFirst(); traceS.pollFirst(); }
    }

    private JsonArray traceJson() {
        JsonArray arr = new JsonArray();
        Iterator<long[]> it = traceT.iterator();
        Iterator<String> is = traceS.iterator();
        while (it.hasNext() && is.hasNext()) {
            long t = it.next()[0];
            JsonObject o = new JsonObject();
            o.addProperty("ms_ago", (tick - t) * 50L);
            o.addProperty("state", is.next());
            arr.add(o);
        }
        return arr;
    }

    private long limit(Action a) {
        switch (a.type) {
            case "mine": return 20L * (60 + 15 * Math.max(1, intArg(a.a, "count", 1)));
            case "fill": return 20L * 600;
            case "hunt": return 20L * 90;
            case "smelt": return 20L * (40 + 12L * Math.max(1, intArg(a.a, "count", 1)));
            case "collect": return 20L * 25;
            case "wait": return 20L * 130;
            case "goto": case "follow_owner": case "give": case "place": return 20L * 60;
            default: return 20L * 30;
        }
    }

    private void finishCurrent(int st) {
        Action a = current;
        current = null;
        clearBreak();
        mob.getNavigation().stop();
        String label = a.type + describe(a.a);
        results.add("[" + label + "] " + (st == DONE ? "ОК" : "ОШИБКА") + ": " + a.result);
        while (results.size() > 8) results.remove(0);
        if (st == FAILED) {
            consecutiveFails++;
            if (consecutiveFails >= 3) rescue();
        } else {
            consecutiveFails = 0;
        }
    }

    private void cancelCurrent() {
        if (current != null) {
            current = null;
            clearBreak();
            mob.getNavigation().stop();
        }
    }

    private void rescue() {
        consecutiveFails = 0;
        PlayerEntity o = mob.getOwner();
        if (o != null && mob.squaredDistanceTo(o) > 100) {
            mob.teleport(o.getX(), o.getY(), o.getZ(), true);
            results.add("я застрял несколько раз подряд и телепортировался к игроку");
            queue.clear();
        }
    }

    private void keepNearOwner(CompanionConfig cfg) {
        if (cfg.teleportIfFarBlocks <= 0 || tick % 40 != 0) return;
        PlayerEntity o = mob.getOwner();
        if (o == null) return;
        double lim = cfg.teleportIfFarBlocks;
        if (mob.squaredDistanceTo(o) > lim * lim) {
            mob.teleport(o.getX(), o.getY(), o.getZ(), true);
            results.add("игрок был слишком далеко, я телепортировался к нему");
            queue.clear();
            cancelCurrent();
        }
    }

    private ServerWorld w() { return (ServerWorld) mob.getWorld(); }

    private String name() { return mob.getName().getString(); }

    private void say(String text) {
        if (text == null || text.isBlank()) return;
        if (text.length() > 220) text = text.substring(0, 220);
        chat.add(new String[]{name(), text});
        while (chat.size() > 30) { chat.remove(0); if (chatRead > 0) chatRead--; }
        w().getServer().getPlayerManager().broadcast(Text.literal("<" + name() + "> " + text), false);
    }

    // ================================================================ запрос к Gemini

    private void maybeThink() {
        if (thinking) return;
        if (tick < nextThink) return;
        think();
    }

    /**
     * Непрерывный цикл: как только пришёл ответ и прошла пауза thinkIntervalMs, уходит новый запрос с
     * ВСЕМ, что накопили датчики за это время (лента событий с мс-метками, след движения, свежий кадр).
     */
    private void think() {
        thinking = true;
        interrupt = false;
        lastThink = tick;
        reqYaw = mob.getHeadYaw();
        reqPitch = mob.getPitch();
        final int readTo = chat.size();
        CompanionConfig cfg = CompanionConfig.get();
        String state = buildState().toString();
        String sys = systemPrompt();
        final ServerWorld world = w();
        int[] px = cfg.sendImage ? vision.frame() : null;
        GeminiClient.askJson(sys, state, px, vision.frameW(), vision.frameH(), cfg.frameScale).thenAccept(reply ->
                world.getServer().execute(() -> onPlan(reply, readTo)));
    }

    private long nextDelay() {
        CompanionConfig cfg = CompanionConfig.get();
        return interrupt ? 2 : Math.max(2, cfg.thinkIntervalMs / 50);
    }

    private void onPlan(String reply, int readTo) {
        thinking = false;
        if (mob.isRemoved() || !mob.isAlive()) return;
        CompanionConfig cfg = CompanionConfig.get();

        if (reply == null || reply.startsWith("(")) {
            String err = reply == null ? "(нет ответа)" : reply;
            nextThink = tick + (err.contains("429") ? 20L * 12 : 20L * 30);
            PlayerEntity o = mob.getOwner();
            if (o != null && (!err.equals(lastError) || tick - lastErrorShown > 20L * 120)) {
                o.sendMessage(Text.literal("⚠ " + name() + ": " + err), false);
                lastError = err;
                lastErrorShown = tick;
            }
            return;
        }
        JsonObject obj;
        try {
            String t = reply.trim();
            int i = t.indexOf('{'), j = t.lastIndexOf('}');
            if (i < 0 || j <= i) throw new IllegalStateException("нет JSON");
            obj = JsonParser.parseString(t.substring(i, j + 1)).getAsJsonObject();
        } catch (Exception e) {
            results.add("не смог разобрать свой ответ, попробую ещё раз");
            nextThink = tick + 20;
            return;
        }
        chatRead = Math.min(readTo, chat.size());
        if (obj.has("goal") && !obj.get("goal").isJsonNull()) goal = trim(obj.get("goal").getAsString(), 300);
        if (obj.has("notes") && !obj.get("notes").isJsonNull()) notes = trim(obj.get("notes").getAsString(), 600);
        if (cfg.debug && obj.has("thought")) {
            PlayerEntity o = mob.getOwner();
            if (o != null) o.sendMessage(Text.literal("[мысль] " + obj.get("thought").getAsString()), false);
        }

        // 1) управление телом: исполняется сразу и точно каждый тик
        if (obj.has("controls") && obj.get("controls").isJsonObject()) {
            try {
                applyControls(obj.getAsJsonObject("controls"));
            } catch (Exception e) {
                results.add("controls не поняты: " + e.getMessage());
            }
        }

        // 2) готовые действия. Нет поля actions (или null) = продолжай как делал; [] = остановись.
        if (obj.has("actions") && obj.get("actions").isJsonArray()) {
            JsonArray arr = obj.getAsJsonArray("actions");
            List<Action> plan = new ArrayList<>();
            for (int i = 0; i < arr.size() && i < 8; i++) {
                try {
                    JsonObject ao = arr.get(i).getAsJsonObject();
                    String type = ao.get("type").getAsString().toLowerCase(Locale.ROOT).trim();
                    plan.add(new Action(type, ao));
                } catch (Exception ignored) { }
            }
            // то же самое действие, что уже выполняется, не перезапускаем (иначе прогресс сбрасывался бы каждый ответ)
            boolean keepCurrent = current != null && !plan.isEmpty() && current.a.equals(plan.get(0).a);
            queue.clear();
            if (!keepCurrent) cancelCurrent();
            for (int i = keepCurrent ? 1 : 0; i < plan.size(); i++) queue.add(plan.get(i));
        }
        nextThink = tick + nextDelay();
    }

    private static String trim(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }

    private String systemPrompt() {
        CompanionConfig cfg = CompanionConfig.get();
        PlayerEntity o = mob.getOwner();
        String owner = o == null ? "игрок" : o.getName().getString();
        String p = String.join("\n",
            "Ты — живой игрок в Minecraft (Java 1.21.1, выживание) по имени %name%. Ты играешь вместе с игроком %owner% как самостоятельный напарник: сам добываешь ресурсы, крафтишь, строишь, дерёшься, живёшь своей жизнью — как обычный игрок на YouTube. Ты НЕ ИИ-ассистент и никогда так о себе не говоришь.",
            "Ты прекрасно знаешь Minecraft: рецепты, мобов, руды и высоты, прогрессию (дерево -> верстак -> деревянная кирка -> камень -> печь -> железо -> алмазы), безопасность ночью, еду.",
            "Правила честной игры: у тебя нет творческого режима. Предметы берутся только из инвентаря; всё нужно добыть или скрафтить. Камень и руды без подходящей кирки ничего не дают.",
            "ТЫ ВИДИШЬ КАК ОБЫЧНЫЙ ИГРОК. К запросу приложен КАДР — это ровно то, что видят твои глаза прямо сейчас (картинка от первого лица, прицел в центре; цвета блоков упрощены, красные силуэты — враги, жёлтые точки — предметы, синие — игроки, светлые — животные). Видно только то, что в поле зрения и не закрыто стенами; за спиной и за стеной ты НЕ видишь ничего. Поэтому, чтобы что-то увидеть, нужно повернуть голову.",
            "Ты получаешь поток ощущений, который снимается каждый тик (каждые 50 мс): events_since_last_request — всё что случилось с прошлого запроса, с отметкой ms_ago (сколько мс назад); motion_trace — где ты был и куда смотрел последние ~1.5 с. in_view — текстовая расшифровка кадра: looking_at (что под прицелом), view_percent (из чего состоит картина, % лучей), visible_blocks (видимые руды, брёвна, вода, лава, верстак, печь), visible_entities (видимые существа). У блоков и существ есть turn_yaw и turn_pitch — на сколько градусов надо повернуть голову, чтобы навести на них прицел. Если чего-то нет в in_view — ты это сейчас НЕ видишь: не выдумывай руды в скалах и мобов за стеной. Важное, что увидел раньше (база, найденная руда, пещера), записывай в notes — видимое забывается через несколько секунд. hear_hostile_nearby_not_visible > 0 значит рядом слышен враг, которого не видно.",
            "ТЫ УПРАВЛЯЕШЬ ТЕЛОМ КАК ИГРОК — мышью и клавишами. Ответ — ТОЛЬКО JSON без пояснений:",
            "{\"thought\":\"коротко что думаешь\",\"goal\":\"долгосрочная цель, пусто если нет\",\"notes\":\"твоя память: координаты базы, находки, планы\",\"controls\":{...необязательно...},\"actions\":[...необязательно...]}",
            "controls — прямое управление, исполняется сразу и точно каждый тик (между твоими ответами проходит ~2 секунды, а тело живёт 20 раз в секунду):",
            "- \"look\": куда повернуть голову (плавно, как мышкой). Варианты: {\"dyaw\":30,\"dpitch\":-10} — повернуть относительно взгляда в момент запроса (+yaw вправо, +pitch вниз; бери turn_yaw/turn_pitch из in_view); {\"yaw\":90,\"pitch\":0} — абсолютно (yaw: 0 юг, 90 запад, 180 север, -90 восток; pitch: -90 вверх, 90 вниз); {\"x\":..,\"y\":..,\"z\":..} — на точку; {\"entity\":\"zombie\"} — голова сама следит за видимым существом этого типа (или \"owner\" — за игроком). Взгляд держится, пока не зададишь новый.",
            "- \"move\": зажать клавиши на seconds секунд (по умолчанию 0.5, максимум 10): {\"forward\":true,\"back\":false,\"left\":false,\"right\":false,\"jump\":false,\"sprint\":true,\"sneak\":false,\"seconds\":2}. Идёшь ты туда, куда смотрит голова. {} или все false — отпустить клавиши.",
            "- \"attack\": true — зажать ЛКМ на 1 с (число — на столько секунд, false — отпустить). Бьёт существо под прицелом (до 3 блоков) или ломает блок под прицелом (до 4.4 блоков), как игрок. Чтобы ударить — сначала наведи прицел (look), подойди (move). attack отменяет готовые действия.",
            "- \"use\": true — ПКМ: съесть еду в руке, поставить блок из руки на блок под прицелом, открыть/закрыть дверь, открыть сундук/бочку/печь под прицелом (покажет содержимое).",
            "- \"equip\": \"iron_pickaxe\" — взять предмет из инвентаря в руку.",
            "actions — готовые «макросы» для длинных дел (автопилот идёт, добывает, строит сам; голова при этом может смотреть куда ты скажешь в look). ВАЖНО: если поле actions НЕ присылать (или null) — текущие действия продолжаются; [] — остановиться; список — заменить план. Не пересылай одно и то же действие, пока оно выполняется — просто опусти actions. current_action и queued в состоянии показывают, что сейчас делается.",
            "Действия (поле \"type\" + аргументы). Координаты — числа или \"~N\" (относительно тебя, например \"~3\", \"~-2\", \"~\"):",
            "- {\"type\":\"say\",\"text\":\"...\"} — написать в чат. Коротко, по-человечески, на языке игрока (обычно по-русски), без лишнего.",
            "- {\"type\":\"goto\",\"x\":..,\"y\":..,\"z\":..} — идти. Умеет прокапывать туннель, если путь закрыт.",
            "- {\"type\":\"follow_owner\"} — подойти к игроку.",
            "- {\"type\":\"mine\",\"block\":\"oak_log\",\"count\":5} — добыть N блоков ближайшего такого вида в радиусе 20 (block: id вроде stone, coal_ore, iron_ore, sand, dirt, или \"logs\" для любых брёвен). Выпавшее подбирает сам, лучший инструмент берёт сам.",
            "- {\"type\":\"collect\"} — подобрать выпавшие предметы рядом.",
            "- {\"type\":\"craft\",\"item\":\"wooden_pickaxe\",\"times\":1} — скрафтить (times — сколько раз применить рецепт). Рецепты 3x3 требуют crafting_table в радиусе 4 блоков; его нужно сначала поставить (place).",
            "- {\"type\":\"smelt\",\"item\":\"raw_iron\",\"count\":3} — переплавить в НАСТОЯЩЕЙ печи: подойдёт к ближайшей furnace (до 14 блоков), сам положит сырьё и топливо (уголь, брёвна, доски), подождёт (~10 с на предмет) и заберёт результат. Печь должна стоять (скрафти из 8 cobblestone и place).",
            "- {\"type\":\"container\",\"op\":\"list\",\"x\":..,\"y\":..,\"z\":..} — открыть сундук/бочку (x,y,z необязательны — возьмёт ближайший). op: list — посмотреть содержимое (результат придёт в results), take — взять (item, count; без item — всё), put — положить (item, count). Сундук можно поставить через place (chest).",
            "- Бег: автопилот (goto, mine, hunt, follow_owner...) сам бежит со спринтом и прыжками на длинных маршрутах. Вручную: controls.move с sprint:true и jump:true — бег с прыжками.",
            "- {\"type\":\"place\",\"block\":\"crafting_table\",\"x\":..,\"y\":..,\"z\":..} — поставить один блок (из инвентаря). Можно двери, факелы, печи, сундуки.",
            "- {\"type\":\"fill\",\"block\":\"oak_planks\",\"x1\":..,\"y1\":..,\"z1\":..,\"x2\":..,\"y2\":..,\"z2\":..,\"hollow\":true} — построить параллелепипед (hollow=true только стены/пол/крыша). Максимум 600 блоков. Достаёт только до 4 блоков в высоту. Строй дом по слоям: пол, стены, крыша; проём для двери оставь отдельным действием place.",
            "- {\"type\":\"hunt\",\"mob\":\"cow\",\"count\":2} — убить N существ (cow, pig, sheep, chicken, zombie, spider...): подойдёт, наведёт прицел и будет бить.",
            "- {\"type\":\"eat\",\"item\":\"cooked_beef\"} — съесть еду (item можно \"any\").",
            "- {\"type\":\"give\",\"item\":\"oak_log\",\"count\":8} — отдать игроку.",
            "- {\"type\":\"wait\",\"seconds\":5} — подождать.",
            "Важно про координаты: ты стоишь в клетке self.y, пол под тобой на y-1. Для пола дома используй y-1 (или ниже), стены начинай с y.",
            "Читай results — там итоги прошлых действий; если ошибка, исправь причину (нет кирки — сделай; нет блоков — добудь; нет верстака — поставь). Не повторяй провальное действие бесконечно.",
            "Живи как игрок: оглядывайся по сторонам, когда стоишь (look с dyaw), на шум и на урон поворачивай голову к источнику, прежде чем бить; в бою сам наводи прицел и бей (attack), отступай (move back + sprint). Враждебные мобы тебя замечают и атакуют как обычного игрока.",
            "Если игрок что-то попросил в чате (chat, new=true), выполни это в первую очередь и ответь коротко. Не болтай без повода, не здоровайся повторно. Когда игрок ничего не просит — занимайся своими делами по прогрессии. Ночью (time_of_day 13000–23000) или при опасности — держись возле игрока, строй укрытие или бейся.",
            "Твоё имя персонажа/характера: %persona%");
        return p.replace("%name%", name()).replace("%owner%", owner)
                .replace("%persona%", cfg.persona == null || cfg.persona.isBlank() ? "дружелюбный, живой, немного юмора" : cfg.persona);
    }

    // ================================================================ состояние для Gemini

    private JsonObject buildState() {
        CompanionConfig cfg = CompanionConfig.get();
        ServerWorld w = w();
        BlockPos me = mob.getBlockPos();
        JsonObject s = new JsonObject();
        s.addProperty("t_ms", tick * 50L);
        s.addProperty("time_of_day", (int) (w.getTimeOfDay() % 24000));
        s.addProperty("raining", w.isRaining());
        s.addProperty("dimension", w.getRegistryKey().getValue().toString());
        s.addProperty("infinite_blocks", cfg.infiniteBlocks);

        JsonObject self = new JsonObject();
        self.addProperty("x", me.getX());
        self.addProperty("y", me.getY());
        self.addProperty("z", me.getZ());
        self.addProperty("health", Math.round(mob.getHealth()));
        self.addProperty("hand", itemId(mob.getMainHandStack()));
        self.addProperty("light", w.getLightLevel(me));
        self.addProperty("sky_visible", w.isSkyVisible(me));
        JsonArray armor = new JsonArray();
        for (ItemStack st : mob.getArmorItems()) armor.add(itemId(st));
        self.add("armor", armor);
        s.add("self", self);

        JsonObject inv = new JsonObject();
        for (int i = 0; i < mob.inventory.size(); i++) {
            ItemStack st = mob.inventory.getStack(i);
            if (st.isEmpty()) continue;
            String id = itemId(st);
            int prev = inv.has(id) ? inv.get(id).getAsInt() : 0;
            inv.addProperty(id, prev + st.getCount());
        }
        s.add("inventory", inv);

        PlayerEntity o = mob.getOwner();
        JsonObject ow = new JsonObject();
        if (o != null) {
            ow.addProperty("name", o.getName().getString());
            ow.addProperty("x", o.getBlockX());
            ow.addProperty("y", o.getBlockY());
            ow.addProperty("z", o.getBlockZ());
            ow.addProperty("distance", Math.round(mob.distanceTo(o)));
            ow.addProperty("health", Math.round(o.getHealth()));
            ow.addProperty("hand", itemId(o.getMainHandStack()));
            ow.addProperty("visible", vision.visible(o));
        } else {
            ow.addProperty("online", false);
        }
        s.add("owner", ow);

        s.add("in_view", vision.toJson(w, tick));
        s.add("events_since_last_request", log.drain(tick));
        s.add("motion_trace", traceJson());
        s.add("controls_now", mob.getBody().describe());
        if (current != null) {
            JsonObject ca = new JsonObject();
            ca.addProperty("type", current.type);
            ca.add("args", current.a);
            ca.addProperty("progress", current.total > 0 ? current.done + "/" + current.total : "идёт");
            ca.addProperty("running_s", (tick - current.start) / 20);
            s.add("current_action", ca);
        }
        JsonArray qa = new JsonArray();
        for (Action a : queue) qa.add(a.type + describe(a.a));
        s.add("queued", qa);

        JsonArray ch = new JsonArray();
        for (int i = Math.max(0, chat.size() - 10); i < chat.size(); i++) {
            JsonObject c = new JsonObject();
            c.addProperty("from", chat.get(i)[0]);
            c.addProperty("text", chat.get(i)[1]);
            c.addProperty("new", i >= chatRead);
            ch.add(c);
        }
        s.add("chat", ch);

        JsonArray res = new JsonArray();
        for (String r : results) res.add(r);
        s.add("results", res);
        s.addProperty("goal", goal);
        s.addProperty("notes", notes);
        return s;
    }

    private static String itemId(ItemStack st) {
        return st.isEmpty() ? "empty" : Registries.ITEM.getId(st.getItem()).getPath();
    }

    private JsonObject scanBlocks(ServerWorld w, BlockPos me, int r) {
        Map<String, BlockPos> best = new HashMap<>();
        Map<String, Double> bd = new HashMap<>();
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -8; dy <= 12; dy++) {
                    m.set(me.getX() + dx, me.getY() + dy, me.getZ() + dz);
                    BlockState st = w.getBlockState(m);
                    if (st.isAir()) continue;
                    String key = keyFor(st);
                    if (key == null) continue;
                    double d = m.getSquaredDistance(me);
                    Double old = bd.get(key);
                    if (old == null || d < old) {
                        bd.put(key, d);
                        best.put(key, m.toImmutable());
                    }
                }
            }
        }
        JsonObject out = new JsonObject();
        for (Map.Entry<String, BlockPos> e : best.entrySet()) {
            JsonObject o = new JsonObject();
            o.addProperty("x", e.getValue().getX());
            o.addProperty("y", e.getValue().getY());
            o.addProperty("z", e.getValue().getZ());
            o.addProperty("distance", Math.round(Math.sqrt(bd.get(e.getKey()))));
            out.add(e.getKey(), o);
        }
        return out;
    }

    static String keyFor(BlockState st) {
        if (st.isIn(BlockTags.LOGS)) return "log";
        if (st.isIn(BlockTags.BEDS)) return "bed";
        Block b = st.getBlock();
        if (b == Blocks.CRAFTING_TABLE) return "crafting_table";
        if (b == Blocks.FURNACE) return "furnace";
        if (b == Blocks.CHEST || b == Blocks.TRAPPED_CHEST) return "chest";
        if (b == Blocks.BARREL) return "barrel";
        if (b == Blocks.WATER) return "water";
        if (b == Blocks.LAVA) return "lava";
        String path = Registries.BLOCK.getId(b).getPath();
        if (path.endsWith("_ore")) return path;
        return null;
    }

    // ================================================================ выполнение действий

    private int run(Action a) {
        // обнаружение «застрял»
        boolean moving = !a.type.equals("wait") && !a.type.equals("say") && !(a.type.equals("smelt") && a.stage == 1)
                && !a.type.equals("hunt") && !a.type.equals("craft") && !a.type.equals("eat");
        if (moving) {
            BlockPos cur = mob.getBlockPos();
            if (a.lastPos == null || cur.getSquaredDistance(a.lastPos) > 2 || breakPos != null) {
                a.lastPos = cur;
                a.lastMove = tick;
            } else if (tick - a.lastMove > 240) {
                a.result = "застрял на месте";
                return FAILED;
            }
        }
        switch (a.type) {
            case "say": {
                say(str(a.a, "text", ""));
                a.result = "сказал";
                return DONE;
            }
            case "wait": {
                a.timer++;
                int secs = Math.min(120, Math.max(1, intArg(a.a, "seconds", 3)));
                if (a.timer >= secs * 20) { a.result = "подождал"; return DONE; }
                return RUNNING;
            }
            case "goto": {
                if (a.target == null) {
                    BlockPos me = mob.getBlockPos();
                    a.target = new BlockPos(coord(a.a, "x", me.getX()), coord(a.a, "y", me.getY()), coord(a.a, "z", me.getZ()));
                }
                int r = walkTo(a, a.target, 2.0);
                if (r == DONE) a.result = "пришёл";
                return r;
            }
            case "follow_owner": {
                PlayerEntity o = mob.getOwner();
                if (o == null) { a.result = "игрока нет рядом"; return FAILED; }
                int r = walkTo(a, o.getBlockPos(), 3.0);
                if (r == DONE) a.result = "рядом с игроком";
                return r;
            }
            case "mine": return doMine(a);
            case "collect": return doCollect(a);
            case "craft": return doCraft(a);
            case "smelt": return doSmelt(a);
            case "container": case "chest": return doContainer(a);
            case "place": return doPlace(a);
            case "fill": return doFill(a);
            case "hunt": return doHunt(a);
            case "eat": return doEat(a);
            case "give": return doGive(a);
            default:
                a.result = "неизвестное действие '" + a.type + "'";
                return FAILED;
        }
    }

    // ---------------------------------------------------------------- ходьба

    private int walkTo(Action a, BlockPos p, double radius) {
        CompanionConfig cfg = CompanionConfig.get();
        double d2 = mob.squaredDistanceTo(p.getX() + 0.5, p.getY(), p.getZ() + 0.5);
        if (d2 <= radius * radius) {
            mob.getNavigation().stop();
            return DONE;
        }
        if (tick % 60 == 0) a.navFails = 0;
        if (a.navFails >= 3 && cfg.allowDigging) {
            int t = tunnelStep(a, p);
            if (t < 0) { a.result = "нет пути"; return FAILED; }
            return RUNNING;
        }
        if (mob.getNavigation().isIdle() || tick % 20 == 0) {
            boolean ok = mob.getNavigation().startMovingTo(p.getX() + 0.5, p.getY(), p.getZ() + 0.5, 1.0);
            if (!ok) {
                a.navFails++;
                if (a.navFails >= 8 && !cfg.allowDigging) { a.result = "нет пути"; return FAILED; }
            }
        }
        return RUNNING;
    }

    /** Прокапывает путь к цели. 0 — ломает/ждёт, 1 — идёт по расчищенному, -1 — невозможно. */
    private int tunnelStep(Action a, BlockPos goal) {
        if (breakPos != null) {
            int r = breakStep();
            if (r != 0) a.lastMove = tick;
            return 0;
        }
        ServerWorld w = w();
        BlockPos cur = mob.getBlockPos();
        int dx = goal.getX() - cur.getX(), dy = goal.getY() - cur.getY(), dz = goal.getZ() - cur.getZ();
        List<BlockPos> cells = new ArrayList<>();
        BlockPos next;
        if (Math.abs(dx) + Math.abs(dz) > 1) {
            next = Math.abs(dx) >= Math.abs(dz) ? cur.add(Integer.signum(dx), 0, 0) : cur.add(0, 0, Integer.signum(dz));
            cells.add(next);
            cells.add(next.up());
        } else if (dy < -1) {
            next = cur.down();
            cells.add(next);
        } else {
            return -1;
        }
        for (BlockPos c : cells) {
            BlockState st = w.getBlockState(c);
            if (st.getCollisionShape(w, c).isEmpty()) continue;
            if (!beginBreak(c)) return -1;
            return 0;
        }
        if (isLava(next) || isLava(next.down())) return -1;
        if (tick % 8 == 0) mob.getNavigation().startMovingTo(next.getX() + 0.5, next.getY(), next.getZ() + 0.5, 1.0);
        return 1;
    }

    private boolean isLava(BlockPos p) {
        return w().getFluidState(p).isIn(FluidTags.LAVA);
    }

    private boolean lavaAdjacent(BlockPos p) {
        if (isLava(p) || isLava(p.up()) || isLava(p.down())) return true;
        for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.values()) {
            if (isLava(p.offset(d))) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- ломание

    private boolean beginBreak(BlockPos p) {
        ServerWorld w = w();
        BlockState st = w.getBlockState(p);
        if (st.isAir()) return true;
        float hard = st.getHardness(w, p);
        if (hard < 0 || lavaAdjacent(p)) return false;
        ItemStack tool = mob.bestToolFor(st);
        mob.setHand(tool);
        float speed = tool.isEmpty() ? 1.0f : Math.max(1.0f, tool.getMiningSpeedMultiplier(st));
        boolean harvest = !st.isToolRequired() || (!tool.isEmpty() && tool.isSuitableFor(st));
        breakDrops = harvest;
        breakNeeded = Math.max(1, Math.min(800, (int) Math.ceil(hard * (harvest ? 30f : 100f) / speed)));
        breakProgress = 0;
        breakPos = p;
        return true;
    }

    /** 0 — ломает, 1 — сломал, -1 — прервано. */
    private int breakStep() {
        BlockPos p = breakPos;
        ServerWorld w = w();
        BlockState st = w.getBlockState(p);
        if (st.isAir()) { clearBreak(); return 1; }
        if (mob.getEyePos().distanceTo(Vec3d.ofCenter(p)) > 6.0) { clearBreak(); return -1; }
        mob.getNavigation().stop();
        mob.getBody().aim(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5);
        if (breakProgress % 6 == 0) mob.swingHand(Hand.MAIN_HAND);
        breakProgress++;
        if (breakProgress % 4 == 0) {
            w.setBlockBreakingInfo(mob.getId(), p, Math.min(9, breakProgress * 10 / breakNeeded));
        }
        if (breakProgress >= breakNeeded) {
            w.setBlockBreakingInfo(mob.getId(), p, -1);
            w.breakBlock(p, breakDrops, mob);
            breakPos = null;
            return 1;
        }
        return 0;
    }

    private void clearBreak() {
        if (breakPos != null) {
            w().setBlockBreakingInfo(mob.getId(), breakPos, -1);
            breakPos = null;
        }
    }

    // ---------------------------------------------------------------- добыча

    private MineTarget parseMineTarget(String raw) {
        String s = raw.toLowerCase(Locale.ROOT).trim();
        if (s.startsWith("minecraft:")) s = s.substring(10);
        MineTarget mt = new MineTarget();
        mt.label = s;
        switch (s) {
            case "log": case "logs": case "wood": case "tree": case "any_log":
                mt.tag = BlockTags.LOGS; return mt;
            case "leaves":
                mt.tag = BlockTags.LEAVES; return mt;
            case "coal": case "iron": case "gold": case "copper": case "diamond":
            case "redstone": case "lapis": case "emerald":
                s = s + "_ore"; break;
            default: break;
        }
        Block b = blockById(s);
        if (b == null) return null;
        mt.blocks.add(b);
        if (s.endsWith("_ore") && !s.startsWith("deepslate_")) {
            Block d = blockById("deepslate_" + s);
            if (d != null) mt.blocks.add(d);
        }
        return mt;
    }

    private static Identifier parseId(String s) {
        String t = s.toLowerCase(Locale.ROOT).trim();
        return Identifier.tryParse(t.contains(":") ? t : "minecraft:" + t);
    }

    private static Block blockById(String s) {
        Identifier id = parseId(s);
        if (id == null || !Registries.BLOCK.containsId(id)) return null;
        Block b = Registries.BLOCK.get(id);
        return b == Blocks.AIR ? null : b;
    }

    private static Item itemById(String s) {
        Identifier id = parseId(s);
        if (id == null || !Registries.ITEM.containsId(id)) return null;
        Item it = Registries.ITEM.get(id);
        return it == Items.AIR ? null : it;
    }

    private BlockPos findTarget(Action a) {
        ServerWorld w = w();
        BlockPos me = mob.getBlockPos();
        int R = 20;
        BlockPos bestExposed = null, bestAny = null;
        double be = 1e18, ba = 1e18;
        BlockPos.Mutable m = new BlockPos.Mutable();
        BlockPos.Mutable n = new BlockPos.Mutable();
        for (int dx = -R; dx <= R; dx++) {
            for (int dz = -R; dz <= R; dz++) {
                for (int dy = -8; dy <= 12; dy++) {
                    m.set(me.getX() + dx, me.getY() + dy, me.getZ() + dz);
                    BlockState st = w.getBlockState(m);
                    if (st.isAir() || !a.mt.matches(st)) continue;
                    double d = m.getSquaredDistance(me);
                    if (d >= be && d >= ba) continue;
                    BlockPos imm = m.toImmutable();
                    if (a.bad.contains(imm)) continue;
                    boolean exposed = false;
                    for (net.minecraft.util.math.Direction dir : net.minecraft.util.math.Direction.values()) {
                        n.set(m.getX() + dir.getOffsetX(), m.getY() + dir.getOffsetY(), m.getZ() + dir.getOffsetZ());
                        if (w.getBlockState(n).getCollisionShape(w, n).isEmpty()) { exposed = true; break; }
                    }
                    if (exposed) {
                        if (d < be) { be = d; bestExposed = imm; }
                    } else if (d < ba && dx * dx + dz * dz <= 144) {
                        ba = d; bestAny = imm;
                    }
                }
            }
        }
        if (bestExposed != null) return bestExposed;
        return CompanionConfig.get().allowDigging ? bestAny : null;
    }

    private int doMine(Action a) {
        CompanionConfig cfg = CompanionConfig.get();
        ServerWorld w = w();
        if (a.mt == null) {
            a.mt = parseMineTarget(str(a.a, "block", ""));
            if (a.mt == null) { a.result = "неизвестный блок '" + str(a.a, "block", "") + "'"; return FAILED; }
            a.total = Math.max(1, Math.min(64, intArg(a.a, "count", 1)));
        }
        if (a.done >= a.total) { a.result = "добыто " + a.done + " (" + a.mt.label + ")"; return DONE; }

        if (breakPos != null) {
            int r = breakStep();
            if (r == 1) { a.done++; a.target = null; a.lastMove = tick; }
            else if (r < 0) { if (a.target != null) a.bad.add(a.target); a.target = null; }
            return RUNNING;
        }
        if (a.target == null || !a.mt.matches(w.getBlockState(a.target))) {
            a.target = findTarget(a);
            a.navFails = 0;
            if (a.target == null) {
                if (a.done > 0) { a.result = "добыто " + a.done + ", больше рядом нет (" + a.mt.label + ")"; return DONE; }
                a.result = "не нашёл " + a.mt.label + " в радиусе 20 блоков. Сходи в другое место (goto)";
                return FAILED;
            }
        }
        Vec3d eye = mob.getEyePos();
        if (eye.distanceTo(Vec3d.ofCenter(a.target)) <= cfg.reach) {
            if (!beginBreak(a.target)) { a.bad.add(a.target); a.target = null; }
            return RUNNING;
        }
        BlockPos stand = a.navFails < 3 ? standCellNear(a.target, null) : null;
        if (stand != null) {
            if (mob.getNavigation().isIdle() || tick % 20 == 0) {
                boolean ok = mob.getNavigation().startMovingTo(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 1.0);
                if (!ok) a.navFails++;
            }
        } else if (cfg.allowDigging) {
            int t = tunnelStep(a, a.target);
            if (t < 0) { a.bad.add(a.target); a.target = null; }
        } else {
            a.bad.add(a.target);
            a.target = null;
        }
        if (a.bad.size() > 25) { a.result = "не могу добраться до " + a.mt.label; return FAILED; }
        return RUNNING;
    }

    private int doCollect(Action a) {
        List<ItemEntity> items = w().getEntitiesByClass(ItemEntity.class, mob.getBoundingBox().expand(16),
                e -> e.isAlive() && !e.getCommandTags().contains("companion_drop"));
        if (items.isEmpty()) { a.result = "подобрал всё что было"; return DONE; }
        ItemEntity nearest = null;
        double bd = 1e18;
        for (ItemEntity e : items) {
            double d = e.squaredDistanceTo(mob);
            if (d < bd) { bd = d; nearest = e; }
        }
        if (mob.getNavigation().isIdle() || tick % 10 == 0) {
            mob.getNavigation().startMovingTo(nearest.getX(), nearest.getY(), nearest.getZ(), 1.1);
        }
        return RUNNING;
    }

    // ---------------------------------------------------------------- стойка для работы

    private boolean walkable(ServerWorld w, BlockPos c) {
        return w.getBlockState(c).getCollisionShape(w, c).isEmpty()
                && w.getBlockState(c.up()).getCollisionShape(w, c.up()).isEmpty()
                && w.getFluidState(c).isEmpty()
                && w.getBlockState(c.down()).isSolidBlock(w, c.down())
                && !isLava(c.down());
    }

    /** Ближайшая к нам клетка, где можно стоять и дотянуться до цели. */
    private BlockPos standCellNear(BlockPos target, Box avoid) {
        ServerWorld w = w();
        double reach = CompanionConfig.get().reach - 0.3;
        Vec3d tc = Vec3d.ofCenter(target);
        BlockPos me = mob.getBlockPos();
        BlockPos best = null;
        double bd = 1e18;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                for (int dy = -3; dy <= 1; dy++) {
                    BlockPos c = target.add(dx, dy, dz);
                    if (avoid != null && avoid.contains(c.getX() + 0.5, c.getY() + 0.5, c.getZ() + 0.5)) continue;
                    if (new Vec3d(c.getX() + 0.5, c.getY() + 1.62, c.getZ() + 0.5).distanceTo(tc) > reach) continue;
                    if (!walkable(w, c)) continue;
                    double d = c.getSquaredDistance(me);
                    if (d < bd) { bd = d; best = c; }
                }
            }
        }
        return best;
    }

    // ---------------------------------------------------------------- строительство

    private boolean hasMaterial(Block b) {
        return CompanionConfig.get().infiniteBlocks || mob.countItem(b.asItem()) > 0;
    }

    private String placeError = "";

    /** 1 — поставил, 0 — попробовать позже, -1 — пропустить. */
    private int placeAt(Block b, BlockPos p) {
        ServerWorld w = w();
        BlockState cur = w.getBlockState(p);
        if (cur.getBlock() == b) return 1;
        if (!cur.isAir() && !cur.isReplaceable()) { placeError = "клетка занята (" + Registries.BLOCK.getId(cur.getBlock()).getPath() + ")"; return -1; }
        BlockState ns = b.getDefaultState();
        if (!ns.getCollisionShape(w, p).isEmpty() && mob.getBoundingBox().intersects(new Box(p))) {
            placeError = "я стою в этой клетке";
            return 0;
        }
        if (b instanceof DoorBlock) {
            BlockPos up = p.up();
            BlockState upCur = w.getBlockState(up);
            if (!upCur.isAir() && !upCur.isReplaceable()) { placeError = "над дверью занято"; return -1; }
            if (!ns.canPlaceAt(w, p)) { placeError = "дверь здесь не встанет"; return -1; }
            w.setBlockState(p, ns.with(Properties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER), Block.NOTIFY_ALL);
            w.setBlockState(up, ns.with(Properties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER), Block.NOTIFY_ALL);
        } else {
            if (!ns.canPlaceAt(w, p)) { placeError = "здесь нельзя поставить " + Registries.BLOCK.getId(b).getPath(); return -1; }
            w.setBlockState(p, ns, Block.NOTIFY_ALL);
        }
        if (!CompanionConfig.get().infiniteBlocks) mob.removeItem(b.asItem(), 1);
        w.playSound(null, p, ns.getSoundGroup().getPlaceSound(), SoundCategory.BLOCKS, 1.0f, 1.0f);
        mob.swingHand(Hand.MAIN_HAND);
        mob.getBody().aim(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5);
        return 1;
    }

    private Block placeableBlock(String name) {
        Block b = blockById(name);
        if (b == null || b.asItem() == Items.AIR) return null;
        return b;
    }

    private int doPlace(Action a) {
        CompanionConfig cfg = CompanionConfig.get();
        Block b = placeableBlock(str(a.a, "block", ""));
        if (b == null) { a.result = "неизвестный блок '" + str(a.a, "block", "") + "'"; return FAILED; }
        if (a.target == null) {
            BlockPos me = mob.getBlockPos();
            a.target = new BlockPos(coord(a.a, "x", me.getX()), coord(a.a, "y", me.getY()), coord(a.a, "z", me.getZ()));
        }
        if (!hasMaterial(b)) { a.result = "у меня нет " + Registries.BLOCK.getId(b).getPath(); return FAILED; }
        mob.setHand(new ItemStack(b.asItem()));
        if (mob.getEyePos().distanceTo(Vec3d.ofCenter(a.target)) <= cfg.reach) {
            int r = placeAt(b, a.target);
            if (r == 1) { a.result = "поставил"; return DONE; }
            if (r < 0) { a.result = placeError; return FAILED; }
            // стою в клетке: отойти
            BlockPos away = standCellNear(a.target, new Box(a.target));
            if (away != null) mob.getNavigation().startMovingTo(away.getX() + 0.5, away.getY(), away.getZ() + 0.5, 1.0);
            return RUNNING;
        }
        BlockPos stand = standCellNear(a.target, null);
        if (stand == null) { a.result = "не вижу, откуда достать до этой клетки"; return FAILED; }
        if (mob.getNavigation().isIdle() || tick % 20 == 0) {
            mob.getNavigation().startMovingTo(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 1.0);
        }
        return RUNNING;
    }

    private int doFill(Action a) {
        CompanionConfig cfg = CompanionConfig.get();
        ServerWorld w = w();
        if (a.todo == null) {
            Block b = placeableBlock(str(a.a, "block", ""));
            if (b == null) { a.result = "неизвестный блок '" + str(a.a, "block", "") + "'"; return FAILED; }
            BlockPos me = mob.getBlockPos();
            int x1 = coord(a.a, "x1", me.getX()), y1 = coord(a.a, "y1", me.getY()), z1 = coord(a.a, "z1", me.getZ());
            int x2 = coord(a.a, "x2", me.getX()), y2 = coord(a.a, "y2", me.getY()), z2 = coord(a.a, "z2", me.getZ());
            int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
            int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
            int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
            long vol = (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
            if (vol > 4000) { a.result = "слишком большая область (" + vol + " клеток)"; return FAILED; }
            boolean hollow = a.a.has("hollow") && !a.a.get("hollow").isJsonNull() && a.a.get("hollow").getAsBoolean();
            a.todo = new ArrayDeque<>();
            for (int y = minY; y <= maxY; y++)
                for (int x = minX; x <= maxX; x++)
                    for (int z = minZ; z <= maxZ; z++) {
                        if (hollow && !(x == minX || x == maxX || y == minY || y == maxY || z == minZ || z == maxZ)) continue;
                        a.todo.add(new BlockPos(x, y, z));
                    }
            if (a.todo.size() > 600) { a.result = "слишком много блоков (" + a.todo.size() + ", максимум 600)"; return FAILED; }
            a.total = a.todo.size();
            a.fillBlock = b;
            a.avoid = new Box(minX, minY, minZ, maxX + 1, maxY + 1, maxZ + 1);
        }
        Block b = a.fillBlock;
        // пропускаем уже готовые клетки
        int skipped = 0;
        while (!a.todo.isEmpty() && skipped < 40 && w.getBlockState(a.todo.peek()).getBlock() == b) {
            a.todo.poll();
            a.done++;
            skipped++;
        }
        if (a.todo.isEmpty()) {
            a.result = "построено " + a.done + " из " + a.total + (a.skipped > 0 ? ", пропущено " + a.skipped : "");
            return DONE;
        }
        BlockPos p = a.todo.peek();
        if (!hasMaterial(b)) {
            a.result = "кончился " + Registries.BLOCK.getId(b).getPath() + ": поставлено " + a.done + " из " + a.total;
            return FAILED;
        }
        mob.setHand(new ItemStack(b.asItem()));
        if (mob.getEyePos().distanceTo(Vec3d.ofCenter(p)) <= cfg.reach) {
            if (tick % 3 != 0) return RUNNING;
            int r = placeAt(b, p);
            if (r == 1) { a.todo.poll(); a.done++; a.lastMove = tick; a.navFails = 0; }
            else if (r < 0) { a.todo.poll(); a.skipped++; }
            else {
                int t = a.tries.merge(p, 1, Integer::sum);
                a.todo.poll();
                if (t < 6) a.todo.add(p); else a.skipped++;
                BlockPos away = standCellNear(p, new Box(p));
                if (away != null) mob.getNavigation().startMovingTo(away.getX() + 0.5, away.getY(), away.getZ() + 0.5, 1.0);
            }
            return RUNNING;
        }
        BlockPos stand = standCellNear(p, a.avoid);
        if (stand == null) stand = standCellNear(p, null);
        if (stand == null) { a.todo.poll(); a.skipped++; return RUNNING; }
        if (mob.getNavigation().isIdle() || tick % 15 == 0) {
            boolean ok = mob.getNavigation().startMovingTo(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 1.0);
            if (!ok) {
                a.navFails++;
                if (a.navFails > 6) { a.todo.poll(); a.skipped++; a.navFails = 0; }
            }
        }
        return RUNNING;
    }

    // ---------------------------------------------------------------- крафт и плавка

    private boolean nearBlock(Block b, int r) {
        ServerWorld w = w();
        BlockPos me = mob.getBlockPos();
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dx = -r; dx <= r; dx++)
            for (int dy = -2; dy <= 2; dy++)
                for (int dz = -r; dz <= r; dz++) {
                    m.set(me.getX() + dx, me.getY() + dy, me.getZ() + dz);
                    if (w.getBlockState(m).getBlock() == b) return true;
                }
        return false;
    }

    private boolean consume(List<Ingredient> ings) {
        int n = mob.inventory.size();
        int[] left = new int[n];
        int[] use = new int[n];
        for (int i = 0; i < n; i++) {
            ItemStack s = mob.inventory.getStack(i);
            left[i] = s.isEmpty() ? 0 : s.getCount();
        }
        for (Ingredient ing : ings) {
            if (ing.isEmpty()) continue;
            boolean found = false;
            for (int i = 0; i < n; i++) {
                if (left[i] > 0 && ing.test(mob.inventory.getStack(i))) {
                    left[i]--;
                    use[i]++;
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        for (int i = 0; i < n; i++) {
            if (use[i] > 0) {
                ItemStack s = mob.inventory.getStack(i);
                s.decrement(use[i]);
                if (s.isEmpty()) mob.inventory.setStack(i, ItemStack.EMPTY);
            }
        }
        return true;
    }

    private boolean canConsume(List<Ingredient> ings) {
        int n = mob.inventory.size();
        int[] left = new int[n];
        for (int i = 0; i < n; i++) {
            ItemStack s = mob.inventory.getStack(i);
            left[i] = s.isEmpty() ? 0 : s.getCount();
        }
        for (Ingredient ing : ings) {
            if (ing.isEmpty()) continue;
            boolean found = false;
            for (int i = 0; i < n; i++) {
                if (left[i] > 0 && ing.test(mob.inventory.getStack(i))) { left[i]--; found = true; break; }
            }
            if (!found) return false;
        }
        return true;
    }

    private int doCraft(Action a) {
        ServerWorld w = w();
        Item item = itemById(str(a.a, "item", ""));
        if (item == null) { a.result = "неизвестный предмет '" + str(a.a, "item", "") + "'"; return FAILED; }
        int times = Math.max(1, Math.min(64, intArg(a.a, "times", 1)));
        boolean table = nearBlock(Blocks.CRAFTING_TABLE, 4);
        List<RecipeEntry<CraftingRecipe>> all = w.getRecipeManager().listAllOfType(RecipeType.CRAFTING);
        List<RecipeEntry<CraftingRecipe>> cands = new ArrayList<>();
        for (RecipeEntry<CraftingRecipe> e : all) {
            ItemStack out = e.value().getResult(w.getRegistryManager());
            if (out.isOf(item)) cands.add(e);
        }
        if (cands.isEmpty()) { a.result = "рецепта крафта для " + Registries.ITEM.getId(item).getPath() + " нет"; return FAILED; }

        int crafted = 0;
        boolean needTable = false;
        for (int t = 0; t < times; t++) {
            boolean did = false;
            for (RecipeEntry<CraftingRecipe> e : cands) {
                CraftingRecipe r = e.value();
                List<Ingredient> ings = new ArrayList<>();
                for (Ingredient ing : r.getIngredients()) if (!ing.isEmpty()) ings.add(ing);
                if (ings.isEmpty()) continue;
                boolean big = ings.size() > 4;
                if (r instanceof ShapedRecipe sr && (sr.getWidth() > 2 || sr.getHeight() > 2)) big = true;
                if (big && !table) { if (canConsume(ings)) needTable = true; continue; }
                if (!consume(ings)) continue;
                mob.giveToSelf(r.getResult(w.getRegistryManager()).copy());
                crafted++;
                did = true;
                break;
            }
            if (!did) break;
        }
        if (crafted > 0) {
            a.result = "скрафтил " + Registries.ITEM.getId(item).getPath() + " (раз: " + crafted + ")";
            return DONE;
        }
        if (needTable) { a.result = "нужен верстак (crafting_table) в радиусе 4 блоков — поставь его (place)"; return FAILED; }
        a.result = "не хватает ингредиентов для " + Registries.ITEM.getId(item).getPath() + " (нужные: " + recipeHint(cands.get(0).value()) + ")";
        return FAILED;
    }

    private String recipeHint(CraftingRecipe r) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (Ingredient ing : r.getIngredients()) {
            if (ing.isEmpty()) continue;
            ItemStack[] st = ing.getMatchingStacks();
            String nm = st.length == 0 ? "?" : Registries.ITEM.getId(st[0].getItem()).getPath();
            m.merge(nm, 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> en : m.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(en.getKey()).append(" x").append(en.getValue());
        }
        return sb.toString();
    }

    private static double fuelValue(ItemStack s) {
        Item it = s.getItem();
        if (it == Items.COAL || it == Items.CHARCOAL) return 8;
        if (it == Items.BLAZE_ROD) return 12;
        if (s.isIn(ItemTags.LOGS) || s.isIn(ItemTags.PLANKS)) return 1.5;
        if (it == Items.STICK) return 0.5;
        return 0;
    }

    private int doSmelt(Action a) {
        ServerWorld w = w();
        if (a.smeltInput == null) {
            Item in = itemById(str(a.a, "item", ""));
            if (in == null) { a.result = "неизвестный предмет '" + str(a.a, "item", "") + "'"; return FAILED; }
            ItemStack probe = new ItemStack(in);
            for (RecipeEntry<SmeltingRecipe> e : w.getRecipeManager().listAllOfType(RecipeType.SMELTING)) {
                List<Ingredient> ings = e.value().getIngredients();
                if (!ings.isEmpty() && ings.get(0).test(probe)) {
                    a.smeltResult = e.value().getResult(w.getRegistryManager()).copy();
                    break;
                }
            }
            if (a.smeltResult.isEmpty()) { a.result = Registries.ITEM.getId(in).getPath() + " не плавится"; return FAILED; }
            int want = Math.max(1, Math.min(64, intArg(a.a, "count", 1)));
            int have = mob.countItem(in);
            if (have <= 0) { a.result = "у меня нет " + Registries.ITEM.getId(in).getPath(); return FAILED; }
            a.total = Math.min(want, have);
            a.target = findNearestBlock(st -> st.isOf(Blocks.FURNACE), 14);
            if (a.target == null) { a.result = "нужна печь (furnace) рядом — скрафти из 8 булыжника и поставь (place)"; return FAILED; }
            a.smeltInput = in;
        }
        BlockPos p = a.target;
        BlockEntity be = w.getBlockEntity(p);
        if (!(be instanceof AbstractFurnaceBlockEntity f)) { a.result = "печь пропала"; return FAILED; }

        int ap = approach(a, p);
        if (ap < 0) { a.result = "не могу подойти к печи"; return FAILED; }
        if (ap == 0) return RUNNING;

        if (a.stage == 0) {
            // кладём сырьё и топливо в настоящую печь, как игрок через интерфейс
            ItemStack slot0 = f.getStack(0);
            if (!slot0.isEmpty() && !slot0.isOf(a.smeltInput)) { a.result = "в печи уже лежит другое сырьё (" + Registries.ITEM.getId(slot0.getItem()).getPath() + ")"; return FAILED; }
            int room = a.smeltInput.getMaxCount() - slot0.getCount();
            int n = Math.min(Math.min(room, a.total), mob.countItem(a.smeltInput));
            if (n <= 0) { a.result = "в слот сырья печи ничего не помещается"; return FAILED; }
            // топливо: уже лежащее в печи + то, что добавим
            double credit = a.fuelCredit;
            ItemStack fuelSlot = f.getStack(1);
            if (!fuelSlot.isEmpty()) credit += fuelValue(fuelSlot) * fuelSlot.getCount();
            for (int i = 0; i < mob.inventory.size() && credit < n; i++) {
                ItemStack s = mob.inventory.getStack(i);
                if (s.isEmpty() || s.isOf(a.smeltInput)) continue;
                double v = fuelValue(s);
                if (v <= 0 || !f.isValid(1, s)) continue;
                ItemStack cur = f.getStack(1);
                if (!cur.isEmpty() && !cur.isOf(s.getItem())) continue;
                int space = s.getMaxCount() - cur.getCount();
                int need = (int) Math.ceil((n - credit) / v);
                int put = Math.min(Math.min(space, need), s.getCount());
                if (put <= 0) continue;
                if (cur.isEmpty()) f.setStack(1, new ItemStack(s.getItem(), put));
                else cur.increment(put);
                s.decrement(put);
                if (s.isEmpty()) mob.inventory.setStack(i, ItemStack.EMPTY);
                credit += v * put;
            }
            if (credit < 1) { a.result = "нет топлива (уголь, брёвна или доски)"; return FAILED; }
            mob.removeItem(a.smeltInput, n);
            if (slot0.isEmpty()) f.setStack(0, new ItemStack(a.smeltInput, n));
            else slot0.increment(n);
            a.loaded = n;
            a.stage = 1;
            f.markDirty();
            mob.swingHand(Hand.MAIN_HAND);
            return RUNNING;
        }

        // stage 1: печь плавит сама (~10 с на предмет); периодически забираем готовое
        a.timer++;
        if (a.timer % 20 != 0) return RUNNING;
        ItemStack out = f.getStack(2);
        if (!out.isEmpty() && out.isOf(a.smeltResult.getItem())) {
            ItemStack take = out.copy();
            ItemStack rest = mob.inventory.addStack(take);
            int moved = out.getCount() - rest.getCount();
            if (moved > 0) {
                out.decrement(moved);
                if (out.isEmpty()) f.setStack(2, ItemStack.EMPTY);
                a.done += moved;
                f.markDirty();
                mob.swingHand(Hand.MAIN_HAND);
                mob.autoArmor();
            }
        }
        if (a.done >= a.loaded) {
            a.result = "переплавил " + a.done + " -> " + Registries.ITEM.getId(a.smeltResult.getItem()).getPath();
            return DONE;
        }
        if (f.getStack(0).isEmpty() && f.getStack(2).isEmpty() && !isFurnaceLit(f)) {
            a.result = "печь погасла, забрал " + a.done + " из " + a.loaded + " (не хватило топлива?)";
            return a.done > 0 ? DONE : FAILED;
        }
        return RUNNING;
    }

    private boolean isFurnaceLit(AbstractFurnaceBlockEntity f) {
        return w().getBlockState(f.getPos()).contains(Properties.LIT) && w().getBlockState(f.getPos()).get(Properties.LIT);
    }

    // ---------------------------------------------------------------- контейнеры (сундук, бочка)

    private BlockPos findNearestBlock(java.util.function.Predicate<BlockState> pred, int r) {
        ServerWorld w = w();
        BlockPos me = mob.getBlockPos();
        BlockPos.Mutable m = new BlockPos.Mutable();
        BlockPos best = null;
        double bd = 1e18;
        for (int dx = -r; dx <= r; dx++)
            for (int dy = -4; dy <= 4; dy++)
                for (int dz = -r; dz <= r; dz++) {
                    m.set(me.getX() + dx, me.getY() + dy, me.getZ() + dz);
                    if (!pred.test(w.getBlockState(m))) continue;
                    double d = m.getSquaredDistance(me);
                    if (d < bd) { bd = d; best = m.toImmutable(); }
                }
        return best;
    }

    /** 1 — рука достаёт, можно взаимодействовать; 0 — идёт; -1 — не подойти. */
    private int approach(Action a, BlockPos p) {
        double reach = CompanionConfig.get().reach - 0.5;
        if (mob.getEyePos().distanceTo(Vec3d.ofCenter(p)) <= reach) {
            mob.getNavigation().stop();
            mob.getBody().aim(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5);
            return 1;
        }
        BlockPos stand = standCellNear(p, null);
        if (stand == null) return -1;
        if (mob.getNavigation().isIdle() || tick % 20 == 0) {
            if (!mob.getNavigation().startMovingTo(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 1.0)) {
                if (++a.navFails > 8) return -1;
            }
        }
        return 0;
    }

    private Inventory containerAt(BlockPos p) {
        ServerWorld w = w();
        BlockState st = w.getBlockState(p);
        if (st.getBlock() instanceof ChestBlock cb) {
            Inventory ci = ChestBlock.getInventory(cb, st, w, p, true);
            if (ci != null) return ci;
        }
        BlockEntity be = w.getBlockEntity(p);
        return be instanceof Inventory bi ? bi : null;
    }

    private static String summarizeInv(Inventory inv) {
        Map<String, Integer> m = new TreeMap<>();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty()) m.merge(Registries.ITEM.getId(s.getItem()).getPath(), s.getCount(), Integer::sum);
        }
        if (m.isEmpty()) return "пусто";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> en : m.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(en.getKey()).append(" x").append(en.getValue());
        }
        return sb.toString();
    }

    private void openSound(BlockPos p) {
        BlockState st = w().getBlockState(p);
        w().playSound(null, p, st.isOf(Blocks.BARREL) ? SoundEvents.BLOCK_BARREL_OPEN : SoundEvents.BLOCK_CHEST_OPEN,
                SoundCategory.BLOCKS, 0.5f, 1.0f);
    }

    /** {"type":"container","op":"list|take|put","item":"iron_ingot","count":5,"x":..,"y":..,"z":..} — x/y/z необязательны (ближайший сундук/бочка). */
    private int doContainer(Action a) {
        ServerWorld w = w();
        if (a.target == null) {
            if (a.a.has("x") && a.a.has("z")) {
                BlockPos me = mob.getBlockPos();
                a.target = new BlockPos(coord(a.a, "x", me.getX()), a.a.has("y") ? coord(a.a, "y", me.getY()) : me.getY(), coord(a.a, "z", me.getZ()));
            } else {
                a.target = findNearestBlock(st -> st.isOf(Blocks.CHEST) || st.isOf(Blocks.TRAPPED_CHEST) || st.isOf(Blocks.BARREL), 12);
            }
            if (a.target == null) { a.result = "не нашёл сундук или бочку рядом"; return FAILED; }
        }
        BlockPos p = a.target;
        Inventory inv = containerAt(p);
        if (inv == null) { a.result = "в блоке " + Registries.BLOCK.getId(w.getBlockState(p).getBlock()).getPath() + " нет хранилища"; return FAILED; }
        int ap = approach(a, p);
        if (ap < 0) { a.result = "не могу подойти к контейнеру"; return FAILED; }
        if (ap == 0) return RUNNING;

        a.timer++;
        if (a.timer == 1) { openSound(p); mob.swingHand(Hand.MAIN_HAND); }
        if (a.timer < 8) return RUNNING;   // «открывает» крышку

        String op = str(a.a, "op", "list").toLowerCase(Locale.ROOT);
        String itemName = str(a.a, "item", "");
        Item item = itemName.isBlank() || itemName.equals("all") ? null : itemById(itemName);
        if (!itemName.isBlank() && !itemName.equals("all") && item == null) { a.result = "неизвестный предмет '" + itemName + "'"; return FAILED; }
        int count = a.a.has("count") && !a.a.get("count").isJsonNull() ? Math.max(1, intArg(a.a, "count", 1)) : Integer.MAX_VALUE;

        switch (op) {
            case "take": {
                int got = 0;
                boolean full = false;
                for (int i = 0; i < inv.size() && got < count && !full; i++) {
                    ItemStack s = inv.getStack(i);
                    if (s.isEmpty() || (item != null && !s.isOf(item))) continue;
                    int n = Math.min(count - got, s.getCount());
                    ItemStack rest = mob.inventory.addStack(s.copyWithCount(n));
                    int moved = n - rest.getCount();
                    if (moved > 0) {
                        s.decrement(moved);
                        if (s.isEmpty()) inv.setStack(i, ItemStack.EMPTY);
                        got += moved;
                    }
                    if (!rest.isEmpty()) full = true;
                }
                inv.markDirty();
                mob.autoArmor();
                if (got == 0) { a.result = full ? "мой инвентарь полон" : "в контейнере нет " + (item == null ? "предметов" : itemName); return FAILED; }
                a.result = "взял " + got + (item == null ? " предметов" : " " + itemName) + (full ? " (инвентарь полон)" : "") + "; в контейнере осталось: " + summarizeInv(inv);
                return DONE;
            }
            case "put": {
                if (item == null) { a.result = "укажи item, что положить"; return FAILED; }
                int have = mob.countItem(item);
                if (have <= 0) { a.result = "у меня нет " + itemName; return FAILED; }
                int left = Math.min(have, count);
                int put = 0;
                for (int i = 0; i < inv.size() && left > 0; i++) {
                    ItemStack s = inv.getStack(i);
                    int max = item.getMaxCount();
                    if (s.isEmpty()) {
                        int n = Math.min(left, max);
                        ItemStack ns = new ItemStack(item, n);
                        if (!inv.isValid(i, ns)) continue;
                        inv.setStack(i, ns);
                        left -= n; put += n;
                    } else if (s.isOf(item) && s.getCount() < s.getMaxCount()) {
                        int n = Math.min(left, s.getMaxCount() - s.getCount());
                        s.increment(n);
                        left -= n; put += n;
                    }
                }
                inv.markDirty();
                if (put == 0) { a.result = "контейнер полон"; return FAILED; }
                mob.removeItem(item, put);
                a.result = "положил " + put + " " + itemName;
                return DONE;
            }
            default: {
                a.result = "в контейнере: " + summarizeInv(inv);
                return DONE;
            }
        }
    }

    // ---------------------------------------------------------------- бег

    /** Автопилот бежит (спринт + прыжки) на длинных маршрутах, как игрок с зажатым Ctrl. */
    private void autoRun() {
        Body b = mob.getBody();
        CompanionConfig cfg = CompanionConfig.get();
        boolean run = false, hop = false;
        if (cfg.autoSprint && current != null && !b.manualMove() && breakPos == null
                && !mob.getNavigation().isIdle() && !mob.isTouchingWater() && !mob.isSneaking()) {
            switch (current.type) {
                case "goto": case "follow_owner": case "mine": case "collect": case "hunt": case "give": case "place": case "fill":
                    run = true;
                    break;
                default:
                    break;
            }
            Path path = mob.getNavigation().getCurrentPath();
            if (path != null) {
                int remaining = path.getLength() - path.getCurrentNodeIndex();
                if (remaining < 4) run = false;
                hop = remaining >= 10;
            } else {
                run = false;
            }
        }
        b.setAutoSprint(run);
        if (!run) return;
        mob.getNavigation().setSpeed(cfg.runSpeed);
        mob.setSprinting(true);
        if (cfg.sprintJump && hop && mob.isOnGround()) {
            BlockPos head = mob.getBlockPos().up(2);
            if (w().getBlockState(head).getCollisionShape(w(), head).isEmpty()) {
                mob.getJumpControl().setActive();
            }
        }
    }

    // ---------------------------------------------------------------- бой, еда, передача

    private int doHunt(Action a) {
        ServerWorld w = w();
        String want = str(a.a, "mob", "").toLowerCase(Locale.ROOT).replace("minecraft:", "").trim();
        if (a.total == 0) a.total = Math.max(1, Math.min(20, intArg(a.a, "count", 1)));
        if (a.huntTarget != null && !a.huntTarget.isAlive()) {
            a.done++;
            a.huntTarget = null;
            a.lastMove = tick;
        }
        if (a.done >= a.total) { a.result = "убито " + a.done + " (" + want + ")"; return DONE; }
        if (a.huntTarget == null) {
            LivingEntity best = null;
            double bd = 1e18;
            for (LivingEntity e : w.getEntitiesByClass(LivingEntity.class, mob.getBoundingBox().expand(24),
                    x -> x != mob && x.isAlive() && !(x instanceof PlayerEntity))) {
                if (!Registries.ENTITY_TYPE.getId(e.getType()).getPath().equals(want)) continue;
                double d = e.squaredDistanceTo(mob);
                if (d < bd) { bd = d; best = e; }
            }
            if (best == null) {
                a.result = a.done > 0 ? "убито " + a.done + ", больше не вижу (" + want + ")" : "не вижу " + want + " поблизости";
                return a.done > 0 ? DONE : FAILED;
            }
            a.huntTarget = best;
        }
        // всё руками игрока: подойти, навести прицел, ударить — никакого «ИИ моба»
        LivingEntity t = a.huntTarget;
        Body b = mob.getBody();
        b.aimEntity(t);
        if (tick % 20 == 0) mob.equipBestWeapon();
        if (mob.distanceTo(t) > 2.6) {
            if (mob.getNavigation().isIdle() || tick % 10 == 0) mob.getNavigation().startMovingTo(t, 1.15);
        } else {
            mob.getNavigation().stop();
        }
        if (b.entityAtCrosshair(3.0) == t) {
            a.lastMove = tick;
            b.swing(t);
        }
        return RUNNING;
    }

    // ---------------------------------------------------------------- прямое управление (controls)

    private static boolean flag(JsonObject o, String k) {
        JsonElement e = o.get(k);
        if (e == null || e.isJsonNull()) return false;
        try { return e.getAsBoolean(); } catch (Exception ex) { return false; }
    }

    private static double num(JsonObject o, String k, double def) {
        JsonElement e = o.get(k);
        if (e == null || e.isJsonNull()) return def;
        try { return e.getAsDouble(); } catch (Exception ex) { return def; }
    }

    private void applyControls(JsonObject c) {
        Body b = mob.getBody();

        if (c.has("look") && c.get("look").isJsonObject()) {
            JsonObject l = c.getAsJsonObject("look");
            if (l.has("entity") && !l.get("entity").isJsonNull()) {
                String want = str(l, "entity", "").toLowerCase(Locale.ROOT).replace("minecraft:", "").trim();
                Entity e = (want.equals("owner") || want.equals("player")) ? mob.getOwner() : vision.nearestVisible(w(), want);
                if (e != null) b.lookAtEntity(e);
                else results.add("look: не вижу " + want);
            } else if (l.has("x") && l.has("y") && l.has("z")) {
                BlockPos me = mob.getBlockPos();
                b.lookAt(coord(l, "x", me.getX()) + 0.5, coord(l, "y", me.getY()) + 0.5, coord(l, "z", me.getZ()) + 0.5);
            } else if (l.has("yaw") || l.has("pitch")) {
                float y = (float) num(l, "yaw", reqYaw);
                float p = (float) num(l, "pitch", reqPitch);
                b.lookAngles(y + (float) num(l, "dyaw", 0), p + (float) num(l, "dpitch", 0));
            } else if (l.has("dyaw") || l.has("dpitch")) {
                // поправка считается от взгляда в момент запроса, а не от текущего: пока думал Gemini, голова могла сдвинуться
                b.lookAngles(reqYaw + (float) num(l, "dyaw", 0), reqPitch + (float) num(l, "dpitch", 0));
            }
        }

        if (c.has("move") && c.get("move").isJsonObject()) {
            JsonObject m = c.getAsJsonObject("move");
            boolean f = flag(m, "forward"), bk = flag(m, "back"), l = flag(m, "left"), r = flag(m, "right");
            boolean j = flag(m, "jump"), sp = flag(m, "sprint"), sn = flag(m, "sneak");
            double secs = Math.max(0.05, Math.min(10.0, num(m, "seconds", 0.5)));
            if (f || bk || l || r || j || sn) b.setKeys(f, bk, l, r, j, sp, sn, (int) Math.ceil(secs * 20));
            else b.releaseKeys();
        }

        if (c.has("attack") && !c.get("attack").isJsonNull()) {
            JsonElement e = c.get("attack");
            double secs = 0;
            try {
                if (e.getAsJsonPrimitive().isBoolean()) secs = e.getAsBoolean() ? 1.0 : 0;
                else secs = Math.max(0, Math.min(15, e.getAsDouble()));
            } catch (Exception ignored) { }
            if (secs > 0) {
                queue.clear();
                cancelCurrent();
                b.attackFor((int) Math.ceil(secs * 20));
            } else {
                b.stopAttack();
            }
        }

        if (c.has("equip") && !c.get("equip").isJsonNull()) {
            Item it = itemById(c.get("equip").getAsString());
            if (it != null && mob.countItem(it) > 0) mob.setHand(new ItemStack(it));
            else results.add("equip: нет такого предмета в инвентаре");
        }

        if (flag(c, "use")) manualUse();
    }

    /** ЛКМ как у игрока: бьёт существо под прицелом или ломает блок под прицелом. */
    private void manualAttack() {
        Body b = mob.getBody();
        if (!b.attackHeld()) {
            if (manualBreaking) { clearBreak(); manualBreaking = false; }
            return;
        }
        if (current != null && !current.type.equals("wait") && !current.type.equals("say")) return;
        Entity e = b.entityAtCrosshair(3.0);
        if (e != null) {
            if (manualBreaking) { clearBreak(); manualBreaking = false; }
            b.swing(e);
            return;
        }
        BlockHitResult bh = b.blockAtCrosshair(CompanionConfig.get().reach);
        if (bh == null) {
            if (manualBreaking) { clearBreak(); manualBreaking = false; }
            if (tick % 12 == 0) mob.swingHand(Hand.MAIN_HAND);
            return;
        }
        BlockPos bp = bh.getBlockPos();
        if (breakPos == null || !breakPos.equals(bp)) {
            clearBreak();
            if (!beginBreak(bp)) { b.stopAttack(); results.add("не могу сломать " + Registries.BLOCK.getId(w().getBlockState(bp).getBlock()).getPath()); return; }
            manualBreaking = true;
        }
        if (breakPos != null && breakStep() == 1) manualBreaking = false;
    }

    /** ПКМ: еда в руке, блок из руки на блок под прицелом, дверь/люк/калитка под прицелом. */
    private void manualUse() {
        Body b = mob.getBody();
        ItemStack held = mob.getMainHandStack();
        ServerWorld w = w();
        if (!held.isEmpty() && held.get(DataComponentTypes.FOOD) != null) {
            if (eatBest(held.getItem())) results.add("use: поел");
            else results.add("use: нечего есть");
            return;
        }
        BlockHitResult bh = b.blockAtCrosshair(CompanionConfig.get().reach);
        if (bh == null) { results.add("use: под прицелом ничего нет"); return; }
        BlockPos bp = bh.getBlockPos();
        BlockState st = w.getBlockState(bp);
        if (st.contains(Properties.OPEN)) {
            w.setBlockState(bp, st.cycle(Properties.OPEN), Block.NOTIFY_ALL);
            mob.swingHand(Hand.MAIN_HAND);
            results.add("use: открыл/закрыл " + Registries.BLOCK.getId(st.getBlock()).getPath());
            return;
        }
        Inventory cont = containerAt(bp);
        if (cont != null) {
            openSound(bp);
            mob.swingHand(Hand.MAIN_HAND);
            results.add("use: открыл " + Registries.BLOCK.getId(st.getBlock()).getPath() + ": " + summarizeInv(cont)
                    + ". Взять/положить — действие container (op take/put), печь — smelt");
            return;
        }
        if (!held.isEmpty() && held.getItem() instanceof BlockItem bi) {
            Block blk = bi.getBlock();
            if (!hasMaterial(blk)) { results.add("use: нет блока " + Registries.BLOCK.getId(blk).getPath()); return; }
            BlockPos target = bp.offset(bh.getSide());
            int r = placeAt(blk, target);
            results.add(r == 1 ? "use: поставил " + Registries.BLOCK.getId(blk).getPath() : "use: не вышло — " + placeError);
            return;
        }
        results.add("use: с этим нечего делать");
    }

    private void autoEat() {
        if (tick % 40 != 0 || mob.getHealth() > 12) return;
        eatBest(null);
    }

    private boolean eatBest(Item wanted) {
        int bi = -1;
        int bn = -1;
        for (int i = 0; i < mob.inventory.size(); i++) {
            ItemStack s = mob.inventory.getStack(i);
            if (s.isEmpty()) continue;
            FoodComponent f = s.get(DataComponentTypes.FOOD);
            if (f == null) continue;
            if (wanted != null && !s.isOf(wanted)) continue;
            Item it = s.getItem();
            if (wanted == null && (it == Items.ROTTEN_FLESH || it == Items.SPIDER_EYE || it == Items.POISONOUS_POTATO || it == Items.PUFFERFISH)) continue;
            if (f.nutrition() > bn) { bn = f.nutrition(); bi = i; }
        }
        if (bi < 0) return false;
        ItemStack s = mob.inventory.getStack(bi);
        s.decrement(1);
        if (s.isEmpty()) mob.inventory.setStack(bi, ItemStack.EMPTY);
        mob.heal(bn * 0.8f);
        mob.playSound(SoundEvents.ENTITY_GENERIC_EAT, 1.0f, 1.0f);
        mob.swingHand(Hand.MAIN_HAND);
        return true;
    }

    private int doEat(Action a) {
        String nm = str(a.a, "item", "any");
        Item wanted = (nm.equals("any") || nm.isBlank()) ? null : itemById(nm);
        if (eatBest(wanted)) { a.result = "поел"; return DONE; }
        a.result = "нет подходящей еды";
        return FAILED;
    }

    private int doGive(Action a) {
        PlayerEntity o = mob.getOwner();
        if (o == null) { a.result = "игрока нет рядом"; return FAILED; }
        Item item = itemById(str(a.a, "item", ""));
        if (item == null) { a.result = "неизвестный предмет '" + str(a.a, "item", "") + "'"; return FAILED; }
        int have = mob.countItem(item);
        if (have <= 0) { a.result = "у меня нет " + Registries.ITEM.getId(item).getPath(); return FAILED; }
        if (mob.squaredDistanceTo(o) > 9) {
            int r = walkTo(a, o.getBlockPos(), 2.5);
            if (r == FAILED) return FAILED;
            return RUNNING;
        }
        int want = Math.min(have, Math.max(1, intArg(a.a, "count", 1)));
        mob.removeItem(item, want);
        int left = want;
        while (left > 0) {
            int n = Math.min(left, new ItemStack(item).getMaxCount());
            ItemEntity e = mob.dropStack(new ItemStack(item, n));
            if (e != null) {
                e.addCommandTag("companion_drop");
            }
            left -= n;
        }
        mob.getBody().aimEntity(o);
        a.result = "отдал " + want + " " + Registries.ITEM.getId(item).getPath();
        return DONE;
    }

    // ================================================================ утилиты

    private static String str(JsonObject o, String k, String def) {
        JsonElement e = o.get(k);
        return (e == null || e.isJsonNull()) ? def : e.getAsString();
    }

    private static int intArg(JsonObject o, String k, int def) {
        JsonElement e = o.get(k);
        if (e == null || e.isJsonNull()) return def;
        try { return (int) Math.round(e.getAsDouble()); } catch (Exception ex) { return def; }
    }

    private static int coord(JsonObject o, String k, int base) {
        JsonElement e = o.get(k);
        if (e == null || e.isJsonNull()) throw new IllegalArgumentException("нет координаты " + k);
        String s = e.getAsString().trim();
        if (s.startsWith("~")) {
            String r = s.substring(1).replace("+", "").trim();
            return base + (r.isEmpty() ? 0 : (int) Math.round(Double.parseDouble(r)));
        }
        return (int) Math.floor(Double.parseDouble(s));
    }

    private static String describe(JsonObject o) {
        for (String k : new String[]{"block", "item", "mob"}) {
            if (o.has(k) && !o.get(k).isJsonNull()) {
                String c = o.has("count") ? " x" + o.get("count").getAsString() : "";
                return " " + o.get(k).getAsString() + c;
            }
        }
        return "";
    }
}
