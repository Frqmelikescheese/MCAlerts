package com.frqme.mCAlerts;

import com.google.gson.*;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.jetbrains.annotations.NotNull;

import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class MCAlerts extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    // ── HTTP client ──────────────────────────────────────────────────────────
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .build();

    // ── Alert ID dedup — expires after 90 s so ongoing sirens keep firing ───
    private final Map<String, Long> seenAlertIds = new ConcurrentHashMap<>();

    private final Map<UUID, String>   playerCities          = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean>  englishPlayers         = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean>  socialEnabled          = new ConcurrentHashMap<>();
    private final List<String>        allCities              = new ArrayList<>();
    private final Map<String, String> englishToHebrewCities  = new HashMap<>();

    // ── In-memory history (also written to disk for persistence) ─────────────
    private final LinkedList<String>    alertHistory = new LinkedList<>();
    private final LinkedList<AlertData> rawHistory   = new LinkedList<>();

    private final Map<String, Location> holograms        = new HashMap<>();
    private final Map<String, UUID>     hologramEntities = new HashMap<>();

    private final Map<UUID, Integer> guiPage          = new HashMap<>();
    private final Map<UUID, String>  guiFilter        = new HashMap<>();
    private final Set<UUID>          searchingPlayers = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<UUID, String>  pendingConfirmType = new HashMap<>();
    private final Map<UUID, Long>    pendingConfirmTime = new HashMap<>();

    private int geoBlockWarnCount = 0;

    private static final String  GLOBAL_CITY = "ALL_CITIES";
    private static final ZoneId  ISRAEL_ZONE = ZoneId.of("Asia/Jerusalem");
    private static final int     MAX_HISTORY = 200;

    private final Map<String, String> translations = new HashMap<>();

    private static final String ALERT_URL = "https://www.oref.org.il/WarningMessages/alert/alerts.json";
    private static final String UA        = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final String REFERER   = "https://www.oref.org.il/";

    // ── Alert type classification ────────────────────────────────────────────
    // SIREN   = rockets/missiles, hostile aircraft, infiltration → RED, title + chat, city-targeted only
    // PREWARN = early warning, life-saving instructions          → YELLOW, actionbar (city) + chat (everyone)
    // ENDED   = event ended                                      → GREEN, chat to everyone
    private enum AlertType { SIREN, PREWARN, ENDED }

    private static final Set<String> SIREN_TITLES = Set.of(
            "ירי רקטות וטילים",
            "חדירת כלי טיס עוין",
            "חדירת מחבלים",
            "רעידת אדמה",
            "צבע אדום"
    );
    private static final Set<String> PREWARN_TITLES = Set.of(
            "התרעה מוקדמת - זיהוי שיגור",
            "הנחיות מצילות חיים",
            "דקות ספורות לכניסה למרחב מוגן"
    );
    private static final Set<String> ENDED_TITLES = Set.of(
            "סיום האירוע"
    );

    // ── Persistent history file ──────────────────────────────────────────────
    private File historyFile;

    // ═══════════════════════════════════════════════════════════════════════
    //  Lifecycle
    // ═══════════════════════════════════════════════════════════════════════

    @Override
    public void onEnable() {
        saveDefaultConfig();
        historyFile = new File(getDataFolder(), "alerts-history.json");
        loadHistoryFromDisk();
        loadPlayerData();
        loadHolograms();
        initTranslations();

        getServer().getPluginManager().registerEvents(this, this);
        getCommand("mcalerts").setExecutor(this);
        getCommand("mcalerts").setTabCompleter(this);

        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null)
            new MCAlertsPlaceholderExpansion(this).register();

        fetchFullCityList();

        Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::pollAlerts, 20L, 20L);
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::pruneSeenAlerts, 600L, 600L);
        Bukkit.getScheduler().runTaskLater(this, this::updateAllHolograms, 40L);

        getLogger().info("[MCAlerts] Enabled. Polling: " + ALERT_URL);
        getLogger().info("[MCAlerts] Loaded " + rawHistory.size() + " alerts from persistent history.");
    }

    @Override
    public void onDisable() {
        hologramEntities.values().forEach(uuid -> {
            Entity e = Bukkit.getEntity(uuid);
            if (e != null) e.remove();
        });
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Persistent history
    // ═══════════════════════════════════════════════════════════════════════

    private void loadHistoryFromDisk() {
        if (!historyFile.exists()) return;
        try (Reader r = new FileReader(historyFile)) {
            JsonArray arr = JsonParser.parseReader(r).getAsJsonArray();
            for (int i = arr.size() - 1; i >= 0; i--) {
                JsonObject o   = arr.get(i).getAsJsonObject();
                String title   = o.get("title").getAsString();
                String areas   = o.get("areas").getAsString();
                String time    = o.get("time").getAsString();
                String color   = o.get("color").getAsString();
                String date    = o.has("date") ? o.get("date").getAsString() : "";

                AlertData d = new AlertData(title, areas, time, color, date);
                rawHistory.addFirst(d);
                alertHistory.addFirst("§7[" + date + " " + time + "] " + color + title + " §8- §f" + areas);
            }
            while (rawHistory.size() > MAX_HISTORY)  { rawHistory.removeLast(); alertHistory.removeLast(); }
        } catch (Exception e) {
            getLogger().warning("[MCAlerts] Could not load history file: " + e.getMessage());
        }
    }

    private void saveHistoryToDisk() {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                if (!getDataFolder().exists()) getDataFolder().mkdirs();
                JsonArray arr = new JsonArray();
                for (AlertData d : rawHistory) {
                    JsonObject o = new JsonObject();
                    o.addProperty("title", d.title);
                    o.addProperty("areas", d.areas);
                    o.addProperty("time",  d.time);
                    o.addProperty("color", d.color);
                    o.addProperty("date",  d.date);
                    arr.add(o);
                }
                try (Writer w = new FileWriter(historyFile)) {
                    new GsonBuilder().setPrettyPrinting().create().toJson(arr, w);
                }
            } catch (Exception e) {
                getLogger().warning("[MCAlerts] Could not save history: " + e.getMessage());
            }
        });
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Translations
    // ═══════════════════════════════════════════════════════════════════════

    private void initTranslations() {
        translations.put("ירי רקטות וטילים",              "Rocket Fire");
        translations.put("חדירת כלי טיס עוין",             "Hostile Aircraft Infiltration");
        translations.put("חדירת מחבלים",                   "Terrorist Infiltration");
        translations.put("רעידת אדמה",                      "Earthquake");
        translations.put("צבע אדום",                        "Red Alert");
        translations.put("סיום האירוע",                     "Incident Ended");
        translations.put("הנחיות מצילות חיים",              "Life-Saving Instructions");
        translations.put("התרעה מוקדמת - זיהוי שיגור",     "Early Warning – Launch Detected");
        translations.put("דקות ספורות לכניסה למרחב מוגן",   "Minutes to Reach Shelter");
    }

    private String translate(String text, boolean toEnglish) {
        if (!toEnglish) return text;
        return translations.getOrDefault(text, text);
    }

    // ─── Classify the alert type ─────────────────────────────────────────────
    private AlertType classifyAlert(String title, int category) {
        if (ENDED_TITLES.contains(title))   return AlertType.ENDED;
        if (PREWARN_TITLES.contains(title)) return AlertType.PREWARN;
        if (SIREN_TITLES.contains(title))   return AlertType.SIREN;
        // Fallback: oref category 1 = immediate threat
        return (category == 1) ? AlertType.SIREN : AlertType.PREWARN;
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  City list
    // ═══════════════════════════════════════════════════════════════════════

    private void fetchFullCityList() {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("https://data.gov.il/api/3/action/datastore_search?resource_id=5c78e9fa-c2e2-4771-93ff-7f400a12f7ba&limit=32000"))
                        .header("User-Agent", UA).GET().build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) return;
                var records = JsonParser.parseString(resp.body()).getAsJsonObject()
                        .getAsJsonObject("result").getAsJsonArray("records");
                allCities.clear();
                englishToHebrewCities.clear();
                for (int i = 0; i < records.size(); i++) {
                    var obj = records.get(i).getAsJsonObject();
                    String heb = obj.get("שם_ישוב").getAsString().trim();
                    String eng = obj.get("שם_ישוב_לועזי").getAsString().trim().toLowerCase();
                    if (!heb.isEmpty() && !heb.equals("לא רשום")) {
                        allCities.add(heb);
                        if (!eng.isEmpty()) englishToHebrewCities.put(eng, heb);
                    }
                }
                Collections.sort(allCities);
                getLogger().info("[MCAlerts] Loaded " + allCities.size() + " cities.");
            } catch (Exception e) {
                getLogger().warning("[MCAlerts] Failed to load city list: " + e.getMessage());
            }
        });
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Persistence (player data + holograms)
    // ═══════════════════════════════════════════════════════════════════════

    private void loadPlayerData() {
        ConfigurationSection players = getConfig().getConfigurationSection("players");
        if (players == null) return;
        for (String key : players.getKeys(false)) {
            UUID uuid = UUID.fromString(key);
            playerCities.put(uuid,   getConfig().getString("players." + key + ".city",    "None"));
            englishPlayers.put(uuid, getConfig().getBoolean("players." + key + ".english", false));
            socialEnabled.put(uuid,  getConfig().getBoolean("players." + key + ".social",  true));
        }
    }

    private void loadHolograms() {
        ConfigurationSection section = getConfig().getConfigurationSection("holograms");
        if (section == null) return;
        for (String id : section.getKeys(false)) holograms.put(id, section.getLocation(id));
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Commands
    // ═══════════════════════════════════════════════════════════════════════

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command cmd,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) return true;

        if (args.length > 0) {
            switch (args[0].toLowerCase()) {
                case "safe"    -> { handleSafeClick(player);   return true; }
                case "history" -> { showHistory(player);        return true; }
                case "testapi" -> { handleTestApi(player);      return true; }
                case "test" -> {
                    if (!player.hasPermission("mcalerts.test")) break;
                    handleTestCommand(player, args.length > 1 ? args[1].toLowerCase() : "");
                    return true;
                }
                case "confirm" -> {
                    if (!player.hasPermission("mcalerts.confirm")) break;
                    handleConfirmCommand(player);
                    return true;
                }
                case "clearhistory" -> {
                    if (!player.hasPermission("mcalerts.clear")) break;
                    alertHistory.clear();
                    rawHistory.clear();
                    saveHistoryToDisk();
                    updateAllHolograms();
                    player.sendMessage("§aHistory cleared.");
                    return true;
                }
                case "hologram" -> {
                    if (!player.hasPermission("mcalerts.test")) break;
                    handleHologramCommand(player, args);
                    return true;
                }
            }
        }

        openCityGUI(player, 0, null);
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1)
            return List.of("history", "test", "testapi", "confirm", "clearhistory", "hologram")
                    .stream().filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        if (args.length == 2 && args[0].equalsIgnoreCase("test"))
            return List.of("rocket", "aircraft", "prewarn", "end", "warning")
                    .stream().filter(s -> s.startsWith(args[1].toLowerCase())).toList();
        if (args.length == 2 && args[0].equalsIgnoreCase("hologram"))
            return List.of("create", "delete", "list")
                    .stream().filter(s -> s.startsWith(args[1].toLowerCase())).toList();
        return Collections.emptyList();
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  /mcalerts testapi
    // ═══════════════════════════════════════════════════════════════════════

    private void handleTestApi(Player player) {
        player.sendMessage("§b[MCAlerts] §fTesting API… please wait.");

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {

            String liveStatus;
            try {
                HttpResponse<String> resp = httpClient.send(
                        buildOrefRequest(getConfig().getString("alert-url", ALERT_URL)),
                        HttpResponse.BodyHandlers.ofString());
                String body = cleanBody(resp.body());

                if (resp.statusCode() == 403 || resp.statusCode() == 401) {
                    liveStatus = "§c✗ BLOCKED (HTTP " + resp.statusCode() + ") — your server IP is geo-blocked by oref.";
                } else if (resp.statusCode() != 200) {
                    liveStatus = "§c✗ HTTP " + resp.statusCode();
                } else if (body.isEmpty()) {
                    liveStatus = "§a✓ Reachable §7(no active alert — empty body is normal)";
                } else if (body.startsWith("{")) {
                    var json = JsonParser.parseString(body).getAsJsonObject();
                    String title = json.has("title") ? json.get("title").getAsString() : "?";
                    int areas = json.has("data") ? json.getAsJsonArray("data").size() : 0;
                    liveStatus = "§c⚠ ACTIVE ALERT NOW: §f" + title + " §7(" + areas + " areas)";
                } else {
                    liveStatus = "§e✗ Unexpected: " + body.substring(0, Math.min(60, body.length()));
                }
            } catch (java.net.http.HttpTimeoutException e) {
                liveStatus = "§c✗ Timeout (geo-blocked or server down)";
            } catch (Exception e) {
                liveStatus = "§c✗ " + e.getMessage();
            }

            ZonedDateTime oneHourAgo = ZonedDateTime.now(ISRAEL_ZONE).minusHours(1);
            DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss");
            DateTimeFormatter fullFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

            int lastHourCount = 0;
            List<String> lastHourLines = new ArrayList<>();

            for (AlertData d : rawHistory) {
                try {
                    String dateTimeStr = (d.date.isEmpty() ? "" : d.date + " ") + d.time;
                    ZonedDateTime alertTime;
                    if (d.date.isEmpty()) {
                        java.time.LocalTime t = java.time.LocalTime.parse(d.time, timeFmt);
                        alertTime = ZonedDateTime.now(ISRAEL_ZONE)
                                .withHour(t.getHour()).withMinute(t.getMinute()).withSecond(t.getSecond()).withNano(0);
                        if (alertTime.isAfter(ZonedDateTime.now(ISRAEL_ZONE))) alertTime = alertTime.minusDays(1);
                    } else {
                        alertTime = java.time.LocalDateTime.parse(dateTimeStr, fullFmt).atZone(ISRAEL_ZONE);
                    }
                    if (alertTime.isAfter(oneHourAgo)) {
                        lastHourCount++;
                        if (lastHourLines.size() < 8) {
                            String displayTime = "[" + alertTime.format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "]";
                            lastHourLines.add("§7  " + displayTime + " " + d.color + d.title + " §8— §e" + d.areas);
                        }
                    }
                } catch (Exception ignored) {}
            }

            final String       finalLive  = liveStatus;
            final int          finalCount = lastHourCount;
            final List<String> finalLines = new ArrayList<>(lastHourLines);
            final int          totalStored = rawHistory.size();

            Bukkit.getScheduler().runTask(this, () -> {
                player.sendMessage("§6§l════ MCAlerts API Test ════");
                player.sendMessage("§bLive Endpoint: " + finalLive);
                player.sendMessage("§bTotal alerts in history: §f" + totalStored + " §7(persisted across restarts)");
                player.sendMessage("§bAlerts in the last hour: " + (finalCount == 0 ? "§a0 — all clear" : "§c" + finalCount));
                if (!finalLines.isEmpty()) {
                    player.sendMessage("§7Last hour (up to 8):");
                    finalLines.forEach(player::sendMessage);
                    if (finalCount > 8) player.sendMessage("§7  ... and §c" + (finalCount - 8) + " §7more.");
                }
                if (finalLive.contains("BLOCKED") || finalLive.contains("Timeout"))
                    player.sendMessage("§e⚠ oref.org.il blocks non-Israeli IPs. Set 'alert-url' in config.yml to a proxy URL.");
                player.sendMessage("§6§l══════════════════════");
            });
        });
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Live alert polling
    // ═══════════════════════════════════════════════════════════════════════

    private void pruneSeenAlerts() {
        long now = System.currentTimeMillis();
        seenAlertIds.entrySet().removeIf(e -> now - e.getValue() > 90_000L);
    }

    private void pollAlerts() {
        try {
            HttpResponse<String> response = httpClient.send(
                    buildOrefRequest(getConfig().getString("alert-url", ALERT_URL)),
                    HttpResponse.BodyHandlers.ofString());

            int status = response.statusCode();

            if (status == 403 || status == 401 || status == 503) {
                geoBlockWarnCount++;
                if (geoBlockWarnCount == 1 || geoBlockWarnCount % 300 == 0)
                    getLogger().warning("[MCAlerts] HTTP " + status + " — geo-blocked by oref.org.il. "
                            + "Set 'alert-url' in config.yml to a proxy. Count: " + geoBlockWarnCount);
                return;
            }
            geoBlockWarnCount = 0;

            if (status != 200) { getLogger().warning("[MCAlerts] Unexpected HTTP " + status); return; }

            String body = cleanBody(response.body());
            if (body.isEmpty() || body.length() < 5) return;

            if (!body.startsWith("{")) {
                getLogger().warning("[MCAlerts] Non-JSON response: " + body.substring(0, Math.min(80, body.length())));
                return;
            }

            var json = JsonParser.parseString(body).getAsJsonObject();

            String id = json.has("id") ? json.get("id").getAsString() : "";
            if (!id.isEmpty()) {
                if (seenAlertIds.containsKey(id)) return;
                seenAlertIds.put(id, System.currentTimeMillis());
            }

            String title    = json.has("title")    ? json.get("title").getAsString() : "Unknown";
            int    category = json.has("category") ? json.get("category").getAsInt() : 0;

            JsonArray areas = json.has("data") ? json.getAsJsonArray("data") : new JsonArray();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < areas.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(areas.get(i).getAsString());
            }

            broadcastAlert(title, sb.toString(), category, false);

        } catch (java.net.http.HttpTimeoutException ignored) {
        } catch (Exception e) {
            getLogger().warning("[MCAlerts] Poll error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private HttpRequest buildOrefRequest(String url) {
        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("User-Agent",       UA)
                .header("Referer",          REFERER)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Accept",           "application/json, text/javascript, */*; q=0.01")
                .header("Accept-Language",  "he-IL,he;q=0.9,en-US;q=0.8,en;q=0.7")
                .header("Cache-Control",    "no-cache")
                .header("Pragma",           "no-cache")
                .GET().build();
    }

    private String cleanBody(String raw) {
        if (raw == null) return "";
        return raw.replace("\uFEFF", "").replace("\r", "").trim();
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Broadcast — the core logic
    //
    //  SIREN   (rockets, aircraft, infiltration, earthquake, red alert):
    //    • Title on screen (huge red) + chat in RED — ONLY players whose city matches
    //    • Safety check-in button 10 min later (social enabled)
    //
    //  PREWARN (early warning, life-saving instructions, minutes-to-shelter):
    //    • Chat in YELLOW → ALL players (everyone needs to know)
    //    • ActionBar in YELLOW → only players whose city matches
    //
    //  ENDED   (event ended):
    //    • Chat in GREEN → ALL players, no targeting needed
    // ═══════════════════════════════════════════════════════════════════════

    private void broadcastAlert(String title, String areasStr, int category, boolean isTest) {
        AlertType type = classifyAlert(title, category);

        // Color code stored in history
        String historyColor = switch (type) {
            case SIREN   -> "§c";
            case PREWARN -> "§e";
            case ENDED   -> "§a";
        };

        new BukkitRunnable() {
            @Override public void run() {
                ZonedDateTime now = ZonedDateTime.now(ISRAEL_ZONE);
                String time = now.format(DateTimeFormatter.ofPattern("HH:mm:ss"));
                String date = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));

                AlertData d = new AlertData(title, areasStr, time, historyColor, date);
                rawHistory.addFirst(d);
                alertHistory.addFirst("§7[" + date + " " + time + "] " + historyColor + title + " §8- §f" + areasStr);

                while (rawHistory.size()   > MAX_HISTORY) rawHistory.removeLast();
                while (alertHistory.size() > MAX_HISTORY) alertHistory.removeLast();

                saveHistoryToDisk();
                updateAllHolograms();

                List<String> areaList = Arrays.asList(areasStr.split(", "));

                for (Player player : Bukkit.getOnlinePlayers()) {
                    String  city        = playerCities.get(player.getUniqueId());
                    boolean toEng       = englishPlayers.getOrDefault(player.getUniqueId(), false);
                    boolean cityMatches = isTest || (city != null
                            && (city.equals(GLOBAL_CITY) || areaList.contains(city)));

                    String dTitle  = translate(title,    toEng);
                    String dAreas  = translate(areasStr, toEng);

                    switch (type) {

                        // ── SIREN: title + chat, city-targeted only ─────────────────────
                        case SIREN -> {
                            if (!cityMatches) continue;

                            // Full-screen title (stays for ~4 s)
                            player.sendTitle(
                                    "§c§l⚠ " + dTitle,
                                    "§f" + dAreas + " — §c§lRUN TO SHELTER",
                                    5, 80, 20
                            );

                            // Chat message — red
                            player.sendMessage("§c§l[MCAlerts] §c" + dTitle + ": §f" + dAreas);

                            // Sound — urgent pling
                            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 0.5f);

                            // Safety check-in 10 minutes later
                            if (socialEnabled.getOrDefault(player.getUniqueId(), true)) {
                                final boolean eng = toEng;
                                new BukkitRunnable() {
                                    @Override public void run() {
                                        if (!player.isOnline()) return;
                                        Component safetyMsg = eng
                                                ? Component.text("§b§l[MCAlerts] §fAre you safe? ")
                                                .append(Component.text("§a§l[YES, I'M SAFE]")
                                                        .clickEvent(ClickEvent.runCommand("/mcalerts safe"))
                                                        .decoration(TextDecoration.UNDERLINED, true))
                                                : Component.text("§b§l[MCAlerts] §fהאם אתה בטוח? ")
                                                .append(Component.text("§a§l[כן, אני בטוח]")
                                                        .clickEvent(ClickEvent.runCommand("/mcalerts safe"))
                                                        .decoration(TextDecoration.UNDERLINED, true));
                                        player.sendMessage(" ");
                                        player.sendMessage(safetyMsg);
                                        player.sendMessage(" ");
                                    }
                                }.runTaskLater(MCAlerts.this, 12000L); // 10 minutes
                            }
                        }

                        // ── PREWARN: chat → everyone, actionbar → city match only ───────
                        case PREWARN -> {
                            // Chat to everyone
                            player.sendMessage("§e§l[MCAlerts] §e" + dTitle + ": §f" + dAreas);

                            // ActionBar only if their city is affected
                            if (cityMatches) {
                                player.sendActionBar(Component.text(
                                        "§e§l⚠ " + dTitle + ": §f" + dAreas));
                                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 1f, 1.5f);
                            }
                        }

                        // ── ENDED: chat to everyone in green ────────────────────────────
                        case ENDED -> {
                            player.sendMessage("§a§l[MCAlerts] §a" + dTitle + ": §f" + dAreas);
                        }
                    }
                }
            }
        }.runTask(this);
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Test / confirm / safe
    // ═══════════════════════════════════════════════════════════════════════

    private void handleSafeClick(Player player) {
        if (!socialEnabled.getOrDefault(player.getUniqueId(), true)) return;
        boolean toEng = englishPlayers.getOrDefault(player.getUniqueId(), false);
        String msg = toEng
                ? "§b§l[MCAlerts] §e" + player.getName() + " §freported they are safe! §b❤️"
                : "§b§l[MCAlerts] §fהשחקן §e" + player.getName() + " §fדיווח שהוא במרחב מוגן ובטוח! §b❤";
        for (Player p : Bukkit.getOnlinePlayers())
            if (socialEnabled.getOrDefault(p.getUniqueId(), true)) p.sendMessage(msg);
    }

    private void handleTestCommand(Player player, String type) {
        pendingConfirmType.put(player.getUniqueId(), type);
        pendingConfirmTime.put(player.getUniqueId(), System.currentTimeMillis());
        player.sendMessage("§c§lזהירות! §fאתה עומד לשלוח התראת דמה (" + type
                + "). הקלד §6/mcalerts confirm §eלאישור.");
    }

    private void handleConfirmCommand(Player player) {
        UUID uuid = player.getUniqueId();
        if (pendingConfirmTime.containsKey(uuid)
                && (System.currentTimeMillis() - pendingConfirmTime.get(uuid)) < 30_000) {
            String type = pendingConfirmType.remove(uuid);
            pendingConfirmTime.remove(uuid);
            // category 1 = siren, 0 = prewarn/other
            switch (type) {
                case "rocket"   -> broadcastAlert("ירי רקטות וטילים",          "בדיקת מערכת", 1, true);
                case "aircraft" -> broadcastAlert("חדירת כלי טיס עוין",         "בדיקת מערכת", 1, true);
                case "prewarn"  -> broadcastAlert("התרעה מוקדמת - זיהוי שיגור", "בדיקת מערכת", 0, true);
                case "end"      -> broadcastAlert("סיום האירוע",                 "בדיקת מערכת", 0, true);
                case "warning"  -> broadcastAlert("הנחיות מצילות חיים",          "בדיקת מערכת", 0, true);
            }
            player.sendMessage("§a[MCAlerts] Test broadcasted.");
        }
    }

    private void showHistory(Player player) {
        player.sendMessage("§6§l=== Alert History (" + rawHistory.size() + " stored) ===");
        if (alertHistory.isEmpty()) { player.sendMessage("§7No history."); return; }
        int shown = 0;
        for (String line : alertHistory) {
            if (shown++ >= 20) break;
            player.sendMessage(line);
        }
        if (rawHistory.size() > 20)
            player.sendMessage("§7... and §f" + (rawHistory.size() - 20) + " §7more (use /mcalerts testapi to see last-hour summary).");
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Holograms
    // ═══════════════════════════════════════════════════════════════════════

    private void handleHologramCommand(Player player, String[] args) {
        if (args.length < 2) { player.sendMessage("§cUsage: /mcalerts hologram <create|delete|list> [id]"); return; }
        String action = args[1].toLowerCase();
        if (action.equals("create")) {
            if (args.length < 3) { player.sendMessage("§cProvide an ID."); return; }
            String id = args[2];
            holograms.put(id, player.getLocation());
            getConfig().set("holograms." + id, player.getLocation());
            saveConfig();
            updateAllHolograms();
            player.sendMessage("§aHologram '" + id + "' created at your location.");
        } else if (action.equals("delete")) {
            if (args.length < 3) { player.sendMessage("§cProvide an ID."); return; }
            String id = args[2];
            if (holograms.remove(id) != null) {
                getConfig().set("holograms." + id, null);
                saveConfig();
                UUID uid = hologramEntities.remove(id);
                if (uid != null) { Entity e = Bukkit.getEntity(uid); if (e != null) e.remove(); }
                player.sendMessage("§aHologram '" + id + "' deleted.");
            } else {
                player.sendMessage("§cNo hologram with that ID.");
            }
        } else if (action.equals("list")) {
            player.sendMessage("§6Holograms: §f" + (holograms.isEmpty() ? "none" : String.join(", ", holograms.keySet())));
        }
    }

    private void updateAllHolograms() {
        new BukkitRunnable() {
            @Override public void run() {
                for (Map.Entry<String, Location> entry : holograms.entrySet()) {
                    String   id  = entry.getKey();
                    Location loc = entry.getValue();

                    UUID existing = hologramEntities.get(id);
                    TextDisplay display = null;
                    if (existing != null) {
                        Entity e = Bukkit.getEntity(existing);
                        if (e instanceof TextDisplay td) display = td;
                    }
                    if (display == null || !display.isValid()) {
                        display = loc.getWorld().spawn(loc, TextDisplay.class);
                        display.setBillboard(org.bukkit.entity.Display.Billboard.CENTER);
                        hologramEntities.put(id, display.getUniqueId());
                    }

                    StringBuilder sb = new StringBuilder();
                    sb.append("§6§l━━━ MCAlerts ━━━\n");
                    if (rawHistory.isEmpty()) {
                        sb.append("§7No recent alerts.");
                    } else {
                        int count = 0;
                        for (AlertData d : rawHistory) {
                            if (count++ >= 10) break;
                            sb.append(d.color).append("▶ ")
                                    .append("§7[").append(d.date.isEmpty() ? "" : d.date.substring(5)) // show MM-DD only to save space
                                    .append(" ").append(d.time, 0, 5).append("] ") // HH:mm only
                                    .append(d.color).append(d.title)
                                    .append(" §8│ §f").append(d.areas).append("\n");
                        }
                    }
                    sb.append("§8━━━━━━━━━━━━━━━");

                    display.setText(sb.toString());
                    display.setBackgroundColor(Color.fromARGB(160, 0, 0, 0));
                }
            }
        }.runTask(this);
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  City GUI
    // ═══════════════════════════════════════════════════════════════════════

    public void openCityGUI(Player player, int page, String filter) {
        guiPage.put(player.getUniqueId(), page);
        guiFilter.put(player.getUniqueId(), filter);

        List<String> list = allCities;
        if (filter != null && !filter.isEmpty()) {
            String f   = filter.toLowerCase();
            String heb = englishToHebrewCities.getOrDefault(f, f);
            list = allCities.stream().filter(s -> s.contains(heb)).toList();
        }

        Inventory inv = Bukkit.createInventory(null, 54,
                Component.text("Select City (" + (page + 1) + ")"));

        int start = page * 45;
        for (int i = 0; i < 45 && (start + i) < list.size(); i++)
            inv.setItem(i, createItem(Material.PAPER, "§f" + list.get(start + i), "§7Click to select"));

        inv.setItem(45, createItem(Material.ARROW,     "§ePrevious",            "§7Previous page"));
        inv.setItem(46, createItem(Material.BOOK,      "§dLanguage / שפה",
                "§7" + (englishPlayers.getOrDefault(player.getUniqueId(), false) ? "English" : "Hebrew")));
        inv.setItem(47, createItem(Material.SUNFLOWER, "§bSocial Safety System",
                "§7Status: " + (socialEnabled.getOrDefault(player.getUniqueId(), true) ? "§aEnabled" : "§cDisabled")));
        inv.setItem(48, createItem(Material.BEACON,    "§bGlobal Alerts (ALL cities)",
                "§7Status: " + (GLOBAL_CITY.equals(playerCities.get(player.getUniqueId())) ? "§aEnabled" : "§cDisabled")));
        inv.setItem(49, createItem(Material.COMPASS,   "§bSearch City",
                "§7Current filter: " + (filter == null || filter.isEmpty() ? "None" : filter)));
        inv.setItem(50, createItem(Material.BARRIER,   "§cClear City Selection",
                "§7Current: " + playerCities.getOrDefault(player.getUniqueId(), "None")));
        inv.setItem(53, createItem(Material.ARROW,     "§eNext Page",           "§7Next page"));

        player.openInventory(inv);
    }

    private ItemStack createItem(Material mat, String name, String lore) {
        ItemStack item = new ItemStack(mat);
        ItemMeta m = item.getItemMeta();
        m.displayName(Component.text(name).decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(Component.text(lore).color(NamedTextColor.GRAY)
                .decoration(TextDecoration.ITALIC, false)));
        item.setItemMeta(m);
        return item;
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!event.getView().title().toString().contains("Select City")) return;
        event.setCancelled(true);
        Player    player = (Player) event.getWhoClicked();
        ItemStack item   = event.getCurrentItem();
        if (item == null) return;

        int    p = guiPage.getOrDefault(player.getUniqueId(), 0);
        String f = guiFilter.get(player.getUniqueId());

        switch (item.getType()) {
            case PAPER     -> { savePlayerCity(player, item.getItemMeta().getDisplayName().substring(2)); player.closeInventory(); }
            case BOOK      -> { boolean v = !englishPlayers.getOrDefault(player.getUniqueId(), false); englishPlayers.put(player.getUniqueId(), v); getConfig().set("players." + player.getUniqueId() + ".english", v); saveConfig(); openCityGUI(player, p, f); }
            case SUNFLOWER -> { boolean v = !socialEnabled.getOrDefault(player.getUniqueId(), true);  socialEnabled.put(player.getUniqueId(), v);  getConfig().set("players." + player.getUniqueId() + ".social",  v); saveConfig(); openCityGUI(player, p, f); }
            case BEACON    -> {
                if (GLOBAL_CITY.equals(playerCities.get(player.getUniqueId()))) {
                    playerCities.remove(player.getUniqueId());
                    getConfig().set("players." + player.getUniqueId() + ".city", null);
                } else {
                    savePlayerCity(player, GLOBAL_CITY);
                }
                saveConfig();
                openCityGUI(player, p, f);
            }
            case ARROW -> {
                if (event.getSlot() == 45 && p > 0) openCityGUI(player, p - 1, f);
                else if (event.getSlot() == 53) openCityGUI(player, p + 1, f);
            }
            case COMPASS -> { searchingPlayers.add(player.getUniqueId()); player.closeInventory(); player.sendMessage("§bType city name in chat:"); }
            case BARRIER -> { playerCities.remove(player.getUniqueId()); getConfig().set("players." + player.getUniqueId() + ".city", null); saveConfig(); openCityGUI(player, p, f); }
            default -> {}
        }
    }

    private void savePlayerCity(Player player, String city) {
        playerCities.put(player.getUniqueId(), city);
        getConfig().set("players." + player.getUniqueId() + ".city", city);
        getConfig().set("players." + player.getUniqueId() + ".name", player.getName());
        saveConfig();
        player.sendMessage("§a[MCAlerts] City set to: §f" + city);
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Other event handlers
    // ═══════════════════════════════════════════════════════════════════════

    @EventHandler
    public void onChat(AsyncPlayerChatEvent e) {
        if (searchingPlayers.remove(e.getPlayer().getUniqueId())) {
            e.setCancelled(true);
            Bukkit.getScheduler().runTask(this, () -> openCityGUI(e.getPlayer(), 0, e.getMessage()));
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent e) { loadPlayerData(); }

    // ═══════════════════════════════════════════════════════════════════════
    //  Data classes & Placeholder API
    // ═══════════════════════════════════════════════════════════════════════

    public List<AlertData> getRawHistory() { return rawHistory; }

    public static class AlertData {
        public final String title, areas, time, color, date;
        public AlertData(String t, String a, String ti, String c, String da) {
            this.title = t; this.areas = a; this.time = ti; this.color = c; this.date = da;
        }
    }

    public class MCAlertsPlaceholderExpansion extends PlaceholderExpansion {
        private final MCAlerts p;
        public MCAlertsPlaceholderExpansion(MCAlerts plugin) { this.p = plugin; }

        @Override @NotNull public String getIdentifier() { return "mcalerts"; }
        @Override @NotNull public String getAuthor()     { return "frqme"; }
        @Override @NotNull public String getVersion()    { return "1.4.0"; }
        @Override public boolean persist() { return true; }

        @Override
        public String onRequest(org.bukkit.OfflinePlayer player, @NotNull String identifier) {
            if (identifier.equalsIgnoreCase("last_title"))
                return p.getRawHistory().isEmpty() ? "No Alert" : p.getRawHistory().get(0).title;
            if (identifier.equalsIgnoreCase("last_areas"))
                return p.getRawHistory().isEmpty() ? "" : p.getRawHistory().get(0).areas;
            if (identifier.equalsIgnoreCase("last_time"))
                return p.getRawHistory().isEmpty() ? "" : p.getRawHistory().get(0).time;
            if (identifier.startsWith("history_")) {
                try {
                    int index = Integer.parseInt(identifier.split("_")[1]) - 1;
                    if (index < 0 || index >= p.getRawHistory().size()) return "";
                    AlertData d = p.getRawHistory().get(index);
                    return "§7[" + (d.date.isEmpty() ? "" : d.date + " ") + d.time + "] " + d.color + d.title + " §8- §f" + d.areas;
                } catch (Exception e) { return ""; }
            }
            return null;
        }
    }
}