package flip;

import net.fabricmc.loader.api.FabricLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class Config {
    public static volatile long minProfit = 500_000;
    public static volatile long maxCost = 20_000_000;
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("ahflip.txt");

    static void load() {
        try {
            List<String> lines = Files.readAllLines(FILE);
            minProfit = Long.parseLong(lines.get(0));
            maxCost = Long.parseLong(lines.get(1));
        } catch (Exception ignored) {
            // no file yet: keep defaults
        }
    }

    static void save() {
        try {
            Files.write(FILE, List.of(Long.toString(minProfit), Long.toString(maxCost)));
        } catch (Exception e) {
            System.err.println("[ahflip] config save failed: " + e);
        }
    }

    // accepts 500000, 500k, 1.5m; returns fallback if unreadable
    static long parse(String text, long fallback) {
        String t = text.trim().toLowerCase().replace(",", "").replace("_", "");
        long unit = t.endsWith("k") ? 1_000 : t.endsWith("m") ? 1_000_000 : t.endsWith("b") ? 1_000_000_000 : 1;
        if (unit > 1) t = t.substring(0, t.length() - 1);
        try {
            double v = Double.parseDouble(t) * unit;
            return v >= 0 ? (long) v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
