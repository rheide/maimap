import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;

public final class Remap {
    public static void main(String[] args) throws Exception {
        final Map<String,String> methods=new HashMap<>(),fields=new HashMap<>();
        String owner="";
        for(String line:Files.readAllLines(Paths.get(args[0]))) {
            if(line.trim().isEmpty()) continue;
            String[] p=line.trim().split("\\s+");
            if(!line.startsWith("\t")) owner=p[0];
            else if(p.length==3) methods.put(owner+"/"+p[0]+p[1],p[2]);
            else if(p.length==2) fields.put(owner+"/"+p[0],p[1]);
        }
        try(JarFile classes=new JarFile(args[1]);JarOutputStream jar=new JarOutputStream(Files.newOutputStream(Paths.get(args[3])))) {
            Path root=Paths.get(args[2]);
            Remapper naming=new Remapper(){
                String inherited(Map<String,String> names,String type,String key) {
                    if(type==null)return null;
                    String own=names.get(type+"/"+key);
                    if(own!=null)return own;
                    JarEntry entry=classes.getJarEntry(type+".class");
                    Path local=root.resolve(type+".class");
                    if(entry==null&&!Files.isRegularFile(local))return null;
                    try(InputStream input=entry==null?Files.newInputStream(local):classes.getInputStream(entry)) {
                        ClassReader node=new ClassReader(input);
                        for(String iface:node.getInterfaces()) {
                            String m=inherited(names,iface,key);
                            if(m!=null)return m;
                        }
                        return inherited(names,node.getSuperName(),key);
                    } catch(IOException failure){throw new UncheckedIOException(failure);}
                }
                @Override public String mapMethodName(String type,String name,String descriptor) {
                    String mapped=inherited(methods,type,name+descriptor);
                    return mapped==null?name:mapped;
                }
                @Override public String mapFieldName(String type,String name,String descriptor) {
                    String mapped=inherited(fields,type,name);
                    return mapped==null?name:mapped;
                }
            };
            try(java.util.stream.Stream<Path> paths=Files.walk(root)) {
                for(Path input:(Iterable<Path>)paths.filter(p->p.toString().endsWith(".class"))::iterator) {
                    ClassReader original=new ClassReader(Files.readAllBytes(input));
                    ClassWriter out=new ClassWriter(0);
                    original.accept(new ClassRemapper(out,naming),0);
                    jar.putNextEntry(new JarEntry(root.relativize(input).toString()));
                    jar.write(out.toByteArray());jar.closeEntry();
                }
            }
        }
    }
}
