import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 强制 C2ME 原生数学加速只使用 AVX2（不使用任何 AVX512 实现）。
 *
 * <p><b>背景（2026-09-18 真机事故）</b>：共创者机器为 AMD Ryzen 7 9700X（Zen 5，
 * 支持 AVX512），在 {@code windows-x86_64-c2me-opts-natives-math.dll} 内以
 * {@code c0000005}（访问违例，偏移 0x44288）崩溃；而主人机器为
 * Ryzen 7 5700X（Zen 3，不支持 AVX512），日志显示
 * {@code Detected maximum supported ISA target: AVX2}，长期稳定运行。
 * 两台机器在同一整合包、同一 C2ME 版本下，唯一实质差异就是所选 ISA 实现。</p>
 *
 * <p><b>C2ME 的 ISA 选择机制</b>（{@code NativeLoader} 静态块，字节码实证）：
 * <pre>
 *   invokeExact(allowAVX512) : int      // native 函数 c2me_natives_get_system_isa
 *   index = &lt;返回值&gt;                    // 0..9 的枚举索引
 *   target = ISATarget.getInstance().getEnumConstants()[index]
 *   while (!target.isNativelySupported()) target = consts[target.ordinal() - 1]
 *   currentMachineTarget = target
 * </pre>
 * 索引契约（{@code ISA_x86_64} 枚举顺序，顺序即契约，不可改动）：
 * <pre>
 *   0 SSE2 | 1 SSE4_1 | 2 SSE4_2 | 3 AVX | 4 AVX2 | 5 AVX2ADL
 *   6 AVX512KNL | 7 AVX512SKX | 8 AVX512ICL | 9 AVX512SPR
 * </pre></p>
 *
 * <p><b>本补丁做什么</b>：在 native 调用返回索引之后、用它取枚举常量之前，插入
 * {@code index = Math.min(index, 4)}，把任何 AVX512（以及 AVX2ADL）请求都压回
 * <b>AVX2</b>。AVX2 正是主人机器长期验证可用的实现，因此这是「已知良好」路径。</p>
 *
 * <p><b>为什么不去改 allowAVX512 配置</b>：该配置的默认值本就是 {@code false}，
 * 且 {@code ModuleEntryPoint} 会把系统属性
 * {@code com.ishland.c2me.opts.natives_math.duringGameInit} 置为 {@code true}，
 * 使 native 收到 {@code allowAVX512=false}。也就是说配置层面「已经关了 AVX512」，
 * 但共创者仍然崩在同一个 DLL 里 —— 说明不能依赖 native 端遵守该标志。
 * 因此改为在 Java 侧【无条件夹紧索引】，不依赖 native 行为，也不依赖配置是否被
 * 其它工具改写。</p>
 *
 * <p><b>与既有 QoS 补丁的关系</b>：风格一致（独立的单类 ASM 补丁 + 构建期
 * 断言），但作用于另一个嵌套 jar（{@code c2me-fabric-opts-natives-math-*.jar}），
 * 与 {@code RuntimeLimiter} 的限流逻辑互不影响。</p>
 */
public final class C2meNativesMathClassPatch {

    private static final String NATIVE_LOADER =
            "com/ishland/c2me/opts/natives_math/common/NativeLoader";

    /** AVX2 在 ISA_x86_64 枚举中的索引（顺序契约，见类注释）。 */
    private static final int AVX2_INDEX = 4;

    private C2meNativesMathClassPatch() {
    }

    public static void main(String[] args) throws Exception {
        Path input = Path.of(args[0]);
        Path output = Path.of(args[1]);

        ClassNode node = new ClassNode();
        new ClassReader(Files.readAllBytes(input)).accept(node, 0);

        MethodNode clinit = null;
        for (MethodNode method : node.methods) {
            if (method.name.equals("<clinit>")) {
                clinit = method;
                break;
            }
        }
        if (clinit == null) {
            throw new IllegalStateException("NativeLoader has no static initializer");
        }

        // 定位 native 调用：MethodHandle.invokeExact(Z)I
        MethodInsnNode invokeExact = null;
        for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && call.name.equals("invokeExact")
                    && call.desc.equals("(Z)I")) {
                if (invokeExact != null) {
                    throw new IllegalStateException(
                            "NativeLoader has more than one invokeExact(Z)I call");
                }
                invokeExact = call;
            }
        }
        if (invokeExact == null) {
            throw new IllegalStateException(
                    "NativeLoader does not contain the expected invokeExact(Z)I call; "
                            + "the C2ME natives-math layout may have changed");
        }

        // 该调用之后的第一条 ISTORE 就是承载 ISA 索引的局部变量
        VarInsnNode indexStore = null;
        for (AbstractInsnNode insn = invokeExact.getNext(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.ISTORE) {
                indexStore = (VarInsnNode) insn;
                break;
            }
        }
        if (indexStore == null) {
            throw new IllegalStateException(
                    "Could not find the ISTORE that receives the ISA index");
        }

        // 插入：index = Math.min(index, AVX2_INDEX)
        InsnList clamp = new InsnList();
        clamp.add(new VarInsnNode(Opcodes.ILOAD, indexStore.var));
        clamp.add(new org.objectweb.asm.tree.IntInsnNode(Opcodes.BIPUSH, AVX2_INDEX));
        clamp.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC, "java/lang/Math", "min", "(II)I", false));
        clamp.add(new VarInsnNode(Opcodes.ISTORE, indexStore.var));
        clinit.instructions.insert(indexStore, clamp);

        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        Files.write(output, writer.toByteArray());
        System.out.println("patched: ISA index clamped to AVX2 (" + AVX2_INDEX + ")");
    }
}
