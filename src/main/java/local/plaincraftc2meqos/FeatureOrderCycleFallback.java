package local.plaincraftc2meqos;

import io.reactivex.rxjava3.core.Completable;
import java.lang.reflect.Constructor;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Contains a deliberately narrow recovery path for malformed feature-order graphs.
 * C2ME still runs every other generation task normally; only the one FEATURES task
 * which reports the known ordering cycle is advanced without biome decoration.
 */
public final class FeatureOrderCycleFallback {
    private static final String CYCLE_MESSAGE = "Feature order cycle found";
    private static final String FEATURES_STATUS = "minecraft:features";

    private FeatureOrderCycleFallback() {
    }

    public static Completable wrap(Completable source, Object delegate, Object context) {
        if (!isFeaturesStage(delegate)) {
            return source;
        }
        return source.onErrorResumeNext(error -> {
            if (!containsFeatureOrderCycle(error)) {
                return Completable.error(error);
            }
            try {
                advanceWithoutDecoration(delegate, context);
                System.out.printf(
                        "[PlainCraft C2ME] Recovered feature-order cycle for chunk %s; skipped only this chunk's biome decoration.%n",
                        chunkKey(context));
                return Completable.complete();
            } catch (Throwable recoveryFailure) {
                recoveryFailure.addSuppressed(error);
                return Completable.error(recoveryFailure);
            }
        });
    }

    private static boolean isFeaturesStage(Object delegate) {
        try {
            Object status = delegate.getClass().getMethod("getEffectiveVanillaStatus").invoke(delegate);
            return status != null && FEATURES_STATUS.equals(status.toString());
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return false;
        }
    }

    private static boolean containsFeatureOrderCycle(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cursor = error; cursor != null && seen.add(cursor); cursor = cursor.getCause()) {
            if (cursor.getMessage() != null && cursor.getMessage().contains(CYCLE_MESSAGE)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void advanceWithoutDecoration(Object delegate, Object context) throws ReflectiveOperationException {
        Object status = delegate.getClass().getMethod("getEffectiveVanillaStatus").invoke(delegate);
        Object holder = context.getClass().getMethod("holder").invoke(context);
        AtomicReference stateReference = (AtomicReference) holder.getClass().getMethod("getItem").invoke(holder);
        Object state = stateReference.get();
        if (state == null) {
            throw new IllegalStateException("C2ME feature fallback has no chunk state");
        }

        Class<?> stateType = state.getClass();
        Object chunk = stateType.getMethod("chunk").invoke(state);
        Object protoChunk = stateType.getMethod("protoChunk").invoke(state);
        boolean wasFullChunk = (boolean) stateType.getMethod("wasFullChunk").invoke(state);
        if (protoChunk == null) {
            throw new IllegalStateException("C2ME feature fallback has no proto chunk");
        }

        setChunkStatus(protoChunk, status);
        Constructor<?> constructor = findStateConstructor(stateType);
        stateReference.set(constructor.newInstance(chunk, protoChunk, status, wasFullChunk));
    }

    private static Constructor<?> findStateConstructor(Class<?> stateType) throws NoSuchMethodException {
        for (Constructor<?> constructor : stateType.getConstructors()) {
            if (constructor.getParameterCount() == 4) {
                return constructor;
            }
        }
        throw new NoSuchMethodException("No four-argument ChunkState constructor on " + stateType.getName());
    }

    private static void setChunkStatus(Object protoChunk, Object status) throws ReflectiveOperationException {
        Class<?> statusType = status.getClass();
        protoChunk.getClass().getMethod("method_12308", statusType).invoke(protoChunk, status);
    }

    private static Object chunkKey(Object context) {
        try {
            Object holder = context.getClass().getMethod("holder").invoke(context);
            return holder.getClass().getMethod("getKey").invoke(holder);
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return "unknown";
        }
    }
}
