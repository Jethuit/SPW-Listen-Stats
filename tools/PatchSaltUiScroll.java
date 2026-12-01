import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassVisitor;
import org.jetbrains.org.objectweb.asm.ClassWriter;
import org.jetbrains.org.objectweb.asm.MethodVisitor;
import org.jetbrains.org.objectweb.asm.Opcodes;

/** Patch Salt UI beta02's default fling constructor for both host Compose layouts. */
public final class PatchSaltUiScroll {
    private static final String FLING = "com/moriafly/salt/ui/gestures/DefaultFlingBehavior.class";
    private static final String OLD_OWNER = "androidx/compose/foundation/gestures/ScrollableKt";
    private static final String SALT_OWNER = "com/moriafly/salt/ui/gestures/cupertino/CupertinoFlingBehaviorKt";
    private static final String GETTER = "getDefaultScrollMotionDurationScale";
    private static final String SCALE = "()Landroidx/compose/ui/MotionDurationScale;";

    private static byte[] patch(byte[] original) {
        var reader = new ClassReader(original);
        var writer = new ClassWriter(0);
        int[] replaced = {0};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                var target = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("<init>")) return target;
                return new MethodVisitor(Opcodes.ASM9, target) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC && owner.equals(OLD_OWNER)
                                && name.equals(GETTER) && descriptor.equals(SCALE)) {
                            owner = SALT_OWNER;
                            replaced[0]++;
                        }
                        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                    }
                };
            }
        }, 0);
        if (replaced[0] != 1) throw new IllegalArgumentException("Expected one Salt UI default fling getter call");
        return writer.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        try (var source = new JarFile(args[0]);
             var target = new JarOutputStream(Files.newOutputStream(Path.of(args[1])))) {
            if (source.getJarEntry(SALT_OWNER + ".class") == null || source.getJarEntry(FLING) == null)
                throw new IllegalArgumentException("Salt UI scroll classes are missing");
            for (var entries = source.entries(); entries.hasMoreElements();) {
                var entry = entries.nextElement();
                var copy = new ZipEntry(entry.getName());
                copy.setTime(entry.getTime());
                target.putNextEntry(copy);
                try (var input = source.getInputStream(entry)) {
                    if (entry.getName().equals(FLING)) target.write(patch(input.readAllBytes()));
                    else input.transferTo(target);
                }
                target.closeEntry();
            }
        }
    }
}
