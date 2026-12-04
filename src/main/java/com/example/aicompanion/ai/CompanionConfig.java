package com.example.aicompanion.ai;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;

/** Настройки мода: файл config/aicompanion.json */
public class CompanionConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("aicompanion.json");
    private static CompanionConfig instance = new CompanionConfig();

    public String apiKey = "";                      // ключ Gemini
    public String model = "gemini-flash-latest";    // модель
    public String companionName = "Крис";
    public String persona = "";                     // доп. описание характера, например: "саркастичный, любит шутить"
    public int thinkIntervalMs = 2000;              // пауза между ответом Gemini и следующим запросом (0.3-2 с = быстро, но упирается в лимиты API)
    public boolean sendImage = true;                // слать Gemini кадр «глазами игрока» (картинка) вместе с описанием
    public int frameWidth = 128;                    // разрешение кадра в лучах (шире = чётче, но тяжелее серверу)
    public int frameHeight = 72;
    public int frameScale = 3;                      // во сколько раз увеличить кадр перед отправкой (128x72 -> 384x216)
    public int raysPerTick = 700;                   // сколько лучей за тик тратим на кадр (кадр обновляется каждые ~13 тиков)
    public double fov = 70;                         // вертикальный угол обзора, как в настройках игры
    public double viewDistance = 48;                // дальность зрения, блоков
    public float maxTurnPerTick = 25f;              // макс. поворот головы за тик, градусов (25 = быстрый взмах мышью)
    public boolean mobsAttackCompanion = true;      // враждебные мобы замечают и атакуют компаньона, как игрока
    public boolean saveView = false;                // писать последний кадр в config/aicompanion_view.png (отладка: что видит Gemini)
    public boolean infiniteBlocks = false;          // true = строит без расхода блоков (как в творчестве)
    public boolean allowDigging = true;             // может прокапывать туннели к цели
    public boolean autoSprint = true;               // автопилот бежит на длинных маршрутах
    public boolean sprintJump = true;               // и прыгает на бегу (как bunny-hop у игрока)
    public double runSpeed = 1.3;                   // множитель скорости бега автопилота
    public double reach = 4.4;                      // дальность рук в блоках
    public int teleportIfFarBlocks = 64;            // если игрок дальше — телепорт к нему (0 = выкл)
    public boolean debug = false;                   // показывать мысли персонажа в чате владельца

    public static CompanionConfig get() { return instance; }

    public static void load() {
        try {
            if (Files.exists(FILE)) {
                CompanionConfig c = GSON.fromJson(Files.readString(FILE), CompanionConfig.class);
                if (c != null) instance = c;
            }
            if ((instance.apiKey == null || instance.apiKey.isBlank()) && System.getenv("GEMINI_API_KEY") != null) {
                instance.apiKey = System.getenv("GEMINI_API_KEY");
            }
            save();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static void save() {
        try { Files.writeString(FILE, GSON.toJson(instance)); } catch (Exception e) { e.printStackTrace(); }
    }
}
