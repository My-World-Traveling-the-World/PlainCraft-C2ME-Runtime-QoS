import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

public final class C2meFeatureCycleClassPatch {
    private static final String OWNER = "com/ishland/c2me/rewrites/chunksystem/common/statuses/VanillaWorldGenerationDelegate";
    private static final String GUARD = "local/plaincraftc2meqos/FeatureOrderCycleFallback";
    private static final String COMPLETABLE = "io/reactivex/rxjava3/core/Completable";
    private static final String CONTEXT = "com/ishland/c2me/rewrites/chunksystem/common/ChunkLoadingContext";
    private static final String CANCELLABLE = "com/ishland/flowsched/scheduler/Cancellable";
    private static final String UPGRADE_DESC = "(L" + CONTEXT + ";L" + CANCELLABLE + ";)L" + COMPLETABLE + ";";
    private static final String GUARD_DESC = "(L" + COMPLETABLE + ";Ljava/lang/Object;Ljava/lang/Object;)L" + COMPLETABLE + ";";

    private C2meFeatureCycleClassPatch() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected input and output class paths");
        }
        ClassNode owner = new ClassNode();
        new ClassReader(Files.readAllBytes(Path.of(args[0]))).accept(owner, 0);
        if (!owner.name.equals(OWNER)) {
            throw new IllegalStateException("Unexpected class " + owner.name);
        }
        MethodNode upgrade = owner.methods.stream()
                .filter(method -> method.name.equals("upgradeToThis") && method.desc.equals(UPGRADE_DESC))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("C2ME typed upgradeToThis method not found"));
        int existingCalls = 0;
        List<AbstractInsnNode> returns = new ArrayList<>();
        for (AbstractInsnNode instruction = upgrade.instructions.getFirst(); instruction != null; ) {
            AbstractInsnNode next = instruction.getNext();
            if (instruction instanceof MethodInsnNode call && call.owner.equals(GUARD)) {
                ++existingCalls;
            }
            if (instruction.getOpcode() == Opcodes.ARETURN) {
                returns.add(instruction);
            }
            instruction = next;
        }
        if (existingCalls != 0) {
            throw new IllegalStateException("C2ME feature cycle fallback is already patched");
        }
        if (returns.size() != 3) {
            throw new IllegalStateException("Unexpected typed upgradeToThis return count: " + returns.size());
        }
        // The last return is the generation path. The earlier two return completed
        // or loading-stage tasks and must preserve their original error handling.
        AbstractInsnNode generationReturn = returns.get(2);
        InsnList wrap = new InsnList();
        wrap.add(new VarInsnNode(Opcodes.ALOAD, 0));
        wrap.add(new VarInsnNode(Opcodes.ALOAD, 1));
        wrap.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GUARD, "wrap", GUARD_DESC, false));
        upgrade.instructions.insertBefore(generationReturn, wrap);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        owner.accept(writer);
        Files.write(Path.of(args[1]), writer.toByteArray());
    }
}
