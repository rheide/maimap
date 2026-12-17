import java.nio.file.*;
import java.util.stream.Stream;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;

/** Both loaders expose embedded libraries to the game. Give bundled Java
 * dependencies their own packages. SQLite JNI requires its original name. */
public final class Relocate extends Remapper {
    @Override public String map(String name) {
        if (name.startsWith("io/netty/") || name.startsWith("com/google/gson/") ||
                name.startsWith("org/slf4j/")) return "local/maimap/shaded/" + name;
        return name;
    }

    public static void main(String[] args) throws Exception {
        Path input = Paths.get(args[0]), output = Paths.get(args[1]);
        Relocate names = new Relocate();
        try (Stream<Path> paths = Files.walk(input)) {
            for (Path file : (Iterable<Path>)paths.filter(Files::isRegularFile)::iterator) {
                String path = input.relativize(file).toString();
                Path target = output.resolve(names.map(path));
                Files.createDirectories(target.getParent());
                if (path.endsWith(".class")) {
                    ClassReader reader = new ClassReader(Files.readAllBytes(file));
                    ClassWriter writer = new ClassWriter(0);
                    reader.accept(new ClassRemapper(writer, names), 0);
                    Files.write(target, writer.toByteArray());
                } else {
                    Files.copy(file, target);
                }
            }
        }
    }
}
