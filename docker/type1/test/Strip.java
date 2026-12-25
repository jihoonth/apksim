import java.nio.file.*;
import org.objectweb.asm.*;

/** Takes the MethodParameters attribute out of classes: d8 before 8.3 fails on what JDK 21 and later write there. */
class Strip {
  public static void main(String[] a) throws Exception {
    for (String f : a) {
      ClassWriter w = new ClassWriter(0);
      new ClassReader(Files.readAllBytes(Path.of(f))).accept(new ClassVisitor(Opcodes.ASM9, w) {
        @Override public MethodVisitor visitMethod(int x, String n, String d, String s, String[] e) {
          return new MethodVisitor(Opcodes.ASM9, super.visitMethod(x, n, d, s, e)) {
            @Override public void visitParameter(String name, int access) {}
          };
        }
      }, 0);
      Files.write(Path.of(f), w.toByteArray());
    }
  }
}
