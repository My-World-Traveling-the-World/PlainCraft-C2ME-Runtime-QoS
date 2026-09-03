package local.plaincraftc2meqos;

import java.lang.reflect.Method;
import local.plaincraft.immersivegatewaysstability.GatewayPrewarmManager;
import local.plaincraft.twilightteleportintent.TeleportDestinationPrewarmer;

public final class RuntimeLimiterTeleportIntegrationSelfTest {
    private RuntimeLimiterTeleportIntegrationSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        int actualPool = RuntimeLimiter.workerPoolSize(9);
        require(actualPool >= 1 && actualPool <= Runtime.getRuntime().availableProcessors(),
                "auto mode must ignore the stale C2ME-provided pool hint and use a valid hardware budget");
        Class<?> safety = Class.forName("local.plaincraftchunkyautogen.ChunkyRuntimeSafety");
        Method acquire = safety.getMethod("acquireTeleportAdmissionPause", String.class);
        Method release = safety.getMethod("releaseTeleportAdmissionPause", long.class);
        long token = ((Number) acquire.invoke(null, "qos-integration-self-test")).longValue();
        try {
            Thread.sleep(40L);
            require(RuntimeLimiter.currentLimit() == 12,
                    "the Chunky teleport token marker must select the teleport profile");
        } finally {
            require(Boolean.TRUE.equals(release.invoke(null, token)),
                    "the integration-test token must release successfully");
        }
        Thread.sleep(40L);
        require(RuntimeLimiter.currentLimit() == 6,
                "releasing the final token must restore the normal profile");

        GatewayPrewarmManager.setActive(true);
        Thread.sleep(40L);
        require(RuntimeLimiter.currentLimit() == 12,
                "Gateway prewarm must select the teleport profile directly");
        GatewayPrewarmManager.setActive(false);
        Thread.sleep(40L);
        require(RuntimeLimiter.currentLimit() == 6,
                "Gateway falling edge must restore the normal profile");

        TeleportDestinationPrewarmer.setActive(true);
        Thread.sleep(40L);
        require(RuntimeLimiter.currentLimit() == 12,
                "Twilight prewarm must select the teleport profile directly");
        TeleportDestinationPrewarmer.setActive(false);
        Thread.sleep(40L);
        require(RuntimeLimiter.currentLimit() == 6,
                "Twilight falling edge must restore the normal profile");
        System.out.println("RuntimeLimiterTeleportIntegrationSelfTest passed");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
