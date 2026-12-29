package dev.serverbrowser;

import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.TabButton;
import net.minecraft.client.gui.components.tabs.MenuTabBar;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.layouts.FrameLayout;
import net.minecraft.client.gui.layouts.Layout;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DirectJoinServerScreen;
import net.minecraft.client.gui.screens.FaviconTexture;
import net.minecraft.client.gui.screens.ManageServerScreen;
import net.minecraft.client.gui.screens.Screen;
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
import net.minecraft.util.FormattedCharSequence;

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
import java.util.function.Consumer;

public class ServerBrowserScreen extends Screen {
    private static final int WHITE = 0xFFFFFFFF, GRAY = 0xFFA0A0A0, DARK = 0xFF707070;
    private static final int YELLOW = 0xFFFFFF55, RED = 0xFFFF5555, GOLD = 0xFFFFAA00;
    private static final int ROW = 18, TAB_H = 24;

    private static final ExecutorService PINGERS = Executors.newFixedThreadPool(5, r -> {
        Thread t = new Thread(r, "serverbrowser-ping");
        t.setDaemon(true);
        return t;
    });

    private enum Category { ALL, RECENTS, FAVORITES, LAN }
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

    private Category category = Category.ALL;
    private Sort sort = Sort.PLAYERS;
    private boolean descending = true;
    private boolean hideFull, hideEmpty, sameVersion;
    private String query = "";
    private Entry selected;
    private BrowserTabBar tabBar;
    private final TabManager tabManager = new TabManager(this::addRenderableWidget, this::removeWidget,
            this::onTabSelected, t -> {
    });
    private int scroll;

    private EditBox search;
    private Button joinButton, favoriteButton;

    // Layout, recalculated in init()
    private int listX, listW, panelX, panelW, panelTop, tableTop, tableBottom;
    private int titleY, statusY, statusW;
    private float titleScale;
    private final int[] colX = new int[5];
    private boolean showMotd, showVersion;

    public ServerBrowserScreen(Screen parent) {
        super(Component.literal("Server Browser"));
        this.parent = parent;
    }

    // ---------------------------------------------------------------- setup

    @Override
    protected void init() {
        int margin = width >= 640 ? width / 28 : 6;
        titleScale = height >= 300 ? 2f : 1.5f;
        titleY = TAB_H + 8;
        statusY = titleY + (int) (9 * titleScale) + 6;
        panelW = Math.max(120, Math.min(240, width * 27 / 100));
        panelX = width - margin - panelW;
        listX = margin;
        listW = panelX - 8 - listX;
        tableBottom = height - 18;
        boolean compact = listW < 320;

        // The same tab bar vanilla uses on the singleplayer screens
        ImmutableList.Builder<Tab> tabs = ImmutableList.builder();
        ImmutableList.Builder<TabButton> tabButtons = ImmutableList.builder();
        for (Category c : Category.values()) {
            BrowserTab t = new BrowserTab(c);
            tabs.add(t);
            tabButtons.add(new MenuTabBar.MenuTabButton(tabManager, t, 0, TAB_H));
        }
        tabBar = addRenderableWidget(new BrowserTabBar(width, tabManager, tabButtons.build(), tabs.build()));
        tabBar.selectTab(category.ordinal(), false);
        tabBar.arrangeElements(width);

        // Filters: beside the status text, or on their own row when space is tight
        String[] filters = {box(hideFull, "Hide Full"), box(hideEmpty, "Hide Empty"), box(sameVersion, "My Ver")};
        int filterY = compact ? statusY + 22 : statusY - 2;
        int filtersW = rowWidth(filters);
        int filterX = compact ? listX : listX + listW - filtersW;
        statusW = compact ? listW : filterX - listX - 4;
        buttonRow(filterX, filterY, compact ? listW : filtersW, filters, i -> {
            if (i == 0) hideFull = !hideFull;
            else if (i == 1) hideEmpty = !hideEmpty;
            else sameVersion = !sameVersion;
            scroll = 0;
            rebuildWidgets();
        });

        // Search, then Add Server / Direct Connection / Refresh
        String[] actions = {"Add Server", "Direct Connection", "Refresh"};
        int searchY = filterY + 24;
        int actionsW = Math.min(rowWidth(actions), listW);
        int actionsY = compact ? searchY + 24 : searchY;
        int searchW = compact ? listW : listW - actionsW - 4;
        search = new EditBox(font, listX + 1, searchY + 1, searchW - 2, 18, Component.literal("Search"));
        search.setMaxLength(100);
        search.setValue(query);
        search.setHint(Component.literal("Search servers..."));
        search.setResponder(s -> {
            query = s;
            scroll = 0;
        });
        addRenderableWidget(search);
        buttonRow(listX + listW - actionsW, actionsY, actionsW, actions, i -> {
            if (i == 0) addServer();
            else if (i == 1) directConnect();
            else refresh();
        });

        tableTop = actionsY + 24;
        panelTop = compact ? titleY : filterY;

        // Columns: name, description, players, ping, version
        showMotd = listW >= 320;
        showVersion = listW >= 260;
        int versionW = showVersion ? Math.max(52, Math.min(130, listW / 5)) : 0;
        colX[4] = listX + listW - versionW;
        colX[3] = colX[4] - 44;
        colX[2] = colX[3] - 48;
        colX[0] = listX + 18;
        colX[1] = showMotd ? listX + Math.max(90, listW * 26 / 100) : colX[2];

        favoriteButton = button(panelX + panelW - 24, panelTop + 4, 20, "\u2606", b -> {
            if (selected != null) {
                BrowserData.get().toggleFavorite(selected.info.ip);
                rebuildWidgets();
            }
        });
        joinButton = button(panelX + 6, tableBottom - 26, panelW - 12, "Join Server", b -> join());

        if (serverList == null) refresh();
        else resumePings();
        startLan();
    }

    private static String box(boolean on, String label) {
        return on ? "\u00a7e\u2611 " + label : "\u2610 " + label;
    }

    private Button button(int x, int y, int w, String label, Button.OnPress action) {
        return addRenderableWidget(Button.builder(Component.literal(label), action).bounds(x, y, w, 20).build());
    }

    private int rowWidth(String[] labels) {
        int total = 4 * (labels.length - 1);
        for (String label : labels) total += font.width(label) + 12;
        return total;
    }

    /** Lays buttons out left to right, shrinking them if they don't fit. */
    private void buttonRow(int x, int y, int maxW, String[] labels, java.util.function.IntConsumer onPress) {
        double scale = Math.min(1.0, (double) maxW / rowWidth(labels));
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            int w = (int) ((font.width(labels[i]) + 12) * scale);
            button(x, y, w, labels[i], b -> onPress.accept(index));
            x += w + (int) (4 * scale);
        }
    }

    private void onTabSelected(Tab selectedTab) {
        Category next = ((BrowserTab) selectedTab).category;
        if (next != category) {
            category = next;
            scroll = 0;
        }
    }

    private static final class BrowserTabBar extends MenuTabBar {
        private BrowserTabBar(int width, TabManager manager, ImmutableList<TabButton> buttons, ImmutableList<Tab> tabs) {
            super(0, 0, width, TAB_H, manager, buttons, tabs);
        }
    }

    /** The tabs only filter the list, so they hold no widgets of their own. */
    private static final class BrowserTab implements Tab {
        private final Category category;
        private final FrameLayout layout = new FrameLayout();

        private BrowserTab(Category category) {
            this.category = category;
        }

        @Override
        public Component getTabTitle() {
            return Component.literal(switch (category) {
                case ALL -> "All";
                case RECENTS -> "Recents";
                case FAVORITES -> "Favorites";
                case LAN -> "LAN";
            });
        }

        @Override
        public Component getTabExtraNarration() {
            return Component.empty();
        }

        @Override
        public void visitChildren(Consumer<AbstractWidget> consumer) {
        }

        @Override
        public void doLayout(ScreenRectangle area) {
        }

        @Override
        public Layout getLayout() {
            return layout;
        }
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
        return ChatFormatting.stripFormatting(e.info.motd.getString()).replace('\n', ' ').trim();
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
            if (category == Category.ALL && e.recentOnly) continue;
            if (category == Category.FAVORITES && !data.favorites.contains(address)) continue;
            if (category == Category.RECENTS && data.recents.stream().noneMatch(r -> r.address().equals(address))) continue;
            if (category == Category.LAN && !e.lan) continue;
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
        return tableTop + 16;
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
        if (mouseY >= tableTop && mouseY < rowsTop()) {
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
        if (tabBar.keyPressed(event)) return true;
        boolean typing = search != null && search.isFocused();
        if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
            if (getFocused() == null || getFocused() == tabBar || typing) {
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

        // Vanilla draws the menu background before this. Panels go first, widgets on top.
        drawHeading(context, list);
        drawTable(context, list, mouseX, mouseY);
        drawPanel(context);
        drawFooter(context);
        super.extractRenderState(context, mouseX, mouseY, delta);
    }

    private void drawHeading(GuiGraphicsExtractor context, List<Entry> list) {
        context.pose().pushMatrix();
        context.pose().scale(titleScale, titleScale);
        context.text(font, "Server Browser", (int) (listX / titleScale), (int) (titleY / titleScale), WHITE);
        context.pose().popMatrix();

        // Recomputed every frame, so it counts up as replies arrive
        long done = entries.stream().filter(e -> online(e) || failed(e)).count();
        String count = done + "/" + entries.size();
        String status = count + " servers fetched";
        if (done < entries.size()) {
            status = "Fetching servers... " + count;
            if (font.width(status) > statusW) status = "Fetching... " + count;
        }
        text(context, status, listX, statusY, statusW, WHITE);
        int players = list.stream().mapToInt(e -> Math.max(0, playerCount(e))).sum();
        text(context, players + " players online", listX, statusY + 10, statusW, GRAY);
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
        context.fill(listX, tableTop, right, tableBottom, 0x90000000);
        context.fill(listX, tableTop, right, tableTop + 14, 0xFF303030);

        int headY = tableTop + 3;
        header(context, "\u2605 Server", Sort.NAME, listX + 6, headY);
        if (showMotd) header(context, "Description", Sort.MOTD, colX[1], headY);
        header(context, "Players", Sort.PLAYERS, colX[2], headY);
        header(context, "Ping", Sort.PING, colX[3], headY);
        if (showVersion) header(context, "Version", Sort.VERSION, colX[4], headY);

        BrowserData data = BrowserData.get();
        int rows = Math.min(visibleRows(), list.size() - scroll);
        for (int i = 0; i < rows; i++) {
            Entry e = list.get(scroll + i);
            int y = rowsTop() + i * ROW;
            boolean hovered = mouseX >= listX && mouseX < right && mouseY >= y && mouseY < y + ROW;
            if (e == selected) {
                context.fill(listX, y, right, y + ROW, 0x60FFFFFF);
            } else if (hovered) {
                context.fill(listX, y, right, y + ROW, 0x28FFFFFF);
            }
            int ty = y + 5;
            boolean fav = data.favorites.contains(e.info.ip);
            if (fav || hovered) {
                context.text(font, fav ? "\u2605" : "\u2606", listX + 6, ty, fav ? YELLOW : GRAY);
            }
            text(context, e.info.name, colX[0], ty, colX[1] - colX[0] - 8, WHITE);
            if (showMotd) {
                // First line of the MOTD, keeping the server's own colors
                List<FormattedCharSequence> lines = motdLines(e, colX[2] - colX[1] - 8);
                if (!lines.isEmpty()) context.text(font, lines.get(0), colX[1], ty, failed(e) ? RED : WHITE);
            }
            String count = online(e) ? e.info.players.online() + "/" + e.info.players.max() : "-";
            text(context, count, colX[2], ty, colX[3] - colX[2] - 6, GRAY);
            drawPing(context, e, colX[3], ty);
            if (showVersion) text(context, version(e), colX[4], ty, right - colX[4] - 4, otherVersion(e) ? RED : GRAY);
        }

        if (list.isEmpty()) {
            String empty = category == Category.LAN ? "Scanning for LAN games..." : "No servers found";
            context.centeredText(font, empty, listX + listW / 2, rowsTop() + 12, GRAY);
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

    private List<FormattedCharSequence> motdLines(Entry e, int w) {
        Component motd = online(e) ? e.info.motd : Component.literal(motd(e));
        return font.split(motd, Math.max(10, w));
    }

    private void header(GuiGraphicsExtractor context, String label, Sort column, int x, int y) {
        String arrow = sort == column ? (descending ? " \u25bc" : " \u25b2") : "";
        context.text(font, label + arrow, x, y, sort == column ? YELLOW : WHITE);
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
        context.fill(panelX, panelTop, right, tableBottom, 0x90000000);

        Entry e = selected;
        if (e == null) {
            context.centeredText(font, "Select a server", panelX + panelW / 2, panelTop + 40, GRAY);
            return;
        }

        int limit = tableBottom - 30; // above the Join button
        int x = panelX + 6, w = panelW - 12;
        int y = panelTop + 6;
        int size = tableBottom - panelTop >= 300 ? 64 : 32;
        context.blit(RenderPipelines.GUI_TEXTURED, icon(e).textureLocation(), panelX + (panelW - size) / 2, y, 0f, 0f, size, size, size, size);
        y += size + 6;

        text(context, e.info.name, x, y, w, WHITE);
        y += 12;
        List<FormattedCharSequence> description = motdLines(e, w);
        for (int i = 0; i < Math.min(2, description.size()); i++) {
            context.text(font, description.get(i), x, y, failed(e) ? RED : WHITE);
            y += 10;
        }
        y += 3;

        BrowserData data = BrowserData.get();
        List<String> groups = new ArrayList<>();
        if (e.saved != null) groups.add("Saved");
        if (e.lan) groups.add("LAN");
        if (data.favorites.contains(e.info.ip)) groups.add("Favorites");
        if (data.recents.stream().anyMatch(r -> r.address().equals(e.info.ip))) groups.add("Recents");
        ServerAddress address = ServerAddress.parseString(e.info.ip);

        String count = online(e) ? e.info.players.online() + "/" + e.info.players.max() : "-";
        String[] stats = {
                "Players: " + count,
                "Ping: " + (e.info.ping >= 0 ? e.info.ping + " ms" : "-"),
                "Version: " + version(e),
                String.join(", ", groups),
                address.getHost() + ":" + address.getPort()};
        for (int i = 0; i < stats.length; i++) {
            if (y + 9 > limit) return;
            text(context, stats[i], x, y, w, i == 2 && otherVersion(e) ? RED : GRAY);
            y += 10;
        }

        y += 4;
        if (!online(e) || y + 23 > limit) return;
        context.fill(x, y, right - 6, y + 1, 0x40FFFFFF);
        y += 5;
        context.text(font, "PLAYERS", x, y, WHITE);
        y += 12;
        var sample = e.info.players.sample();
        if (sample.isEmpty()) {
            text(context, e.info.players.online() == 0 ? "Nobody is playing right now." : "Names are hidden.", x, y, w, GRAY);
            return;
        }
        for (int i = 0; i < sample.size() && y + 9 <= limit; i++) {
            boolean lastLine = y + 19 > limit && i < sample.size() - 1;
            text(context, lastLine ? "+" + (sample.size() - i) + " more" : sample.get(i).name(), x, y, w, GRAY);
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
        text(context, s, listX, height - 12, width - 2 * listX, GRAY);
    }
}
