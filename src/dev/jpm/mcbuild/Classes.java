package dev.jpm.mcbuild;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.Predicate;

/**
 * Rewrites class files.
 */
final class Classes {
    private Classes() {
    }

    /**
     * A change to one class file: its bytes, or the same array when nothing changed.
     */
    interface Change {
        byte[] apply(byte[] bytes);
    }

    /**
     * Applies a change to every class of a jar's files, which stay under their names.
     */
    static SortedMap<String, byte[]> change(SortedMap<String, byte[]> files, Change change) {
        Map<String, byte[]> out = new ConcurrentSkipListMap<>();
        files.entrySet().parallelStream().forEach(e -> out.put(
                e.getKey(),
                Jars.isClass(e.getKey()) ? change.apply(e.getValue()) : e.getValue()
        ));
        return new TreeMap<>(out);
    }

    /**
     * Applies the rules of {@code access}, in the names the classes have.
     */
    static Change access(Access access) {
        return bytes -> {
            ClassReader reader = new ClassReader(bytes);
            if (!access.changes(reader.getClassName()) && !namesChanged(reader, access)) return bytes;
            ClassNode node = new ClassNode();
            reader.accept(node, 0);
            node.access = access.ofClass(node.name, node.access & ~Opcodes.ACC_SUPER) | node.access & Opcodes.ACC_SUPER;
            for (InnerClassNode i : node.innerClasses) i.access = access.ofClass(i.name, i.access);
            for (FieldNode f : node.fields) f.access = access.ofField(node.name, f.name, f.access);
            for (MethodNode m : node.methods) {
                if (!m.name.equals("<clinit>")) m.access = access.ofMethod(node.name, m.name, m.desc, m.access);
            }
            if ((node.access & Opcodes.ACC_PROTECTED) != 0)
                node.access = node.access & ~Opcodes.ACC_PROTECTED | Opcodes.ACC_PUBLIC;
            for (String added : access.interfacesOf(node.name)) addInterface(node, added);
            ClassWriter writer = new ClassWriter(0);
            node.accept(writer);
            return writer.toByteArray();
        };
    }

    private static boolean namesChanged(ClassReader reader, Access access) {
        ClassNode outline = new ClassNode();
        reader.accept(outline, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
        return outline.innerClasses.stream().anyMatch(i -> access.ofClass(i.name, i.access) != i.access);
    }

    /**
     * Leaves out what methods do, for classes that others are only remapped against.
     */
    static Change withoutCode() {
        return bytes -> {
            ClassWriter writer = new ClassWriter(0);
            new ClassReader(bytes).accept(writer, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
            return writer.toByteArray();
        };
    }

    private static void addInterface(ClassNode node, String added) {
        int generic = added.indexOf('<');
        String name = generic < 0 ? added : added.substring(0, generic);
        if (node.interfaces.contains(name)) return;
        node.interfaces.add(name);
        if (node.signature == null && generic < 0) return;
        if (node.signature == null) {
            StringBuilder s = new StringBuilder("L" + node.superName + ";");
            for (String i : node.interfaces.subList(0, node.interfaces.size() - 1)) s.append('L').append(i).append(';');
            node.signature = s.toString();
        }
        node.signature += "L" + added + ";";
    }

    /**
     * Gives members their names in {@code names}, and classes too when it has names for them.
     */
    static Change rename(Names names) {
        Remapper remapper = new Remapper(Opcodes.ASM9) {
            @Override
            public String map(String name) {
                return names.ofClass(name);
            }

            @Override
            public String mapFieldName(String owner, String name, String desc) {
                return names.ofMember(name);
            }

            @Override
            public String mapMethodName(String owner, String name, String desc) {
                return names.ofMember(name);
            }

            @Override
            public String mapRecordComponentName(String owner, String name, String desc) {
                return names.ofMember(name);
            }

            @Override
            public String mapInvokeDynamicMethodName(String name, String desc) {
                return names.ofMember(name);
            }
        };
        return bytes -> {
            ClassReader reader = new ClassReader(bytes);
            ClassWriter writer = new ClassWriter(0);
            reader.accept(new ClassRemapper(writer, remapper), 0);
            return writer.toByteArray();
        };
    }

    /**
     * Removes the annotations whose descriptors {@code unwanted} accepts, wherever they are.
     */
    static Change withoutAnnotations(Predicate<String> unwanted) {
        return bytes -> {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            boolean changed = remove(node.invisibleAnnotations, unwanted) | remove(node.visibleAnnotations, unwanted);
            for (FieldNode f : node.fields)
                changed |= remove(f.invisibleAnnotations, unwanted) | remove(f.visibleAnnotations, unwanted);
            for (MethodNode m : node.methods)
                changed |= remove(m.invisibleAnnotations, unwanted) | remove(m.visibleAnnotations, unwanted);
            if (!changed) return bytes;
            ClassWriter writer = new ClassWriter(0);
            node.accept(writer);
            return writer.toByteArray();
        };
    }

    private static boolean remove(List<AnnotationNode> annotations, Predicate<String> unwanted) {
        return annotations != null && annotations.removeIf(a -> unwanted.test(a.desc));
    }
}
