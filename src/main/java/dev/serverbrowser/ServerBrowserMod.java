package dev.serverbrowser;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;

public class ServerBrowserMod implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        // A "Server Browser" button on the vanilla multiplayer screen.
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof JoinMultiplayerScreen) {
                Screens.getWidgets(screen).add(Button
                        .builder(Component.literal("Server Browser"), b -> client.gui.setScreen(new ServerBrowserScreen(screen)))
                        .bounds(6, 6, 100, 20)
                        .build());
            }
        });

        // Every join counts as "recent", however it was started.
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            ServerData info = client.getCurrentServer();
            if (info != null) {
                BrowserData.get().addRecent(info.name, info.ip);
            }
        });
    }
}
