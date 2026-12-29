package dev.serverbrowser;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.FaviconTexture;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.DirectJoinServerScreen;
import net.minecraft.client.gui.screens.multiplayer.ManageServerScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.multiplayer.ServerStatusPinger;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.server.LanServer;
import net.minecraft.client.server.LanServerDetection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.network.EventLoopGroupHolder;

import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ServerBrowserScreen extends Screen {
    private static final int WHITE = 0xFFFFFFFF, GRAY = 0xFFA0A0A0, DARK = 0xFF707070;
    private static final int YELLOW = 0xFFFFFF55, RED = 0xFFFF5555, GOLD = 0xFFFFAA00;
    private static final int ROW = 18, MARGIN = 6;

    private static final ExecutorService PINGERS = Executors.newFixedThreadPool(5, r -> {
        Thread t = new Thread(r, "serverbrowser-ping");
        t.setDaemon(true);
        return t;
    });

    private enum Tab { ALL, FAVORITES, RECENTS }
    private enum Source { ANY, SAVED, LAN }
    private enum Sort { NAME, MOTD, PLAYERS, PING, VERSION }

    /** One row. "info" is a throwaway copy used for status; "saved" is the real list entry, if any. */
    private static final class Entry {
        ServerData info;
        ServerData saved;
        boolean lan, recentOnly;
        volatile boolean unresolved;
        volatile long pingStarted;
    }

    private final Screen parent;
    private final ServerStatusPinger pinger = new ServerStatusPinger();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, FaviconTexture> icons = new HashMap<>();
    private final Map<String, byte[]> iconBytes = new HashMap<>();
    private ServerList serverList;
    private LanServerDetection.LanServerList lanList;
    private LanServerDetection.LanServerDetector lanDetector;
    private List<LanServer> lanServers = new ArrayList<>();
    private volatile int generation;

    private Tab tab = Tab.ALL;
    private Source source = Source.ANY;
    private Sort sort = Sort.PLAYERS;
    private boolean descending = true;
    private boolean hideFull, hideEmpty, sameVersion;
    private String query = "";
    private Entry selected;
    private int scroll;

    private EditBox search;
    private Button joinButton, favoriteButton;

    // Layout, recalculated in init()
    private int listX, listW, panelX, panelW, tableTop, tableBottom, bottom;
    private int[] colX = new int[5];
    private boolean showMotd, showVersion;

    public ServerBrowserScreen(Screen parent) {
        super(Component.literal("Server Browser"));
        this.parent = parent;
    }

    // ---------------------------------------------------------------- setup

    @Override
    protected void init() {
        panelW = Math.max(120, Math.min(200, width * 30 / 100));
        panelX = width - MARGIN - panelW;
        listX = MARGIN;
        listW = panelX - MARGIN - listX;
        bottom = height - 16;

        // Top right
        button(width - MARGIN - 50, 6, 50, "Back", b -> onClose());
        button(width - MARGIN - 50 - 4 - 70, 6, 70, "Add Server", b -> addServer());

        // Row 2: tabs, search, then direct connect and refresh above the panel
        BrowserData data = BrowserData.get();
        String[] tabNames = {"All", "Favorites " + data.favorites.size(), "Recents " + data.recents.size()};
        boolean narrow = listW < 260;
        int x = buttonRow(listX, 30, narrow ? listW : listW - 70, tabNames, tab.ordinal(), i -> {
            tab = Tab.values()[i];
            scroll = 0;
            rebuildWidgets();
        });
        int searchX = narrow ? listX : x + 2;
        int searchY = narrow ? 52 : 30;
        search = new EditBox(font, searchX + 1, searchY + 1, listX + listW - searchX - 2, 18, Component.literal("Search"));
        search.setMaxLength(100);
        search.setValue(query);
        search.setHint(Component.literal("Search servers..."));
        search.setResponder(s -> {
            query = s;
            scroll = 0;
        });
        addRenderableWidget(search);

        int half = (panelW - 4) / 2;
        button(panelX, 30, half, "Direct", b -> directConnect());
        button(panelX + half + 4, 30, panelW - half - 4, "Refresh", b -> refresh());

        // Row 3: source and filter toggles
        int chipY = narrow ? 74 : 52;
        String[] chips = {
                mark(source == Source.ANY, "Any"), mark(source == Source.SAVED, "Saved"), mark(source == Source.LAN, "LAN"),
                box(hideFull, "Full"), box(hideEmpty, "Empty"), box(sameVersion, "My Ver")};
        buttonRow(listX, chipY, listW, chips, -1, i -> {
            if (i < 3) source = Source.values()[i];
            else if (i == 3) hideFull = !hideFull;
            else if (i == 4) hideEmpty = !hideEmpty;
            else sameVersion = !sameVersion;
            scroll = 0;
            rebuildWidgets();
        });

        tableTop = chipY + 24;
        tableBottom = bottom - 2;

        // Columns: name, motd, players, ping, version
        showMotd = listW >= 380;
        showVersion = listW >= 280;
        int versionW = showVersion ? 52 : 0, pingW = 40, playersW = 48;
        colX[4] = listX + listW - versionW;
        colX[3] = colX[4] - pingW;
        colX[2] = colX[3] - playersW;
        colX[0] = listX + 18;
        colX[1] = showMotd ? colX[0] + (colX[2] - colX[0]) / 2 : colX[2];

        favoriteButton = button(panelX + panelW - 22, tableTop + 14, 20, "\u2606", b -> {
            if (selected != null) {
                BrowserData.get().toggleFavorite(selected.info.ip);
                rebuildWidgets();
            }
        });
        joinButton = button(panelX + 4, tableBottom - 24, panelW - 8, "Join Server", b -> join());

        if (serverList == null) refresh();
        else resumePings();
        startLan();
    }

    private static String mark(boolean on, String s) {
        return on ? "\u00a7e" + s : s;
    }

    private static String box(boolean hiding, String s) {
        // "Full" and "Empty" hide those servers; "My Ver" shows only your version.
        String label = s.equals("My Ver") ? s : "Hide " + s;
        return hiding ? "\u00a7e\u2611 " + label : "\u2610 " + label;
    }

    private Button button(int x, int y, int w, String label, Button.OnPress action) {
        return addRenderableWidget(Button.builder(Component.literal(label), action).bounds(x, y, w, 20).build());
    }

    /** Lays buttons out left to right, shrinking them to fit. Returns the x after the last one. */
    private int buttonRow(int x, int y, int maxW, String[] labels, int active, java.util.function.IntConsumer onPress) {
        int[] w = new int[labels.length];
        for (int i = 0; i < labels.length; i++) w[i] = font.width(labels[i]) + 10;
        int total = Arrays.stream(w).sum() + 2 * (labels.length - 1);
        double scale = Math.min(1.0, (double) maxW / total);
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            int bw = (int) (w[i] * scale);
            button(x, y, bw, i == active ? "\u00a7e" + labels[i] : labels[i], b -> onPress.accept(index));
            x += bw + 2;
        }
        return x;
    }

    private void startLan() {
        if (lanDetector != null) return;
        lanList = new LanServerDetection.LanServerList();
        try {
            lanDetector = new LanServerDetection.LanServerDetector(lanList);
            lanDetector.start();
        } catch (Exception e) {
            System.err.println("[serverbrowser] LAN scan unavailable: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- data

    private void refresh() {
        generation++;
        pinger.removeAll();
        String keep = selected == null ? null : selected.info.ip;
        entries.clear();
        selected = null;

        serverList = new ServerList(minecraft);
        serverList.load();
        for (int i = 0; i < serverList.size(); i++) {
            ServerData s = serverList.get(i);
            addEntry(s.name, s.ip, s, false, false);
        }
        for (LanServer lan : lanServers) {
            addEntry(lan.getMotd(), lan.getAddress(), null, true, false);
        }
        for (BrowserData.Recent r : BrowserData.get().recents) {
            if (entries.stream().noneMatch(e -> e.info.ip.equals(r.address()))) {
                addEntry(r.name(), r.address(), null, false, true);
            }
        }
        for (Entry e : entries) {
            if (e.info.ip.equals(keep)) selected = e;
        }
    }

    private void addEntry(String name, String address, ServerData saved, boolean lan, boolean recentOnly) {
        Entry e = new Entry();
        e.info = new ServerData(name, address, lan ? ServerData.Type.LAN : ServerData.Type.OTHER);
        e.saved = saved;
        e.lan = lan;
        e.recentOnly = recentOnly;
        if (saved != null) e.info.setIconBytes(saved.getIconBytes());
        entries.add(e);
        ping(e);
    }

    private void ping(Entry e) {
        int started = generation;
        e.info.motd = Component.empty();
        e.info.players = null;
        e.info.ping = -1;
        e.unresolved = false;
        e.pingStarted = 0;
        PINGERS.submit(() -> {
            if (started != generation) return;
            e.pingStarted = System.currentTimeMillis();
            try {
                pinger.pingServer(e.info, () -> minecraft.execute(() -> {
                    if (e.saved != null) {
                        e.saved.setIconBytes(e.info.getIconBytes());
                        serverList.save();
                    }
                }), () -> {}, EventLoopGroupHolder.remote(minecraft.options.useNativeTransport()));
            } catch (UnknownHostException | RuntimeException ex) {
                e.unresolved = true;
            }
        });
    }

    /** Re-ping anything left unfinished when we switched to another screen. */
    private void resumePings() {
        for (Entry e : entries) {
            if (e.info.ping < 0) ping(e);
        }
    }

    private static boolean online(Entry e) {
        return e.info.players != null;
    }

    private static boolean failed(Entry e) {
        if (online(e)) return false;
        long started = e.pingStarted;
        return e.unresolved || e.info.motd.getString().equals(Component.translatable("multiplayer.status.cannot_connect").getString()) || (started > 0 && System.currentTimeMillis() - started > 10_000);
    }

    private static int playerCount(Entry e) {
        return online(e) ? e.info.players.online() : -1;
    }

    private static boolean otherVersion(Entry e) {
        return online(e) && e.info.protocol != SharedConstants.getCurrentVersion().protocolVersion();
    }

    private static String motd(Entry e) {
        if (failed(e)) return "Can't connect";
        if (!online(e)) return "Pinging...";
        return e.info.motd.getString().replace('\n', ' ').trim();
    }

    private static String version(Entry e) {
        return online(e) && e.info.version != null ? e.info.version.getString() : "-";
    }

    private List<Entry> visible() {
        BrowserData data = BrowserData.get();
        String q = query.toLowerCase(Locale.ROOT);
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            String address = e.info.ip;
            if (tab == Tab.ALL && e.recentOnly) continue;
            if (tab == Tab.FAVORITES && !data.favorites.contains(address)) continue;
            if (tab == Tab.RECENTS && data.recents.stream().noneMatch(r -> r.address().equals(address))) continue;
            if (source == Source.SAVED && e.saved == null) continue;
            if (source == Source.LAN && !e.lan) continue;
            if (hideFull && online(e) && e.info.players.online() >= e.info.players.max()) continue;
            if (hideEmpty && playerCount(e) <= 0) continue;
            if (sameVersion && (!online(e) || otherVersion(e))) continue;
            if (!(e.info.name + " " + address + " " + motd(e)).toLowerCase(Locale.ROOT).contains(q)) continue;
            out.add(e);
        }
        Comparator<Entry> order = switch (sort) {
            case NAME -> Comparator.comparing(e -> e.info.name, String.CASE_INSENSITIVE_ORDER);
            case MOTD -> Comparator.comparing(ServerBrowserScreen::motd, String.CASE_INSENSITIVE_ORDER);
            case PLAYERS -> Comparator.comparingInt(ServerBrowserScreen::playerCount);
            case PING -> Comparator.comparingLong(e -> e.info.ping < 0 ? Long.MAX_VALUE : e.info.ping);
            case VERSION -> Comparator.comparing(ServerBrowserScreen::version);
        };
        out.sort(descending ? order.reversed() : order);
        return out;
    }

    // ---------------------------------------------------------------- actions

    private void join() {
        if (selected == null) return;
        ServerData info = selected.saved != null ? selected.saved : selected.info;
        ConnectScreen.startConnecting(this, minecraft, ServerAddress.parseString(info.ip), info, false, null);
    }

    private void addServer() {
        ServerData info = new ServerData("Minecraft Server", "", ServerData.Type.OTHER);
        minecraft.gui.setScreen(new ManageServerScreen(this, Component.literal("Add Server"), confirmed -> {
            if (confirmed) {
                serverList.add(info, false);
                serverList.save();
                serverList = null; // reload on return
            }
            minecraft.gui.setScreen(this);
        }, info));
    }

    private void directConnect() {
        ServerData info = new ServerData("Minecraft Server", "", ServerData.Type.OTHER);
        minecraft.gui.setScreen(new DirectJoinServerScreen(this, confirmed -> {
            if (confirmed) {
                ConnectScreen.startConnecting(this, minecraft, ServerAddress.parseString(info.ip), info, false, null);
            } else {
                minecraft.gui.setScreen(this);
            }
        }, info));
    }

    // ---------------------------------------------------------------- input

    private int rowsTop() {
        return tableTop + 28;
    }

    private int visibleRows() {
        return Math.max(1, (tableBottom - rowsTop()) / ROW);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) return true;
        double mouseX = event.x(), mouseY = event.y();
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT || mouseX < listX || mouseX >= listX + listW) return false;

        // Column headers sort
        if (mouseY >= tableTop + 14 && mouseY < rowsTop()) {
            Sort clicked = Sort.NAME;
            if (showVersion && mouseX >= colX[4]) clicked = Sort.VERSION;
            else if (mouseX >= colX[3]) clicked = Sort.PING;
            else if (mouseX >= colX[2]) clicked = Sort.PLAYERS;
            else if (showMotd && mouseX >= colX[1]) clicked = Sort.MOTD;
            if (clicked == sort) descending = !descending;
            else {
                sort = clicked;
                descending = clicked == Sort.PLAYERS;
            }
            return true;
        }

        if (mouseY < rowsTop() || mouseY >= rowsTop() + visibleRows() * ROW) return false;
        List<Entry> list = visible();
        int index = scroll + (int) (mouseY - rowsTop()) / ROW;
        if (index >= list.size()) return false;
        Entry e = list.get(index);

        if (mouseX < colX[0]) {
            BrowserData.get().toggleFavorite(e.info.ip);
            selected = e;
            rebuildWidgets();
            return true;
        }
        boolean joinNow = doubleClick && e == selected;
        selected = e;
        setFocused(null);
        if (joinNow) join();
        return true;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        int max = Math.max(0, visible().size() - visibleRows());
        scroll = Math.max(0, Math.min(max, scroll - (int) Math.signum(vertical) * 2));
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        boolean typing = search != null && search.isFocused();
        if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
            if (getFocused() == null || typing) {
                join();
                return true;
            }
        }
        if (event.key() == InputConstants.KEY_F && !typing && selected != null) {
            BrowserData.get().toggleFavorite(selected.info.ip);
            rebuildWidgets();
            return true;
        }
        return super.keyPressed(event);
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void tick() {
        pinger.tick();
        List<LanServer> found = lanList.takeDirtyServers();
        if (found != null) {
            lanServers = new ArrayList<>(found);
            for (LanServer lan : lanServers) {
                if (entries.stream().noneMatch(e -> e.lan && e.info.ip.equals(lan.getAddress()))) {
                    addEntry(lan.getMotd(), lan.getAddress(), null, true, false);
                }
            }
        }
    }

    @Override
    public void removed() {
        generation++;
        pinger.removeAll();
        if (lanDetector != null) {
            lanDetector.interrupt();
            lanDetector = null;
        }
        icons.values().forEach(FaviconTexture::close);
        icons.clear();
        iconBytes.clear();
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    // ---------------------------------------------------------------- drawing

    @Override
    public void extractRenderState(GuiGraphicsExtractor context, int mouseX, int mouseY, float delta) {
        List<Entry> list = visible();
        scroll = Math.max(0, Math.min(scroll, list.size() - visibleRows()));
        joinButton.active = selected != null;
        favoriteButton.visible = selected != null;
        if (selected != null) {
            favoriteButton.setMessage(Component.literal(
                    BrowserData.get().favorites.contains(selected.info.ip) ? "\u00a7e\u2605" : "\u2606"));
        }

        // Vanilla draws the menu background before this. Panels go first, buttons on top.
        drawTitle(context);
        drawTable(context, list, mouseX, mouseY);
        drawPanel(context);
        drawFooter(context);
        super.extractRenderState(context, mouseX, mouseY, delta);
    }

    private void drawTitle(GuiGraphicsExtractor context) {
        context.pose().pushMatrix();
        context.pose().scale(1.5f, 1.5f);
        context.text(font, "SERVER BROWSER", 6, 7, WHITE);
        context.pose().popMatrix();
    }

    private void text(GuiGraphicsExtractor context, String s, int x, int y, int maxW, int color) {
        if (maxW <= 0) return;
        if (font.width(s) > maxW) {
            s = font.plainSubstrByWidth(s, Math.max(0, maxW - font.width("..."))) + "...";
        }
        context.text(font, s, x, y, color);
    }

    private void drawTable(GuiGraphicsExtractor context, List<Entry> list, int mouseX, int mouseY) {
        int right = listX + listW;
        context.fill(listX, tableTop, right, tableBottom, 0xA0000000);

        int players = list.stream().mapToInt(e -> Math.max(0, playerCount(e))).sum();
        text(context, list.size() + " servers - " + players + " players online", listX + 4, tableTop + 3, listW - 8, GRAY);
        context.fill(listX, tableTop + 13, right, tableTop + 14, 0xFF808080);

        int headY = tableTop + 17;
        header(context, "Server", Sort.NAME, colX[0], headY);
        if (showMotd) header(context, "Description", Sort.MOTD, colX[1], headY);
        header(context, "Players", Sort.PLAYERS, colX[2], headY);
        header(context, "Ping", Sort.PING, colX[3], headY);
        if (showVersion) header(context, "Version", Sort.VERSION, colX[4], headY);

        BrowserData data = BrowserData.get();
        for (int i = 0; i < visibleRows() && scroll + i < list.size(); i++) {
            Entry e = list.get(scroll + i);
            int y = rowsTop() + i * ROW;
            if (e == selected) {
                context.fill(listX, y, right, y + ROW, 0xFF000000);
                context.fill(listX, y, right, y + 1, 0xFF808080);
                context.fill(listX, y + ROW - 1, right, y + ROW, 0xFF808080);
            } else if (mouseX >= listX && mouseX < right && mouseY >= y && mouseY < y + ROW) {
                context.fill(listX, y, right, y + ROW, 0x30FFFFFF);
            }
            int ty = y + 5;
            boolean fav = data.favorites.contains(e.info.ip);
            context.text(font, fav ? "\u2605" : "\u2606", listX + 6, ty, fav ? YELLOW : DARK);
            text(context, e.info.name, colX[0], ty, colX[1] - colX[0] - 4, WHITE);
            if (showMotd) text(context, motd(e), colX[1], ty, colX[2] - colX[1] - 4, failed(e) ? RED : GRAY);
            String count = online(e) ? e.info.players.online() + "/" + e.info.players.max() : "-";
            text(context, count, colX[2], ty, colX[3] - colX[2] - 2, GRAY);
            drawPing(context, e, colX[3], ty);
            if (showVersion) text(context, version(e), colX[4], ty, right - colX[4] - 2, otherVersion(e) ? RED : GRAY);
        }

        if (list.isEmpty()) {
            context.centeredText(font, "No servers found", listX + listW / 2, rowsTop() + 12, GRAY);
        }

        // Scrollbar
        if (list.size() > visibleRows()) {
            int track = visibleRows() * ROW;
            int thumb = Math.max(12, track * visibleRows() / list.size());
            int y = rowsTop() + (track - thumb) * scroll / (list.size() - visibleRows());
            context.fill(right + 1, rowsTop(), right + 4, rowsTop() + track, 0xFF000000);
            context.fill(right + 1, y, right + 4, y + thumb, 0xFFC0C0C0);
        }
    }

    private void header(GuiGraphicsExtractor context, String label, Sort column, int x, int y) {
        String arrow = sort == column ? (descending ? " \u25bc" : " \u25b2") : "";
        context.text(font, label + arrow, x, y, sort == column ? YELLOW : DARK);
    }

    /** Vanilla-style signal bars plus the number. */
    private void drawPing(GuiGraphicsExtractor context, Entry e, int x, int y) {
        long ping = e.info.ping;
        int bars = ping < 0 ? 0 : ping < 150 ? 5 : ping < 300 ? 4 : ping < 600 ? 3 : ping < 1000 ? 2 : 1;
        for (int i = 0; i < 5; i++) {
            context.fill(x + i * 2, y + 6 - i, x + i * 2 + 1, y + 8, i < bars ? 0xFF00FF21 : 0xFF404040);
        }
        String s = ping >= 0 ? Long.toString(ping) : failed(e) ? "X" : "...";
        context.text(font, s, x + 13, y, ping >= 0 ? GRAY : failed(e) ? RED : DARK);
    }

    private void drawPanel(GuiGraphicsExtractor context) {
        int right = panelX + panelW;
        context.fill(panelX, tableTop, right, tableBottom, 0xA0000000);
        context.text(font, "SERVER", panelX + 4, tableTop + 3, GOLD);
        context.fill(panelX, tableTop + 13, right, tableTop + 14, 0xFF808080);

        Entry e = selected;
        if (e == null) {
            text(context, "Select a server", panelX + 4, tableTop + 20, panelW - 8, GRAY);
            return;
        }

        int limit = tableBottom - 28; // above the Join button
        int x = panelX + 4, w = panelW - 8;
        int y = tableTop + 18;
        int size = height >= 300 ? 64 : 32;
        context.blit(RenderPipelines.GUI_TEXTURED, icon(e).textureLocation(), panelX + (panelW - size) / 2, y, 0f, 0f, size, size, size, size);
        y += size + 4;

        if (otherVersion(e)) {
            context.centeredText(font, "OTHER VERSION", panelX + panelW / 2, y, RED);
            y += 11;
        }
        text(context, e.info.name, x, y, w, WHITE);
        y += 11;
        text(context, motd(e), x, y, w, failed(e) ? RED : GRAY);
        y += 13;

        String count = online(e) ? e.info.players.online() + "/" + e.info.players.max() : "-";
        String[] stats = {
                "Players: " + count,
                "Ping: " + (e.info.ping >= 0 ? e.info.ping + " ms" : "-"),
                "Version: " + version(e),
                e.lan ? "Found on: LAN" : e.saved != null ? "Found on: Server list" : "Found on: Recents"};
        for (String line : stats) {
            if (y + 9 > limit) return;
            text(context, line, x, y, w, GRAY);
            y += 10;
        }

        y += 4;
        if (!online(e) || y + 19 > limit) return;
        context.fill(panelX + 4, y - 3, right - 4, y - 2, 0xFF505050);
        context.text(font, "PLAYERS", x, y, DARK);
        y += 10;
        var sample = e.info.players.sample();
        if (sample.isEmpty()) {
            text(context, e.info.players.online() == 0 ? "Nobody is playing right now." : "Names are hidden.", x, y, w, GRAY);
            return;
        }
        for (int i = 0; i < sample.size() && y + 9 <= limit; i++) {
            boolean lastLine = y + 19 > limit && i < sample.size() - 1;
            text(context, lastLine ? "+" + (sample.size() - i) + " more" : sample.get(i).name(), x, y, w, WHITE);
            y += 10;
        }
    }

    private FaviconTexture icon(Entry e) {
        String address = e.info.ip;
        FaviconTexture icon = icons.computeIfAbsent(address, a -> FaviconTexture.forServer(minecraft.getTextureManager(), a));
        byte[] bytes = e.info.getIconBytes();
        if (bytes != null && !Arrays.equals(bytes, iconBytes.get(address))) {
            iconBytes.put(address, bytes);
            try {
                icon.upload(NativeImage.read(bytes));
            } catch (Exception ex) {
                System.err.println("[serverbrowser] Bad server icon from " + address);
            }
        }
        return icon; // shows the "unknown server" image until loaded
    }

    private void drawFooter(GuiGraphicsExtractor context) {
        long answered = entries.stream().filter(ServerBrowserScreen::online).count();
        String s = "[Enter] Join   [Esc] Back   [F] Favorite    " + answered + " of " + entries.size() + " answered";
        text(context, s, MARGIN, height - 11, width - 2 * MARGIN, GRAY);
    }
}
