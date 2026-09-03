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

public final class C2meNoTickClassPatch {
    private static final String CONFIG = "com/ishland/c2me/notickvd/common/Config";
    private static final String LIMITER = "local/plaincraftc2meqos/RuntimeLimiter";

    private C2meNoTickClassPatch() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected input and output class paths");
        }
        ClassNode owner = new ClassNode();
        new ClassReader(Files.readAllBytes(Path.of(args[0]))).accept(owner, 0);
        MethodNode tickFutures = owner.methods.stream()
                .filter(method -> method.name.equals("tickFutures") && method.desc.equals("()V"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("PlayerNoTickLoader.tickFutures()V not found"));
        int patchedFields = 0;
        for (AbstractInsnNode instruction = tickFutures.instructions.getFirst();
                instruction != null; instruction = instruction.getNext()) {
            if (!(instruction instanceof FieldInsnNode field)
                    || field.getOpcode() != Opcodes.GETSTATIC
                    || !field.owner.equals(CONFIG)
                    || !field.name.equals("maxConcurrentChunkLoads")
                    || !field.desc.equals("I")) {
                continue;
            }
            AbstractInsnNode next = instruction.getNext();
            if (next instanceof MethodInsnNode call && call.owner.equals(LIMITER)) {
                throw new IllegalStateException("PlayerNoTickLoader is already patched");
            }
            tickFutures.instructions.insert(instruction, new MethodInsnNode(
                    Opcodes.INVOKESTATIC, LIMITER, "noTickLoadLimit", "(I)I", false));
            ++patchedFields;
        }
        if (patchedFields != 1) {
            throw new IllegalStateException("Unexpected no-tick limit field count: " + patchedFields);
        }
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        owner.accept(writer);
        Files.write(Path.of(args[1]), writer.toByteArray());
    }
}
