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
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import org.lwjgl.glfw.GLFW;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
    // min profit and max cost are set in Mod Menu (see Config.java)
    static final int MIN_SALES = 3;          // sales needed in the last 3 days
    static final double MIN_MARGIN = 0.10;   // profit / cost
    static final int MIN_LISTINGS = 5;       // skip thin markets

    record Listing(String uuid, String name, String tier, long price, long start, String bytes) {}
    record Flip(Listing buy, long sellAt, long profit, long foundAt) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ConcurrentLinkedDeque<Flip> flips = new ConcurrentLinkedDeque<>();
    private final Set<String> seen = new HashSet<>(); // scanner thread only
    private long lastUpdated;
    private record Avg(double price, long volume, long at) {}
    private final Map<String, Avg> averages = new HashMap<>(); // scanner thread only

    @Override
    public void onInitializeClient() {
        Config.load();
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
        }).scheduleWithFixedDelay(this::scan, 5, 5, TimeUnit.SECONDS);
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
        g.fill(x, y, x + 200, y + 70, 0xD0101018);
        g.text(font, font.plainSubstrByWidth(f.buy().name(), 190), x + 5, y + 5, 0xFFFFAA00, true);
        g.text(font, "Buy " + coins(f.buy().price()) + "  List " + coins(f.sellAt()), x + 5, y + 19, 0xFFFFFFFF, true);
        g.text(font, "Profit ~" + coins(f.profit()), x + 5, y + 33, 0xFF55FF55, true);
        g.text(font, "J open  K skip  (" + flips.size() + " queued)", x + 5, y + 47, 0xFFAAAAAA, true);
        g.text(font, "Averages: SkyCofl", x + 5, y + 59, 0xFF777777, true);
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
            for (int i = 1; i < total; i += 8) {
                List<CompletableFuture<JsonObject>> batch = new ArrayList<>();
                for (int p = i; p < Math.min(i + 8, total); p++) batch.add(page(p));
                batch.forEach(future -> collect(future.join(), market));
            }
            lastUpdated = updated;

            // step 1: cheap filter on current lowest BINs
            List<Flip> candidates = new ArrayList<>();
            for (List<Listing> list : market.values()) {
                if (list.size() < MIN_LISTINGS) continue;
                list.sort(Comparator.comparingLong(Listing::price));
                Listing cheap = list.get(0);
                if (updated - cheap.start() >= 90_000 || seen.contains(cheap.uuid())) continue;
                Flip f = evaluate(cheap, list.get(1).price() - 1);
                if (f != null) candidates.add(f);
            }
            candidates.sort(Comparator.comparingLong(Flip::profit).reversed());

            // step 2: check the best ones against real 3 day sales
            Minecraft client = Minecraft.getInstance();
            client.execute(flips::clear);
            boolean pinged = false;
            for (Flip c : candidates.subList(0, Math.min(20, candidates.size()))) {
                String id = itemId(c.buy().bytes());
                // pets, runes and books vary too much under one id
                if (id.isEmpty() || id.equals("PET") || id.equals("RUNE") || id.equals("ENCHANTED_BOOK")) continue;
                Avg avg = average(id);
                if (avg == null || avg.volume() < MIN_SALES) continue;
                Flip f = evaluate(c.buy(), Math.min(c.sellAt(), (long) avg.price()));
                if (f == null) continue;
                seen.add(f.buy().uuid());
                boolean ping = !pinged;
                pinged = true;
                client.execute(() -> {
                    flips.add(f);
                    if (ping && client.player != null)
                        client.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1f, 1f);
                });
            }
        } catch (Exception e) {
            System.err.println("[ahflip] scan failed: " + e);
        }
    }

    private static Flip evaluate(Listing buy, long sellAt) {
        long profit = sellAt - buy.price() - fees(sellAt);
        if (buy.price() > Config.maxCost || profit < Config.minProfit
                || profit < buy.price() * MIN_MARGIN) return null;
        return new Flip(buy, sellAt, profit, System.currentTimeMillis());
    }

    private static String itemId(String base64) {
        if (base64 == null) return "";
        try (var in = new ByteArrayInputStream(Base64.getDecoder().decode(base64))) {
            return NbtIo.readCompressed(in, NbtAccounter.unlimitedHeap())
                    .getListOrEmpty("i").getCompoundOrEmpty(0)
                    .getCompoundOrEmpty("tag").getCompoundOrEmpty("ExtraAttributes")
                    .getStringOr("id", "");
        } catch (Exception e) {
            return "";
        }
    }

    // volume-weighted average sale price over the last 3 days, cached 10 minutes
    private Avg average(String id) {
        Avg cached = averages.get(id);
        if (cached != null && System.currentTimeMillis() - cached.at() < 600_000) return cached;
        try {
            Thread.sleep(700); // stay under SkyCofl's 100 requests a minute
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://sky.coflnet.com/api/item/price/"
                            + URLEncoder.encode(id, StandardCharsets.UTF_8) + "/history/week"))
                    .header("User-Agent", "ahflip/1.1").timeout(Duration.ofSeconds(10)).build();
            var res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) return null;
            Instant cutoff = Instant.now().minus(Duration.ofDays(3));
            double sum = 0;
            long volume = 0;
            for (JsonElement el : JsonParser.parseString(res.body()).getAsJsonArray()) {
                JsonObject o = el.getAsJsonObject();
                String time = o.get(o.has("time") ? "time" : "timestamp").getAsString();
                if (LocalDateTime.parse(time.substring(0, 19)).toInstant(ZoneOffset.UTC).isBefore(cutoff)) continue;
                long n = o.get("volume").getAsLong();
                sum += o.get("avg").getAsDouble() * n;
                volume += n;
            }
            Avg avg = new Avg(volume == 0 ? 0 : sum / volume, volume, System.currentTimeMillis());
            averages.put(id, avg);
            return avg;
        } catch (Exception e) {
            System.err.println("[ahflip] average failed for " + id + ": " + e);
            return null;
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
                    a.get("starting_bid").getAsLong(), a.get("start").getAsLong(),
                    // only keep item data for things you could afford
                    a.get("starting_bid").getAsLong() <= Config.maxCost ? a.get("item_bytes").getAsString() : null));
        }
    }

    // approximate BIN listing fee + claim tax; check in game (mayors can change it)
    private static long fees(long price) {
        double listing = price < 10_000_000 ? 0.01 : price < 100_000_000 ? 0.02 : 0.025;
        return (long) (price * (listing + (price > 1_000_000 ? 0.01 : 0)));
    }
}
