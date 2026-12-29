package local.plaincraftc2meqos;

import java.lang.reflect.Field;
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
        checkProfile("initial", false);
        long token = ((Number) acquire.invoke(null, "qos-integration-self-test")).longValue();
        try {
            checkProfile("Chunky token acquired", true);
        } finally {
            require(Boolean.TRUE.equals(release.invoke(null, token)),
                    "the integration-test token must release successfully");
        }
        checkProfile("Chunky token released", false);

        GatewayPrewarmManager.setActive(true);
        try {
            checkProfile("Gateway active", true);
        } finally {
            GatewayPrewarmManager.setActive(false);
        }
        checkProfile("Gateway inactive", false);

        TeleportDestinationPrewarmer.setActive(true);
        try {
            checkProfile("Twilight active", true);
        } finally {
            TeleportDestinationPrewarmer.setActive(false);
        }
        checkProfile("Twilight inactive", false);
        System.out.println("RuntimeLimiterTeleportIntegrationSelfTest passed");
    }

    private static void checkProfile(String stage, boolean teleport) throws Exception {
        Thread.sleep(40L); // Let the 25 ms profile cache expire after each source changes.
        int workers = RuntimeLimiter.currentLimit();
        // Read the budget used by this poll. A fresh sample can cross the one-second refresh boundary.
        int pool = cachedBudget("workerPoolSize");
        int expectedWorkers = Math.min(pool, teleport ? 12 : cachedBudget("normalAdaptiveLimit"));
        require(workers >= 1 && workers == expectedWorkers,
                stage + " expected " + expectedWorkers + " workers, got " + workers);

        // Fixed control even when the adaptive or manually capped worker counts coincide.
        int noTick = RuntimeLimiter.noTickLoadLimit(24);
        int expectedNoTick = teleport ? 12 : 24;
        require(noTick == expectedNoTick,
                stage + " expected NoTickVD limit " + expectedNoTick + ", got " + noTick);
        System.out.printf("%s: workers=%d, pool=%d, noTick=%d%n", stage, workers, pool, noTick);
    }

    private static int cachedBudget(String name) throws ReflectiveOperationException {
        Field field = RuntimeLimiter.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(null);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
