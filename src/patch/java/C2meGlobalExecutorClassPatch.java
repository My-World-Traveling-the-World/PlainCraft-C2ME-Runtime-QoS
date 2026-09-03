import java.nio.file.Files;
import java.nio.file.Path;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

public final class C2meGlobalExecutorClassPatch {
    private static final String OWNER = "com/ishland/c2me/base/common/GlobalExecutors";
    private static final String LIMITER = "local/plaincraftc2meqos/RuntimeLimiter";

    private C2meGlobalExecutorClassPatch() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected input and output class paths");
        }
        ClassNode owner = new ClassNode();
        new ClassReader(Files.readAllBytes(Path.of(args[0]))).accept(owner, 0);
        MethodNode initializer = owner.methods.stream()
                .filter(method -> method.name.equals("<clinit>") && method.desc.equals("()V"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("GlobalExecutors.<clinit>()V not found"));
        int patchedReads = 0;
        for (AbstractInsnNode instruction = initializer.instructions.getFirst();
                instruction != null; instruction = instruction.getNext()) {
            if (!(instruction instanceof FieldInsnNode field)
                    || field.getOpcode() != Opcodes.GETSTATIC
                    || !field.owner.equals(OWNER)
                    || !field.name.equals("GLOBAL_EXECUTOR_PARALLELISM")
                    || !field.desc.equals("I")) {
                continue;
            }
            AbstractInsnNode next = instruction.getNext();
            if (next instanceof MethodInsnNode call && call.owner.equals(LIMITER)) {
                throw new IllegalStateException("GlobalExecutors is already patched");
            }
            initializer.instructions.insert(instruction, new MethodInsnNode(
                    Opcodes.INVOKESTATIC, LIMITER, "workerPoolSize", "(I)I", false));
            ++patchedReads;
        }
        if (patchedReads != 1) {
            throw new IllegalStateException(
                    "Unexpected GlobalExecutors parallelism read count: " + patchedReads);
        }
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        owner.accept(writer);
        Files.write(Path.of(args[1]), writer.toByteArray());
    }
}
