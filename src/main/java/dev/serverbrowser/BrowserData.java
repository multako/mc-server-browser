package dev.serverbrowser;

import com.google.gson.Gson;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Favorites and recents, saved to config/serverbrowser.json. */
public class BrowserData {
    private static final int MAX_RECENTS = 10;
    private static final Gson GSON = new Gson();
    private static BrowserData instance;

    public Set<String> favorites = new LinkedHashSet<>();
    public List<Recent> recents = new ArrayList<>();

    public record Recent(String name, String address) {}

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("serverbrowser.json");
    }

    public static BrowserData get() {
        if (instance == null) {
            try {
                instance = GSON.fromJson(Files.readString(file()), BrowserData.class);
            } catch (IOException | RuntimeException e) {
                // Missing or broken file: start fresh.
            }
            if (instance == null) instance = new BrowserData();
            if (instance.favorites == null) instance.favorites = new LinkedHashSet<>();
            if (instance.recents == null) instance.recents = new ArrayList<>();
        }
        return instance;
    }

    public void toggleFavorite(String address) {
        if (!favorites.remove(address)) favorites.add(address);
        save();
    }

    public void addRecent(String name, String address) {
        recents.removeIf(r -> r.address().equals(address));
        recents.add(0, new Recent(name, address));
        while (recents.size() > MAX_RECENTS) recents.remove(recents.size() - 1);
        save();
    }

    private void save() {
        try {
            Files.writeString(file(), GSON.toJson(this));
        } catch (IOException e) {
            System.err.println("[serverbrowser] Could not save: " + e.getMessage());
        }
    }
}
