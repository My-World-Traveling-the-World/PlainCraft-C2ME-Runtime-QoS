package local.plaincraft.immersivegatewaysstability;

public final class GatewayPrewarmManager {
    private static volatile boolean active;

    private GatewayPrewarmManager() {
    }

    public static boolean active() {
        return active;
    }

    public static void setActive(boolean value) {
        active = value;
    }
}
