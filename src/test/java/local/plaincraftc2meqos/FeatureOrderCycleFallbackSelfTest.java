package local.plaincraftc2meqos;

import io.reactivex.rxjava3.core.Completable;
import java.util.concurrent.atomic.AtomicReference;

public final class FeatureOrderCycleFallbackSelfTest {
    private FeatureOrderCycleFallbackSelfTest() {
    }

    public static void main(String[] args) {
        FakeStatus features = new FakeStatus("minecraft:features");
        FakeChunk chunk = new FakeChunk();
        FakeContext context = new FakeContext(new FakeState(chunk, chunk, new FakeStatus("minecraft:carvers"), false));
        FeatureOrderCycleFallback.wrap(
                Completable.error(new IllegalStateException("Feature order cycle found")),
                new FakeDelegate(features), context).blockingAwait();
        if (chunk.status != features || context.holder.getItem().get().reachedStatus != features) {
            throw new AssertionError("Feature cycle fallback did not advance the isolated chunk");
        }

        try {
            FeatureOrderCycleFallback.wrap(
                    Completable.error(new IllegalStateException("unrelated failure")),
                    new FakeDelegate(features), context).blockingAwait();
            throw new AssertionError("Unrelated FEATURES failure was swallowed");
        } catch (RuntimeException expected) {
            // Expected: only the exact feature-order error is recoverable.
        }

        try {
            FeatureOrderCycleFallback.wrap(
                    Completable.error(new IllegalStateException("Feature order cycle found")),
                    new FakeDelegate(new FakeStatus("minecraft:noise")), context).blockingAwait();
            throw new AssertionError("Non-FEATURES cycle was swallowed");
        } catch (RuntimeException expected) {
            // Expected: a cycle outside FEATURES remains visible.
        }
    }

    public static final class FakeDelegate {
        private final FakeStatus status;

        public FakeDelegate(FakeStatus status) {
            this.status = status;
        }

        public FakeStatus getEffectiveVanillaStatus() {
            return status;
        }
    }

    public static final class FakeStatus {
        private final String name;

        public FakeStatus(String name) {
            this.name = name;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    public static final class FakeContext {
        private final FakeHolder holder;

        public FakeContext(FakeState state) {
            this.holder = new FakeHolder(state);
        }

        public FakeHolder holder() {
            return holder;
        }
    }

    public static final class FakeHolder {
        private final AtomicReference<FakeState> item;

        public FakeHolder(FakeState state) {
            this.item = new AtomicReference<>(state);
        }

        public AtomicReference<FakeState> getItem() {
            return item;
        }

        public String getKey() {
            return "test-chunk";
        }
    }

    public static final class FakeState {
        private final FakeChunk chunk;
        private final FakeChunk protoChunk;
        private final FakeStatus reachedStatus;
        private final boolean wasFullChunk;

        public FakeState(FakeChunk chunk, FakeChunk protoChunk, FakeStatus reachedStatus, boolean wasFullChunk) {
            this.chunk = chunk;
            this.protoChunk = protoChunk;
            this.reachedStatus = reachedStatus;
            this.wasFullChunk = wasFullChunk;
        }

        public FakeChunk chunk() {
            return chunk;
        }

        public FakeChunk protoChunk() {
            return protoChunk;
        }

        public FakeStatus reachedStatus() {
            return reachedStatus;
        }

        public boolean wasFullChunk() {
            return wasFullChunk;
        }
    }

    public static final class FakeChunk {
        private FakeStatus status;

        public void method_12308(FakeStatus status) {
            this.status = status;
        }
    }
}
