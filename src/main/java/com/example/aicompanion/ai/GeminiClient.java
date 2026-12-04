package com.example.aicompanion.ai;

import com.google.gson.*;
import net.fabricmc.loader.api.FabricLoader;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.Base64;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class GeminiClient {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    /** Один запрос «состояние (+ кадр глазами игрока) -> JSON с управлением и планом действий». */
    public static CompletableFuture<String> askJson(String systemPrompt, String userText,
                                                    int[] rgb, int imgW, int imgH, int scale) {
        CompanionConfig cfg = CompanionConfig.get();
        if (cfg.apiKey == null || cfg.apiKey.isBlank()) {
            return CompletableFuture.completedFuture("(API-ключ не задан: /companion key <ключ>)");
        }
        JsonObject body = new JsonObject();
        JsonObject sys = new JsonObject();
        JsonArray sysParts = new JsonArray();
        JsonObject sysText = new JsonObject();
        sysText.addProperty("text", systemPrompt);
        sysParts.add(sysText);
        sys.add("parts", sysParts);
        body.add("systemInstruction", sys);

        JsonArray contents = new JsonArray();
        JsonObject c = new JsonObject();
        c.addProperty("role", "user");
        JsonArray parts = new JsonArray();
        JsonObject p = new JsonObject();
        p.addProperty("text", userText);
        parts.add(p);
        c.add("parts", parts);
        contents.add(c);
        body.add("contents", contents);
        final int[] frame = rgb;

        JsonObject gen = new JsonObject();
        gen.addProperty("responseMimeType", "application/json");
        gen.addProperty("temperature", 0.8);
        body.add("generationConfig", gen);

        final String model = cfg.model;
        final String key = cfg.apiKey.trim();
        final boolean save = cfg.saveView;
        // PNG кодируем уже не в потоке сервера
        return CompletableFuture.supplyAsync(() -> {
            if (frame != null && imgW > 0 && imgH > 0) {
                try {
                    byte[] png = encodePng(frame, imgW, imgH, Math.max(1, Math.min(6, scale)));
                    JsonObject inline = new JsonObject();
                    inline.addProperty("mimeType", "image/png");
                    inline.addProperty("data", Base64.getEncoder().encodeToString(png));
                    JsonObject ip = new JsonObject();
                    ip.add("inlineData", inline);
                    parts.add(ip);
                    if (save) {
                        try {
                            Files.write(FabricLoader.getInstance().getConfigDir().resolve("aicompanion_view.png"), png);
                        } catch (Exception ignored) { }
                    }
                } catch (Exception e) {
                    // без картинки — только текстом
                }
            }
            return send(model, key, body.toString());
        });
    }

    /** Кадр в PNG: увеличивает в scale раз (ближайший сосед) и рисует прицел в центре, как в игре. */
    private static byte[] encodePng(int[] rgb, int w, int h, int scale) throws Exception {
        int ow = w * scale, oh = h * scale;
        BufferedImage img = new BufferedImage(ow, oh, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < oh; y++) {
            int sy = y / scale;
            for (int x = 0; x < ow; x++) {
                img.setRGB(x, y, rgb[sy * w + (x / scale)]);
            }
        }
        int cx = ow / 2, cy = oh / 2, arm = Math.max(3, scale * 3), gap = Math.max(1, scale);
        for (int i = gap; i <= arm; i++) {
            img.setRGB(cx + i, cy, 0xFFFFFF);
            img.setRGB(cx - i, cy, 0xFFFFFF);
            img.setRGB(cx, cy + i, 0xFFFFFF);
            img.setRGB(cx, cy - i, 0xFFFFFF);
        }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bo);
        return bo.toByteArray();
    }

    /** До 3 попыток: при 429/500/503 и при сетевых сбоях. */
    private static String send(String model, String key, String json) {
        String last = "(неизвестная ошибка)";
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent"))
                        .timeout(Duration.ofSeconds(60))
                        .header("Content-Type", "application/json")
                        .header("x-goog-api-key", key)
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                int code = resp.statusCode();
                if (code == 200) {
                    return parseAnswer(resp.body());
                }
                last = "(ошибка Gemini " + code + ": " + errorMessage(resp.body()) + ")";
                if (code != 429 && code != 500 && code != 503) {
                    return last;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "(запрос прерван)";
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : ": " + e.getMessage();
                last = "(нет связи с Gemini - " + e.getClass().getSimpleName() + msg + ")";
            }
            if (attempt < 3) {
                try { Thread.sleep(2500L * attempt); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return last;
                }
            }
        }
        return last;
    }

    private static String parseAnswer(String body) {
        try {
            JsonObject json = JsonParser.parseString(body).getAsJsonObject();
            JsonArray parts = json.getAsJsonArray("candidates").get(0).getAsJsonObject()
                    .getAsJsonObject("content").getAsJsonArray("parts");
            StringBuilder sb = new StringBuilder();
            for (JsonElement el : parts) {
                JsonObject po = el.getAsJsonObject();
                if (po.has("text")) sb.append(po.get("text").getAsString());
            }
            String s = sb.toString().trim();
            return s.isEmpty() ? "(пустой ответ)" : s;
        } catch (Exception e) {
            return "(пустой или заблокированный ответ)";
        }
    }

    private static String errorMessage(String body) {
        try {
            String m = JsonParser.parseString(body).getAsJsonObject()
                    .getAsJsonObject("error").get("message").getAsString();
            return m.length() > 140 ? m.substring(0, 140) + "..." : m;
        } catch (Exception e) {
            return "без подробностей";
        }
    }
}
