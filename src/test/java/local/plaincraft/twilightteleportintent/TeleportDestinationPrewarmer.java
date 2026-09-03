package local.plaincraft.twilightteleportintent;

public final class TeleportDestinationPrewarmer {
    private static volatile boolean active;

    private TeleportDestinationPrewarmer() {
    }

    public static boolean active() {
        return active;
    }

    public static void setActive(boolean value) {
        active = value;
    }
}
