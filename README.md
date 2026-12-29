# Server Browser (Fabric, Minecraft 26.3, client-side)

Open Multiplayer, then press **Server Browser** (top left).

## Build
Needs JDK 25 and an internet connection:

    ./gradlew build        (Windows: gradlew.bat build)

The mod is `build/libs/serverbrowser-1.0.0.jar`. Put it in `mods/` with Fabric Loader and Fabric API.

No JDK? Push this folder to a GitHub repo; the included workflow builds the jar (Actions tab, "serverbrowser" artifact).

## What it lists
Your saved servers, LAN games and recent joins. Minecraft has no public master server list.
