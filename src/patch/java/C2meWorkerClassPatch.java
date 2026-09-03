import java.nio.file.Files;
import java.nio.file.Path;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

public final class C2meWorkerClassPatch {
    private static final String LIMITER = "local/plaincraftc2meqos/RuntimeLimiter";

    private C2meWorkerClassPatch() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected input and output class paths");
        }
        ClassNode owner = new ClassNode();
        new ClassReader(Files.readAllBytes(Path.of(args[0]))).accept(owner, 0);
        MethodNode pollTasks = owner.methods.stream()
                .filter(method -> method.name.equals("pollTasks") && method.desc.equals("()Z"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("WorkerThread.pollTasks()Z not found"));
        long existingCalls = pollTasks.instructions.iterator().hasNext()
                ? countLimiterCalls(pollTasks) : 0L;
        if (existingCalls != 0L) {
            throw new IllegalStateException("WorkerThread is already patched");
        }
        pollTasks.instructions.insertBefore(
                pollTasks.instructions.getFirst(),
                new MethodInsnNode(Opcodes.INVOKESTATIC, LIMITER, "beforeTaskPoll", "()V", false));
        int returns = 0;
        for (AbstractInsnNode instruction = pollTasks.instructions.getFirst(); instruction != null; ) {
            AbstractInsnNode next = instruction.getNext();
            if (instruction.getOpcode() == Opcodes.IRETURN) {
                InsnList release = new InsnList();
                release.add(new MethodInsnNode(
                        Opcodes.INVOKESTATIC, LIMITER, "afterTaskPoll", "()V", false));
                pollTasks.instructions.insertBefore(instruction, release);
                ++returns;
            }
            instruction = next;
        }
        if (returns == 0) {
            throw new IllegalStateException("WorkerThread.pollTasks() has no boolean return branches");
        }
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        owner.accept(writer);
        Files.write(Path.of(args[1]), writer.toByteArray());
    }

    private static long countLimiterCalls(MethodNode method) {
        long count = 0L;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals(LIMITER)) {
                ++count;
            }
        }
        return count;
    }
}
