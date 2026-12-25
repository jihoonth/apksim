package dev.apksim;

import android.app.Activity;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.GeneratorAdapter;
import org.objectweb.asm.commons.Method;

/**
 * `hook`: watches and changes the app's methods while it runs, what Frida's Java.use(...).implementation is used for on a
 * device. Frida does not attach here (there is no ART), but the app's classes are the JVM's own, and {@link JvmAgent}
 * retransforms them: a hooked method asks {@link #enter} first and tells {@link #exit} last. Obfuscated names are the APK's.
 */
public final class MethodHooks {
  private MethodHooks() {}

  private static final String SELF = "dev/apksim/MethodHooks";
  /** A null result that is one, as against none. */
  private static final Object NULL = new Object();

  private record Hook(int id, String cls, String method, String kind, int index, String value) {
    boolean matches(String name) {
      return method.equals("*") || method.equals(name);
    }

    @Override public String toString() {
      return "#" + id + " " + kind + " " + cls + "." + method + (kind.equals("arg") ? " " + index : "") + (value == null ? "" : " " + value);
    }
  }

  private static final Map<Integer, Hook> hooks = new ConcurrentSkipListMap<>();
  private static final AtomicInteger ids = new AtomicInteger();
  private static final java.util.Set<String> changed = ConcurrentHashMap.newKeySet();
  private static boolean installed;

  private static final int MOST = 5000;
  private static final ArrayDeque<String> log = new ArrayDeque<>();
  private static int lines;
  private static final ThreadLocal<Boolean> busy = new ThreadLocal<>();

  static final String USAGE = "hook classes [TEXT] | methods CLASS | trace CLASS[.METHOD] | return CLASS.METHOD VALUE | arg CLASS.METHOD INDEX VALUE"
      + " | list | log [SINCE] | remove ID|all | call CLASS.METHOD [ARG...] | get CLASS.FIELD | set CLASS.FIELD VALUE\n"
      + "VALUE: true, false, null, a number, or text; for call, get and set of an instance's, the front activity or the application is used when it is of that class";

  static String command(List<String> a) {
    String op = a.isEmpty() ? "" : a.get(0);
    try {
      switch (op) {
        case "classes" -> {
          String text = a.size() > 1 ? a.get(1).toLowerCase(java.util.Locale.ROOT) : "";
          StringBuilder b = new StringBuilder();
          for (String i : AppClasses.active().internalNames()) {
            String n = i.replace('/', '.');
            if (n.toLowerCase(java.util.Locale.ROOT).contains(text)) b.append(n).append('\n');
          }
          return b.isEmpty() ? "no class with that in its name" : b.toString().strip();
        }
        case "methods" -> {
          Class<?> c = cls(a.get(1));
          StringBuilder b = new StringBuilder();
          for (Field f : c.getDeclaredFields()) if (!f.isSynthetic()) b.append("field  ").append(f.toString()).append('\n');
          for (var m : c.getDeclaredMethods()) if (!m.isSynthetic()) b.append("method ").append(m.toString()).append('\n');
          return b.toString().strip();
        }
        case "trace", "return", "arg" -> {
          return add(op, a);
        }
        case "list" -> {
          return hooks.isEmpty() ? "no hooks" : String.join("\n", hooks.values().stream().map(Hook::toString).toList());
        }
        case "log" -> {
          int since = a.size() > 1 ? Integer.parseInt(a.get(1)) : 0;
          synchronized (log) {
            List<String> out = log.stream().filter(l -> Integer.parseInt(l.substring(1, l.indexOf(' '))) > since).toList();
            return out.isEmpty() ? "nothing yet" : String.join("\n", out);
          }
        }
        case "remove" -> {
          List<Hook> gone = a.get(1).equals("all") ? List.copyOf(hooks.values()) : List.of(java.util.Objects.requireNonNull(hooks.get(Integer.parseInt(a.get(1).replace("#", ""))), "no such hook"));
          for (Hook h : gone) hooks.remove(h.id());
          for (String c : new TreeSet<>(gone.stream().map(Hook::cls).toList())) retransform(cls(c));
          return "ok " + gone.size() + " removed";
        }
        case "call" -> {
          String[] at = split(a.get(1));
          return call(cls(at[0]), at[1], a.subList(2, a.size()));
        }
        case "get", "set" -> {
          String[] at = split(a.get(1));
          Field f = field(cls(at[0]), at[1]);
          Object on = Modifier.isStatic(f.getModifiers()) ? null : instance(f.getDeclaringClass());
          if (op.equals("set")) {
            Object v = value(a.get(2), f.getType());
            AdbShell.onMain(() -> {
              f.set(on, v);
              return null;
            });
          }
          return show(f.get(on));
        }
        default -> {
          return "usage: " + USAGE;
        }
      }
    } catch (IndexOutOfBoundsException e) {
      return "usage: " + USAGE;
    } catch (InvocationTargetException e) {
      return "error: threw " + e.getCause();
    } catch (Exception | LinkageError e) {
      return "error: " + e;
    }
  }

  private static String[] split(String s) {
    int dot = s.lastIndexOf('.');
    if (dot < 0) throw new IllegalArgumentException("CLASS.NAME expected, not " + s);
    return new String[] {s.substring(0, dot), s.substring(dot + 1)};
  }

  /** The app's class, made without running its initializer. */
  private static Class<?> cls(String name) throws ClassNotFoundException {
    return Class.forName(name, false, ClassLoader.getSystemClassLoader());
  }

  private static String add(String kind, List<String> a) throws Exception {
    String cls, method;
    Class<?> c;
    try {
      c = cls(cls = a.get(1).replaceFirst("\\.\\*$", ""));
      method = "*";
      if (!kind.equals("trace")) throw new IllegalArgumentException("a method is needed: " + cls + ".METHOD");
    } catch (ClassNotFoundException e) {
      String[] at = split(a.get(1));
      c = cls(cls = at[0]);
      method = at[1];
    }
    String m = method;
    List<java.lang.reflect.Method> found = Arrays.stream(c.getDeclaredMethods()).filter(x -> m.equals("*") || x.getName().equals(m))
        .filter(x -> !Modifier.isAbstract(x.getModifiers()) && !Modifier.isNative(x.getModifiers())).toList();
    if (found.isEmpty()) return "error: " + cls + " has no method " + method + " with code of its own (hook methods " + cls + ")";
    int index = kind.equals("arg") ? Integer.parseInt(a.get(2)) : -1;
    String value = kind.equals("trace") ? null : a.get(kind.equals("arg") ? 3 : 2);
    for (var x : found) {  // a value that does not fit is said now, not in the app
      if (kind.equals("return") && x.getReturnType() != void.class) value(value, x.getReturnType());
      if (kind.equals("arg")) {
        if (index >= x.getParameterCount()) return "error: " + x + " has no argument " + index;
        value(value, x.getParameterTypes()[index]);
      }
    }
    Hook h = new Hook(ids.incrementAndGet(), cls, method, kind, index, value);
    hooks.put(h.id(), h);
    try {
      retransform(c);
    } catch (Exception | LinkageError e) {
      hooks.remove(h.id());
      return "error: " + cls + " could not be changed: " + e;
    }
    return "ok " + h;
  }

  private static synchronized void retransform(Class<?> c) throws Exception {
    Instrumentation i = JvmAgent.instrumentation();
    if (i == null) throw new IllegalStateException("the JVM took no agent");
    if (!installed) {
      i.addTransformer(new Weaver(), true);
      installed = true;
    }
    changed.add(c.getName().replace('.', '/'));
    i.retransformClasses(c);
  }

  // ---------------------------------------------------------------- called by hooked methods

  /** What the method answers in place of its own (NULL for null), or null: it goes on, with the arguments now in `args`. */
  public static Object enter(String cls, String method, String desc, Object self, Object[] args) {
    if (busy.get() != null) return null;
    busy.set(true);
    try {
      Type[] types = Type.getArgumentTypes(desc);
      for (Hook h : hooks.values()) {
        if (!h.cls().equals(cls) || !h.matches(method)) continue;
        if (h.kind().equals("arg") && h.index() < args.length) {
          Object was = args[h.index()];
          args[h.index()] = value(h.value(), type(types[h.index()]));
          say("#" + h.id() + " " + cls + "." + method + " argument " + h.index() + ": " + show(was) + " -> " + show(args[h.index()]));
        }
      }
      for (Hook h : hooks.values()) {
        if (!h.cls().equals(cls) || !h.matches(method)) continue;
        if (h.kind().equals("trace")) say("#" + h.id() + " > " + cls + "." + method + shown(args));
        if (h.kind().equals("return")) {
          Type r = Type.getReturnType(desc);
          Object v = r == Type.VOID_TYPE ? null : value(h.value(), type(r));
          say("#" + h.id() + " " + cls + "." + method + shown(args) + " answered " + show(v) + " by the hook");
          return v == null ? NULL : v;
        }
      }
      return null;
    } catch (Throwable t) {
      say("hook failed in " + cls + "." + method + ": " + t);
      return null;
    } finally {
      busy.remove();
    }
  }

  public static Object plain(Object v) {
    return v == NULL ? null : v;
  }

  public static void exit(String cls, String method, Object result) {
    if (busy.get() != null) return;
    busy.set(true);
    try {
      for (Hook h : hooks.values()) {
        if (h.kind().equals("trace") && h.cls().equals(cls) && h.matches(method)) say("#" + h.id() + " < " + cls + "." + method + " = " + show(result));
      }
    } catch (Throwable t) {
      say("hook failed in " + cls + "." + method + ": " + t);
    } finally {
      busy.remove();
    }
  }

  private static void say(String s) {
    synchronized (log) {
      log.add("[" + ++lines + " " + java.time.LocalTime.now().withNano(0) + "] " + s);
      if (log.size() > MOST) log.poll();
    }
  }

  private static String shown(Object[] args) {
    return "(" + String.join(", ", Arrays.stream(args).map(MethodHooks::show).toList()) + ")";
  }

  private static String show(Object v) {
    if (v == null) return "null";
    String s;
    try {
      if (v instanceof CharSequence) s = "\"" + v + "\"";
      else if (v instanceof byte[] b) s = "byte[" + b.length + "] " + java.util.HexFormat.of().formatHex(b, 0, Math.min(b.length, 64));
      else if (v.getClass().isArray()) {
        List<String> all = new ArrayList<>();
        for (int i = 0; i < Math.min(Array.getLength(v), 32); i++) all.add(show(Array.get(v, i)));
        s = v.getClass().getComponentType().getSimpleName() + "[" + Array.getLength(v) + "] {" + String.join(", ", all) + "}";
      } else s = String.valueOf(v);
    } catch (Throwable t) {
      s = v.getClass().getName() + " (toString threw " + t + ")";
    }
    s = s.replace("\n", "\\n");
    return s.length() > 600 ? s.substring(0, 600) + "... (" + s.length() + " characters)" : s;
  }

  // ---------------------------------------------------------------- values

  private static Class<?> type(Type t) throws ClassNotFoundException {
    return switch (t.getSort()) {
      case Type.BOOLEAN -> boolean.class;
      case Type.CHAR -> char.class;
      case Type.BYTE -> byte.class;
      case Type.SHORT -> short.class;
      case Type.INT -> int.class;
      case Type.LONG -> long.class;
      case Type.FLOAT -> float.class;
      case Type.DOUBLE -> double.class;
      case Type.ARRAY -> cls(t.getInternalName().replace('/', '.'));
      default -> cls(t.getClassName());
    };
  }

  private static Object value(String s, Class<?> t) {
    if (t == boolean.class || t == Boolean.class) {
      if (!s.equals("true") && !s.equals("false")) throw new IllegalArgumentException("true or false expected, not " + s);
      return s.equals("true");
    }
    if (s.equals("null") && !t.isPrimitive()) return null;
    if (t == int.class || t == Integer.class) return Integer.decode(s);
    if (t == long.class || t == Long.class) return Long.decode(s);
    if (t == short.class || t == Short.class) return Short.decode(s);
    if (t == byte.class || t == Byte.class) return Byte.decode(s);
    if (t == float.class || t == Float.class) return Float.valueOf(s);
    if (t == double.class || t == Double.class) return Double.valueOf(s);
    if (t == char.class || t == Character.class) return s.charAt(0);
    if (t == byte[].class) return s.startsWith("hex:") ? java.util.HexFormat.of().parseHex(s.substring(4)) : s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (t.isAssignableFrom(String.class)) return s;
    if (t.isEnum()) for (Object o : t.getEnumConstants()) if (((Enum<?>) o).name().equals(s)) return o;
    throw new IllegalArgumentException("a " + t.getName() + " cannot be made from text; null can");
  }

  private static Field field(Class<?> c, String name) throws NoSuchFieldException {
    for (Class<?> k = c; k != null; k = k.getSuperclass()) {
      try {
        Field f = k.getDeclaredField(name);
        f.setAccessible(true);
        return f;
      } catch (NoSuchFieldException e) {
        // its superclass's, perhaps
      }
    }
    throw new NoSuchFieldException(name);
  }

  private static Activity top() {
    List<Activity> all = AppTasks.activities();
    return all.isEmpty() ? null : all.get(all.size() - 1);
  }

  private static Object instance(Class<?> c) throws Exception {
    Activity top = top();
    if (c.isInstance(top)) return top;
    if (c.isInstance(AdbShell.app())) return AdbShell.app();
    for (Field f : c.getDeclaredFields()) {  // a singleton: Kotlin's INSTANCE, getInstance()'s field
      if (Modifier.isStatic(f.getModifiers()) && c.isAssignableFrom(f.getType())) {
        f.setAccessible(true);
        if (f.get(null) != null) return f.get(null);
      }
    }
    throw new IllegalStateException("no object of " + c.getName() + " is known: it is not the front activity, the application or a singleton");
  }

  private static String call(Class<?> c, String name, List<String> args) throws Exception {
    Exception why = null;
    for (var m : c.getDeclaredMethods()) {
      if (!m.getName().equals(name)) continue;
      Class<?>[] types = m.getParameterTypes();
      int given = 0;
      Object[] v = new Object[types.length];
      try {
        for (int i = 0; i < types.length; i++) {
          // A Context is not something to type: the application's.
          v[i] = android.content.Context.class.isAssignableFrom(types[i]) && types[i].isInstance(AdbShell.app()) && types.length > args.size()
              ? AdbShell.app() : value(args.get(given++), types[i]);
        }
        if (given != args.size()) continue;
      } catch (RuntimeException e) {
        why = e;
        continue;
      }
      m.setAccessible(true);
      Object on = Modifier.isStatic(m.getModifiers()) ? null : instance(c);
      return show(AdbShell.onMain(() -> m.invoke(on, v)));
    }
    return "error: no method " + name + " that takes these arguments" + (why == null ? "" : " (" + why.getMessage() + ")");
  }

  // ---------------------------------------------------------------- the classes

  private static final class Weaver implements ClassFileTransformer {
    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
      if (redefined == null || name == null || !changed.contains(name)) return null;
      String cls = name.replace('/', '.');
      List<Hook> mine = hooks.values().stream().filter(h -> h.cls().equals(cls)).toList();
      if (mine.isEmpty()) return null;
      try {
        ClassReader r = new ClassReader(bytes);
        ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_MAXS);  // JvmAgent.Frames adds the frames
        r.accept(new ClassVisitor(Opcodes.ASM9, w) {
          @Override
          public MethodVisitor visitMethod(int access, String m, String desc, String signature, String[] exceptions) {
            MethodVisitor v = super.visitMethod(access, m, desc, signature, exceptions);
            boolean none = m.startsWith("<") || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0 || mine.stream().noneMatch(h -> h.matches(m));
            return none ? v : new Hooked(v, access, cls, m, desc);
          }
        }, ClassReader.SKIP_FRAMES);
        return w.toByteArray();
      } catch (Throwable t) {
        System.err.println("[apksim] hook: " + cls + " could not be changed: " + t);
        return null;
      }
    }
  }

  private static final class Hooked extends GeneratorAdapter {
    private static final Type OBJECT = Type.getType(Object.class), ME = Type.getObjectType(SELF);
    private final String cls, name, desc;
    private final boolean isStatic;

    Hooked(MethodVisitor v, int access, String cls, String name, String desc) {
      super(Opcodes.ASM9, v, access, name, desc);
      this.cls = cls;
      this.name = name;
      this.desc = desc;
      isStatic = (access & Opcodes.ACC_STATIC) != 0;
    }

    @Override
    public void visitCode() {
      super.visitCode();
      Type[] types = Type.getArgumentTypes(desc);
      loadArgArray();
      int args = newLocal(Type.getType(Object[].class));
      storeLocal(args);
      push(cls);
      push(name);
      push(desc);
      if (isStatic) visitInsn(Opcodes.ACONST_NULL);
      else loadThis();
      loadLocal(args);
      invokeStatic(ME, new Method("enter", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"));
      int answer = newLocal(OBJECT);
      storeLocal(answer);
      Label on = new Label();
      loadLocal(answer);
      ifNull(on);
      Type r = Type.getReturnType(desc);
      if (r != Type.VOID_TYPE) {
        loadLocal(answer);
        invokeStatic(ME, new Method("plain", "(Ljava/lang/Object;)Ljava/lang/Object;"));
        unbox(r);
      }
      mv.visitInsn(r.getOpcode(Opcodes.IRETURN));  // past visitInsn below: the hook has said it
      mark(on);
      for (int i = 0; i < types.length; i++) {
        loadLocal(args);
        push(i);
        arrayLoad(OBJECT);
        unbox(types[i]);
        storeArg(i);
      }
    }

    @Override
    public void visitInsn(int op) {
      if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) {
        Type r = Type.getReturnType(desc);
        if (r == Type.VOID_TYPE) visitInsn(Opcodes.ACONST_NULL);
        else {
          if (r.getSize() == 2) dup2();
          else dup();
          box(r);
        }
        int result = newLocal(OBJECT);
        storeLocal(result);
        push(cls);
        push(name);
        loadLocal(result);
        invokeStatic(ME, new Method("exit", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V"));
      }
      super.visitInsn(op);
    }
  }
}
