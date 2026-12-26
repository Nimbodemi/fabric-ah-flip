package flip;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import org.lwjgl.glfw.GLFW;

import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPInputStream;

public class Flipper implements ClientModInitializer {
    // ---- tune these ----
    static final long MIN_PROFIT = 100_000;
    static final long MAX_COST = 20_000_000;
    static final double MIN_MARGIN = 0.10;   // profit / cost
    static final int MIN_LISTINGS = 5;       // skip thin markets

    record Listing(String uuid, String name, String tier, long price, long start) {}
    record Flip(Listing buy, long sellAt, long profit, long foundAt) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ConcurrentLinkedDeque<Flip> flips = new ConcurrentLinkedDeque<>();
    private final Set<String> seen = new HashSet<>(); // scanner thread only
    private long lastUpdated;

    @Override
    public void onInitializeClient() {
        KeyMapping open = key("open", GLFW.GLFW_KEY_J);
        KeyMapping skip = key("skip", GLFW.GLFW_KEY_K);

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            flips.removeIf(f -> System.currentTimeMillis() - f.foundAt() > 60_000);
            while (skip.consumeClick()) flips.pollFirst();
            while (open.consumeClick()) {
                Flip f = flips.peekFirst();
                // one key press = one command; you click Buy yourself
                if (f != null && client.player != null)
                    client.player.connection.sendCommand("viewauction " + f.buy().uuid());
            }
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("ahflip", "panel"),
                (graphics, delta) -> draw(graphics));

        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ahflip-scanner");
            t.setDaemon(true);
            return t;
        }).scheduleWithFixedDelay(this::scan, 5, 1, TimeUnit.SECONDS);
    }

    private static KeyMapping key(String name, int code) {
        return KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.ahflip." + name, InputConstants.Type.KEYSYM, code, KeyMapping.Category.MISC));
    }

    private void draw(GuiGraphicsExtractor g) {
        Flip f = flips.peekFirst();
        if (f == null) return;
        var font = Minecraft.getInstance().font;
        int x = g.guiWidth() - 210, y = 10;
        g.fill(x, y, x + 200, y + 62, 0xD0101018);
        g.text(font, font.plainSubstrByWidth(f.buy().name(), 190), x + 5, y + 5, 0xFFFFAA00, true);
        g.text(font, "Buy " + coins(f.buy().price()) + "  List " + coins(f.sellAt()), x + 5, y + 19, 0xFFFFFFFF, true);
        g.text(font, "Profit ~" + coins(f.profit()), x + 5, y + 33, 0xFF55FF55, true);
        g.text(font, "J open  K skip  (" + flips.size() + " queued)", x + 5, y + 47, 0xFFAAAAAA, true);
    }

    private static String coins(long n) {
        return n >= 1_000_000 ? String.format("%.2fm", n / 1e6) : (n / 1000) + "k";
    }

    private CompletableFuture<JsonObject> page(int n) {
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.hypixel.net/v2/skyblock/auctions?page=" + n))
                .header("Accept-Encoding", "gzip").timeout(Duration.ofSeconds(15)).build();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream()).thenApply(res -> {
            try (var raw = res.body()) {
                if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
                var in = res.headers().firstValue("Content-Encoding").orElse("").equals("gzip")
                        ? new GZIPInputStream(raw) : raw;
                return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });
    }

    private void scan() {
        try {
            JsonObject first = page(0).join();
            long updated = first.get("lastUpdated").getAsLong();
            if (updated == lastUpdated) return;

            Map<String, List<Listing>> market = new HashMap<>();
            collect(first, market);
            int total = first.get("totalPages").getAsInt();
            for (int i = 1; i < total; i += 20) {
                List<CompletableFuture<JsonObject>> batch = new ArrayList<>();
                for (int p = i; p < Math.min(i + 20, total); p++) batch.add(page(p));
                batch.forEach(future -> collect(future.join(), market));
            }
            lastUpdated = updated;

            List<Flip> found = new ArrayList<>();
            for (List<Listing> list : market.values()) {
                if (list.size() < MIN_LISTINGS) continue;
                list.sort(Comparator.comparingLong(Listing::price));
                Listing cheap = list.get(0);
                long sellAt = list.get(1).price() - 1;
                long profit = sellAt - cheap.price() - fees(sellAt);
                if (cheap.price() <= MAX_COST && profit >= MIN_PROFIT
                        && profit >= cheap.price() * MIN_MARGIN
                        && updated - cheap.start() < 90_000   // new listings only
                        && seen.add(cheap.uuid()))
                    found.add(new Flip(cheap, sellAt, profit, System.currentTimeMillis()));
            }
            if (found.isEmpty()) return;
            found.sort(Comparator.comparingLong(Flip::profit).reversed());
            Minecraft client = Minecraft.getInstance();
            client.execute(() -> {
                flips.clear();
                flips.addAll(found);
                if (client.player != null)
                    client.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1f, 1f);
            });
        } catch (Exception e) {
            System.err.println("[ahflip] scan failed: " + e);
        }
    }

    private static void collect(JsonObject page, Map<String, List<Listing>> market) {
        for (JsonElement el : page.getAsJsonArray("auctions")) {
            JsonObject a = el.getAsJsonObject();
            if (!a.has("bin") || !a.get("bin").getAsBoolean()) continue;
            String name = a.get("item_name").getAsString();
            // same name, very different value
            if (name.equals("Enchanted Book") || name.contains("Rune")) continue;
            String tier = a.get("tier").getAsString();
            market.computeIfAbsent(name + "|" + tier, k -> new ArrayList<>()).add(new Listing(
                    a.get("uuid").getAsString(), name, tier,
                    a.get("starting_bid").getAsLong(), a.get("start").getAsLong()));
        }
    }

    // approximate BIN listing fee + claim tax; check in game (mayors can change it)
    private static long fees(long price) {
        double listing = price < 10_000_000 ? 0.01 : price < 100_000_000 ? 0.02 : 0.025;
        return (long) (price * (listing + (price > 1_000_000 ? 0.01 : 0)));
    }
}
