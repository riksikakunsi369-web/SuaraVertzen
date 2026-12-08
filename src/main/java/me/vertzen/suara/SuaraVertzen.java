package me.vertzen.suara;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.util.HashMap;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public class SuaraVertzen extends JavaPlugin implements VoicechatPlugin, Listener {

    // Semua pengenalan suara berjalan di satu thread ini, bukan di thread server
    private ScheduledExecutorService worker;
    private VoicechatApi api;
    private Model model;
    // Tiap pemain punya pengenal suara sendiri supaya audionya tidak tercampur
    private final Map<String, Speaker> speakers = new HashMap<>();

    private final Set<String> targets = new HashSet<>();
    private String keyword;
    private String command;
    private long cooldownMillis;
    private double minConfidence;
    private boolean debug;
    private List<String> decoys;
    private boolean requireSneak;
    private long sneakGraceMillis;

    // Status sneak tiap pemain (diisi dari thread server, dibaca dari thread suara)
    private final Set<String> sneaking = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> sneakEnded = new ConcurrentHashMap<>();

    private long lastTrigger;

    private static class Speaker {
        String name;
        Recognizer recognizer;
        OpusDecoder decoder;
        long lastPacket;
        boolean speaking;
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        for (String name : getConfig().getStringList("pemain")) {
            targets.add(name.toLowerCase(Locale.ROOT));
        }
        keyword = getConfig().getString("kata", "ascend").toLowerCase();
        command = getConfig().getString("command", "vertzenbuff %player%");
        cooldownMillis = getConfig().getLong("cooldown-detik", 30) * 1000L;
        minConfidence = getConfig().getDouble("min-confidence", 0.85);
        debug = getConfig().getBoolean("debug", false);
        requireSneak = getConfig().getBoolean("wajib-sneak", true);
        sneakGraceMillis = getConfig().getLong("sneak-toleransi-ms", 1500);
        decoys = getConfig().getStringList("pengecoh");
        if (decoys.isEmpty()) {
            decoys = Arrays.asList("the", "a", "and", "i", "you", "yes", "no", "okay", "hello", "what",
                    "come", "here", "go", "stop", "wait", "look", "help", "kill", "run", "fight",
                    "attack", "nice", "good", "bad", "man", "guys", "bro", "server", "game", "play",
                    "arcade", "carna", "karma", "arkham", "banana", "tuna", "area", "ascend", "again");
        }

        File folder = new File(getDataFolder(), getConfig().getString("model", "vosk-model-small-en-us-0.15"));
        if (!new File(folder, "am").isDirectory()) {
            getLogger().severe("Model suara tidak ditemukan di " + folder.getPath());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        BukkitVoicechatService service = getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            getLogger().severe("Simple Voice Chat tidak ditemukan.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        try {
            model = new Model(folder.getAbsolutePath());
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "Gagal memuat model suara", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        worker = Executors.newSingleThreadScheduledExecutor();
        worker.scheduleAtFixedRate(this::checkSilence, 200, 200, TimeUnit.MILLISECONDS);
        service.registerPlugin(this);
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("Siap mendengarkan " + targets + ", kata pemicu: " + keyword);
    }

    @Override
    public void onDisable() {
        if (worker != null) {
            worker.shutdownNow();
            try {
                worker.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            worker = null;
        }
        for (Speaker speaker : speakers.values()) {
            speaker.decoder.close();
            speaker.recognizer.close();
        }
        speakers.clear();
        if (model != null) model.close();
    }

    @EventHandler
    public void onSneak(PlayerToggleSneakEvent event) {
        String name = event.getPlayer().getName().toLowerCase(Locale.ROOT);
        if (event.isSneaking()) {
            sneaking.add(name);
        } else {
            sneaking.remove(name);
            sneakEnded.put(name, System.currentTimeMillis());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        String name = event.getPlayer().getName().toLowerCase(Locale.ROOT);
        sneaking.remove(name);
        sneakEnded.remove(name);
    }

    // Sneak dihitung sah kalau sedang sneak, atau baru saja dilepas (ada jeda
    // beberapa saat sebelum suara selesai diproses)
    private boolean sneakOk(String name) {
        if (!requireSneak) return true;
        String key = name.toLowerCase(Locale.ROOT);
        if (sneaking.contains(key)) return true;
        Long ended = sneakEnded.get(key);
        return ended != null && System.currentTimeMillis() - ended <= sneakGraceMillis;
    }

    @Override
    public String getPluginId() {
        return "suaravertzen";
    }

    @Override
    public void initialize(VoicechatApi api) {
        this.api = api;
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(MicrophonePacketEvent.class, this::onMicrophone);
    }

    private void onMicrophone(MicrophonePacketEvent event) {
        VoicechatConnection connection = event.getSenderConnection();
        if (connection == null || worker == null || worker.isShutdown()) return;
        Player player = (Player) connection.getPlayer().getPlayer();
        if (!targets.contains(player.getName().toLowerCase(Locale.ROOT))) return;

        byte[] data = event.getPacket().getOpusEncodedData().clone();
        String name = player.getName();
        worker.execute(() -> process(name, data));
    }

    private void process(String name, byte[] data) {
        try {
            Speaker speaker = speakers.get(name);
            if (speaker == null) {
                speaker = createSpeaker(name);
                speakers.put(name, speaker);
            }
            if (data.length == 0) {
                finish(speaker);
                return;
            }
            short[] audio = speaker.decoder.decode(data);
            speaker.speaking = true;
            speaker.lastPacket = System.currentTimeMillis();
            if (speaker.recognizer.acceptWaveForm(audio, audio.length)) {
                check(name, speaker.recognizer.getResult());
            }
        } catch (Exception e) {
            getLogger().log(Level.WARNING, "Gagal memproses suara", e);
        }
    }

    private Speaker createSpeaker(String name) throws Exception {
        JsonArray grammar = new JsonArray();
        grammar.add(keyword);
        // Kata pengecoh: supaya suara lain tidak dipaksa jadi kata pemicu
        for (String decoy : decoys) {
            if (!decoy.equalsIgnoreCase(keyword)) grammar.add(decoy.toLowerCase(Locale.ROOT));
        }
        grammar.add("[unk]");
        Speaker speaker = new Speaker();
        speaker.name = name;
        speaker.recognizer = new Recognizer(model, 48000f, grammar.toString());
        speaker.recognizer.setWords(true);
        speaker.decoder = api.createDecoder();
        return speaker;
    }

    // Dipanggil berkala: kalau mikrofon sudah diam, ambil hasil terakhir
    private void checkSilence() {
        try {
            long now = System.currentTimeMillis();
            for (Speaker speaker : speakers.values()) {
                if (speaker.speaking && now - speaker.lastPacket > 600) {
                    finish(speaker);
                }
            }
        } catch (Exception e) {
            getLogger().log(Level.WARNING, "Gagal memproses suara", e);
        }
    }

    private void finish(Speaker speaker) {
        if (!speaker.speaking) return;
        speaker.speaking = false;
        check(speaker.name, speaker.recognizer.getFinalResult());
        speaker.decoder.resetState();
    }

    private void check(String name, String json) {
        JsonObject result = JsonParser.parseString(json).getAsJsonObject();
        String text = result.has("text") ? result.get("text").getAsString() : "";
        if (text.isEmpty()) return;

        // Cek tingkat keyakinan tiap kata pemicu, bukan hanya teksnya
        List<String> tokens = Arrays.asList(keyword.split(" "));
        double lowest = 1.0;
        int found = 0;
        if (result.has("result")) {
            for (JsonElement element : result.getAsJsonArray("result")) {
                JsonObject word = element.getAsJsonObject();
                if (tokens.contains(word.get("word").getAsString())) {
                    found++;
                    lowest = Math.min(lowest, word.get("conf").getAsDouble());
                }
            }
        }
        if (debug) {
            getLogger().info(name + " terdengar: \"" + text + "\" (keyakinan terendah "
                    + String.format(Locale.ROOT, "%.2f", lowest) + ")");
        }
        if (!(" " + text + " ").contains(" " + keyword + " ")) return;
        if (found < tokens.size() || lowest < minConfidence) return;

        if (!sneakOk(name)) {
            if (debug) getLogger().info(name + " bilang kata pemicu tapi tidak sneak, diabaikan.");
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastTrigger < cooldownMillis) return;
        lastTrigger = now;

        Bukkit.getScheduler().runTask(this, () ->
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command.replace("%player%", name)));
    }
                               }
